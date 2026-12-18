package com.specificlanguages.mops.daemon

import com.intellij.ide.GeneralSettings
import com.specificlanguages.mops.daemon.core.MpsAccess
import com.specificlanguages.mops.launcher.MpsLaunchArgs
import de.itemis.mps.gradle.project.loader.EnvironmentKind
import de.itemis.mps.gradle.project.loader.Plugin
import de.itemis.mps.gradle.project.loader.ProjectLoader
import jetbrains.mps.core.platform.Platform
import jetbrains.mps.project.MPSProject
import jetbrains.mps.smodel.MPSModuleRepository
import jetbrains.mps.smodel.language.ConceptRegistry
import jetbrains.mps.text.impl.TextGenRegistry
import jetbrains.mps.tool.environment.IdeaEnvironment
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.util.concurrent.CountDownLatch
import java.util.concurrent.SynchronousQueue
import kotlin.io.path.createDirectories
import kotlin.io.path.pathString

/**
 * Boots the daemon's MPS environment once per test JVM and keeps it open until JVM shutdown.
 *
 * Initialization is lazy so test runs that never touch MPS semantics do not pay the boot. The environment is the same
 * IDEA-flavored environment the daemon runs in production, so [JetBrainsMpsAccess] behaves identically here and there.
 * The shared project must stay unmodified; tests that mutate models or project files use [withProjectCopy].
 */
object SharedMpsEnvironment {

    private const val FIXTURE_PROJECT_NAME = "mps-json"
    private const val SHUTDOWN_TIMEOUT_MILLIS = 10_000L

    private val shutdown = CountDownLatch(1)

    private val loader: ProjectLoader by lazy {
        ProjectLoader.build {
            environmentKind = EnvironmentKind.IDEA
            environmentConfig {
                addPluginsRecursivelyFrom(requiredPathProperty("test.mpsHome").resolve("plugins"))
                plugins += Plugin(
                    JavaSnippetParser.PLUGIN_ID,
                    requiredPathProperty("test.mpsPlugin").toAbsolutePath().normalize().toString(),
                )
            }
        }
    }

    private val environment: IdeaEnvironment by lazy { boot() }

    val sharedProjectPath: Path by lazy {
        copyFixtureProject(Files.createTempDirectory("mops-shared-project"))
    }

    private var openSharedProject: MPSProject? = null

    val sharedMpsAccess: MpsAccess
        get() {
            val project = ensureSharedProject()
            environment.flushAllEvents()
            return mpsAccess(project)
        }

    val platform: Platform
        get() = environment.platform

    private val workspace: TestDaemonWorkspace by lazy { TestDaemonWorkspace() }

    /** A [JetBrainsMpsAccess] over [project] with the shared environment's platform and a temporary workspace. */
    fun mpsAccess(project: MPSProject): JetBrainsMpsAccess = workspace.mpsAccess(project, platform)

    /**
     * Runs [block] against a fresh copy of the fixture project, opened after [prepare] has had a chance to mutate the
     * copied project files, and closes the project afterwards.
     *
     * The shared project is closed first: the MPS repository is environment-global and keyed by module id, so while
     * the shared project is open, a copy's identical modules would resolve to the already-loaded instances and the
     * copy's file mutations would be invisible.
     */
    fun <T> withProjectCopy(
        projectName: String = FIXTURE_PROJECT_NAME,
        prepare: (Path) -> Unit = {},
        block: (MpsAccess, Path) -> T,
    ): T =
        withOpenProjectCopy(projectName, prepare) { project, projectPath ->
            block(mpsAccess(project), projectPath)
        }

    /**
     * Like [withProjectCopy] but hands [block] the opened [MPSProject] directly, for tests that need project-level state
     * (such as its **Project Modules**) rather than the [MpsAccess] read/write surface.
     */
    fun <T> withOpenProjectCopy(
        projectName: String = FIXTURE_PROJECT_NAME,
        prepare: (Path) -> Unit = {},
        block: (MPSProject, Path) -> T,
    ): T {
        closeSharedProject()
        val projectPath = copyFixtureProject(Files.createTempDirectory("mops-project-copy"), projectName)
        prepare(projectPath)
        val project = openProject(projectPath)
        try {
            return block(project, projectPath)
        } finally {
            try {
                closeProject(project)
            } finally {
                clearUnloadedLanguageCaches()
            }
        }
    }

    // Closing a copy unregisters its modules from MPSModuleRepository and unloads its LanguageRuntime from
    // LanguageRegistry, but ConceptRegistry (StructureRegistry, BehaviorRegistry, ConstraintsRegistry, and its
    // by-name cache) and TextGenRegistry treat beforeLanguagesUnloaded as a no-op and clear their caches only in
    // afterLanguagesLoaded. Because closing a project unloads without loading any other language, stale descriptors
    // survive into later projects that share the same module ids. Clearing those registries directly avoids
    // ClassLoaderManager.reloadAll, which reloads all ~400 MPS core modules and hits MPS-39523 (unsynchronized
    // WeakHashMap in DynamicComponentPlugin.WardenImpl.discard on MPS 2024.1/2025.1), aborting
    // LanguageRegistry.onUnloaded partway and leaving stale Make_Facet instances behind.
    private fun clearUnloadedLanguageCaches() {
        val repository = requireNotNull(platform.findComponent(MPSModuleRepository::class.java))
        val conceptRegistry = requireNotNull(platform.findComponent(ConceptRegistry::class.java))
        val textGenRegistry = requireNotNull(platform.findComponent(TextGenRegistry::class.java))
        repository.modelAccess.runWriteAction {
            conceptRegistry.afterLanguagesLoaded(emptyList())
            textGenRegistry.afterLanguagesLoaded(emptyList())
        }
    }

