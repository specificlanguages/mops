package com.specificlanguages.mops.daemon

import com.specificlanguages.mops.daemon.core.MpsErrorCode
import com.specificlanguages.mops.daemon.core.MpsRequestException
import com.specificlanguages.mops.protocol.MakeOutcome
import com.specificlanguages.mops.protocol.ModuleLoadProblemReason
import com.specificlanguages.mops.protocol.NodeTarget
import jetbrains.mps.classloading.ClassLoaderManager
import jetbrains.mps.make.facet.FacetRegistry
import jetbrains.mps.make.facet.IFacet
import jetbrains.mps.project.MPSProject
import jetbrains.mps.smodel.MPSModuleRepository
import jetbrains.mps.smodel.language.ConceptRegistry
import jetbrains.mps.smodel.language.LanguageRegistry
import jetbrains.mps.text.impl.TextGenRegistry
import org.jetbrains.mps.openapi.model.SNode
import org.jetbrains.mps.openapi.persistence.PersistenceFacade
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

/**
 * Verifies how [SharedMpsEnvironment.withOpenProjectCopy] isolates project copies in the shared MPS environment:
 * closing a copy must leave MPS core modules untouched (avoiding MPS-39523 concurrent-modification flakes when
 * reloading core activators on MPS 2024.1/2025.1), while still evicting language descriptors cached during a make.
 */
class SharedMpsEnvironmentIsolationTest {

    @Test
    fun `closing a project copy does not reload MPS core modules`() {
        // Trigger environment initialization via a shared read so core facets are already registered.
        SharedMpsEnvironment.sharedMpsAccess.read { diagnoseModule(JSON_LANGUAGE) }

        val repository = requireNotNull(SharedMpsEnvironment.platform.findComponent(MPSModuleRepository::class.java))
        val classLoaderManager = requireNotNull(SharedMpsEnvironment.platform.findComponent(ClassLoaderManager::class.java))
        val facetRegistry = requireNotNull(SharedMpsEnvironment.platform.findComponent(FacetRegistry::class.java))
        val makeFacetsModule = repository.modelAccess.computeReadAction {
            repository.modules.single { it.moduleName == MAKE_FACETS_MODULE }
        }
        val makeFacetBefore = assertNotNull(facetRegistry.lookup(MAKE_FACET_NAME))
        val classLoaderBefore = repository.modelAccess.computeReadAction {
            classLoaderManager.getClassLoader(makeFacetsModule)
        }

        SharedMpsEnvironment.withProjectCopy { access, _ ->
            val response = access.extra { makeModules(listOf(SANDBOX_MODULE)) }
            assertEquals(MakeOutcome.SUCCESS, response.outcome, response.messages.toString())
        }

        val makeFacetAfter = assertNotNull(facetRegistry.lookup(MAKE_FACET_NAME))
        val classLoaderAfter = repository.modelAccess.computeReadAction {
            classLoaderManager.getClassLoader(makeFacetsModule)
        }
        assertSame(
            makeFacetBefore,
            makeFacetAfter,
            "Make_Facet must stay registered instead of reloading MPS core modules",
        )
        assertSame(
            classLoaderBefore,
            classLoaderAfter,
            "$MAKE_FACETS_MODULE must keep the same ModuleClassLoader",
        )
        assertSame(
            makeFacetAfter.javaClass.classLoader,
            classLoaderAfter,
            "Make_Facet must belong to the live ModuleClassLoader of $MAKE_FACETS_MODULE",
        )
    }