    private fun ensureSharedProject(): MPSProject =
        openSharedProject ?: openProject(sharedProjectPath).also { openSharedProject = it }

    private fun closeSharedProject() {
        openSharedProject?.let { project ->
            openSharedProject = null
            closeProject(project)
        }
    }

    // Flush EDT events before closing so post-make callbacks queued via invokeLater (such as
    // MPSProject.reconcileProjectFiles -> VcsDirtyScopeManager.getInstance(myProject)) run while the project is
    // still open instead of throwing ContainerDisposedException after disposal. ProjectLoader.closeProject flushes
    // events again after closing.
    private fun closeProject(project: MPSProject) {
        try {
            environment.flushAllEvents()
        } finally {
            loader.closeProject(environment, project)
        }
    }

    // ProjectLoader.openProject waits until the project is indexed, so index-backed finds see the project's models
    // right after opening. It must run off any read/write action (it is here).
    private fun openProject(projectPath: Path): MPSProject =
        loader.openProject(environment, projectPath.toFile()) as MPSProject

    private fun boot(): IdeaEnvironment {
        applyMpsSystemProperties()

        val handoff = SynchronousQueue<Any>()
        val environmentThread = Thread({
            try {
                loader.execute { environment ->
                    handoff.put(environment)
                    shutdown.await()
                }
            } catch (throwable: Throwable) {
                handoff.put(throwable)
            }
        }, "shared-mps-environment")
        environmentThread.isDaemon = true
        environmentThread.start()

        Runtime.getRuntime().addShutdownHook(Thread {
            shutdown.countDown()
            environmentThread.join(SHUTDOWN_TIMEOUT_MILLIS)
        })

        return when (val booted = handoff.take()) {
            is IdeaEnvironment -> booted.also { allowSecondProjectWithoutDialog() }
            is Throwable -> throw IllegalStateException("MPS environment failed to boot", booted)
            else -> error("unexpected environment handoff: $booted")
        }
    }

    // With a project already open, opening another one would pop the "Where would you like to open the project?"
    // dialog, which the headless environment turns into a project load failure.
    private fun allowSecondProjectWithoutDialog() {
        GeneralSettings.getInstance().confirmOpenNewProject = GeneralSettings.OPEN_PROJECT_NEW_WINDOW
    }

    // idea.home.path / idea.config.path / idea.system.path are supplied as launch-time -D arguments by the Gradle test
    // task, not set here. The IntelliJ platform locks on idea.config.path / idea.system.path and caches them on first
    // PathManager access, so a runtime System.setProperty can lose that race and fall back to a shared per-product
    // directory, colliding across worktrees. See the daemon build script's test task. The remaining MpsLaunchArgs -D
    // properties are read later than PathManager initialization, so setting them at runtime here is safe.
    private fun applyMpsSystemProperties() {
        val mpsHome = requiredPathProperty("test.mpsHome")
        MpsLaunchArgs.getJvmArgsFor(mpsHome)
            .filter { it.startsWith("-D") && it.contains('=') }
            .forEach { argument ->
                val (key, value) = argument.removePrefix("-D").split("=", limit = 2)
                System.setProperty(key, value)
            }
    }

    private fun copyFixtureProject(targetParent: Path, projectName: String = FIXTURE_PROJECT_NAME): Path {
        val source = requiredPathProperty("test.projectsDir").resolve(projectName)
        require(Files.isDirectory(source)) { "missing fixture project: $source" }
        val target = targetParent.resolve(projectName)
        Files.walk(source).use { paths ->
            paths.forEach { path ->
                val relative = source.relativize(path)
                if (isGeneratedArtifact(relative)) return@forEach
                val destination = target.resolve(relative.pathString)
                if (Files.isDirectory(path)) {
                    destination.createDirectories()
                } else {
                    Files.copy(path, destination, StandardCopyOption.REPLACE_EXISTING)
                }
            }
        }
        // Open fixture projects without incidental symlinks in the system temporary directory.
        return target.toRealPath()
    }

    // MPS build outputs (source_gen, classes_gen, and their .caches siblings) must never enter a test's working copy:
    // opening a copy that already carries a compiled language would load that language's runtime and make its concepts
    // resolve, so the copy would no longer reproduce an as-yet-unmade language.
    private fun isGeneratedArtifact(relative: Path): Boolean =
        (0 until relative.nameCount).any { index ->
            val segment = relative.getName(index).pathString
            segment.endsWith("_gen") || segment.endsWith("_gen.caches")
        }

    private fun requiredPathProperty(name: String): Path =
        Path.of(requireNotNull(System.getProperty(name)) { "missing system property $name" })
}