    @Test
    fun `making a language in a project copy does not leak its runtime or descriptor caches to later projects`() {
        val conceptRegistry = requireNotNull(SharedMpsEnvironment.platform.findComponent(ConceptRegistry::class.java))
        val textGenRegistry = requireNotNull(SharedMpsEnvironment.platform.findComponent(TextGenRegistry::class.java))
        val languageRegistry = requireNotNull(SharedMpsEnvironment.platform.findComponent(LanguageRegistry::class.java))

        SharedMpsEnvironment.withOpenProjectCopy { project, _ ->
            val access = SharedMpsEnvironment.mpsAccess(project)
            val response = access.extra { makeModules(listOf(SANDBOX_MODULE)) }
            assertEquals(MakeOutcome.SUCCESS, response.outcome, response.messages.toString())

            // Exercise ConceptRegistry (structure/by-name) and TextGenRegistry while the compiled language is loaded
            // so their environment-global caches are populated before the project closes.
            project.modelAccess.runReadAction {
                val root = resolveSandboxRoot(project)
                assertTrue(root.concept.isValid, "compiled language concept must be valid inside the made copy")
                @Suppress("DEPRECATION")
                assertTrue(conceptRegistry.getConceptByName(JSON_FILE_CONCEPT).isValid)
                assertTrue(textGenRegistry.hasTextGen(root), "compiled json language provides textGen for JsonFile")
                assertNotNull(languageRegistry.getLanguage(JSON_LANGUAGE))
            }
        }

        assertNull(
            languageRegistry.getLanguage(JSON_LANGUAGE),
            "LanguageRegistry must unload the project language when the copy closes",
        )

        // The unbuilt shared project must see the language as unbuilt and its concepts as unresolved.
        val diagnostic = SharedMpsEnvironment.sharedMpsAccess.read { diagnoseModule(JSON_LANGUAGE) }.module
        assertFalse(diagnostic.loaded, "unbuilt shared fixture must not see a leaked language runtime: $diagnostic")
        assertEquals(ModuleLoadProblemReason.NOT_BUILT, diagnostic.problem?.reason)

        val renderError = assertFailsWith<MpsRequestException> {
            SharedMpsEnvironment.sharedMpsAccess.extra {
                renderNode(NodeTarget.InModel(SANDBOX_MODEL_REFERENCE, SANDBOX_FILE_NODE_ID))
            }
        }
        assertEquals(MpsErrorCode.LANGUAGE_NOT_LOADED, renderError.code)

        // A fresh unbuilt project copy must also observe cleared ConceptRegistry and TextGenRegistry caches.
        SharedMpsEnvironment.withOpenProjectCopy { project, _ ->
            project.modelAccess.runReadAction {
                val root = resolveSandboxRoot(project)
                assertFalse(root.concept.isValid, "StructureRegistry must not retain stale ConceptDescriptors")
                @Suppress("DEPRECATION")
                assertFalse(
                    conceptRegistry.getConceptByName(JSON_FILE_CONCEPT).isValid,
                    "ConceptRegistry by-name cache must not retain unloaded concepts",
                )
                assertFalse(
                    textGenRegistry.hasTextGen(root),
                    "TextGenRegistry must not retain stale TextGenDescriptors",
                )
            }
        }
    }

    private fun resolveSandboxRoot(project: MPSProject): SNode {
        val modelRef = PersistenceFacade.getInstance().createModelReference(SANDBOX_MODEL_REFERENCE)
        val model = requireNotNull(modelRef.resolve(project.repository)) { "model not found: $SANDBOX_MODEL_REFERENCE" }
        return model.rootNodes.single()
    }

    private companion object {
        const val MAKE_FACETS_MODULE = "jetbrains.mps.make.facets"
        val MAKE_FACET_NAME = IFacet.Name("jetbrains.mps.make.facets.Make")
        const val JSON_LANGUAGE = "com.specificlanguages.json"
        const val JSON_FILE_CONCEPT = "com.specificlanguages.json.structure.JsonFile"
        const val SANDBOX_MODULE = "json.sandbox"
        const val SANDBOX_MODEL_REFERENCE = "r:94e02c28-012c-4f06-a2fd-926432934072(json.sandbox)"
        const val SANDBOX_FILE_NODE_ID = "4Twci\$d7zxq"
    }
}
