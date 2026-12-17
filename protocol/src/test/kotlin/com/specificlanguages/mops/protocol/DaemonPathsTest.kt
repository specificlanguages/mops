package com.specificlanguages.mops.protocol

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assumptions.assumeFalse
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CountDownLatch
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread

class DaemonPathsTest {
    @TempDir
    lateinit var tempDir: Path

    private val paths by lazy { DaemonPaths(tempDir.resolve("daemon-home")) }
    private val javaHome = Path.of(System.getProperty("java.home"))

    private fun directory(name: String): Path = Files.createDirectories(tempDir.resolve(name))

    private fun mpsHome(name: String, build: String): Path =
        directory(name).also { Files.writeString(it.resolve("build.properties"), "mps.build.number=$build\n") }

    private fun context(project: Path, mpsHome: Path, macros: Map<String, Path> = emptyMap()) =
        DaemonContext.fromLivePaths(project, mpsHome, javaHome, macros)

    @Test
    fun `a project gets one workspace per MPS home and build`() {
        val project = directory("project")
        val mps = mpsHome("mps", "MPS-241.1.1")
        val first = paths.workspace(context(project, mps)).path

        assertEquals(first, paths.workspace(context(project, mps, mapOf("repo" to directory("repo")))).path)
        assertNotEquals(first, paths.workspace(context(project, mpsHome("other-mps", "MPS-241.1.1"))).path)
        assertNotEquals(first, paths.workspace(context(directory("other-project"), mps)).path)

        mpsHome("mps", "MPS-242.1.1")
        assertNotEquals(first, paths.workspace(context(project, mps)).path)
        mpsHome("mps", "MPS-241.1.1")
        assertEquals(first, paths.workspace(context(project, mps)).path)
    }

    @Test
    fun `the workspaces of a project are found by their metadata`() {
        val project = directory("project")
        val contexts = listOf(context(project, mpsHome("a", "MPS-241.1.1")), context(project, mpsHome("b", "MPS-251.1.1")))
        val otherProject = context(directory("other-project"), mpsHome("a", "MPS-241.1.1"))
        for (context in contexts + otherProject) {
            WorkspaceMetadata.of(context).writeTo(paths.workspace(context))
        }
        Files.createDirectories(paths.projects.resolve("without-metadata"))

        assertEquals(
            contexts.map { paths.workspace(it).path }.toSet(),
            paths.workspacesOf(tempDir.resolve("project/../project")).map { it.path }.toSet(),
        )
        assertEquals(WorkspaceMetadata.of(contexts[1]), WorkspaceMetadata.readFrom(paths.workspace(contexts[1])))
    }

    @Test
    fun `concurrent workspace metadata writes and reads do not race on temporary files`() {
        val context = context(directory("project"), mpsHome("mps", "MPS-251.1.1"))
        val workspace = paths.workspace(context)
        val metadata = WorkspaceMetadata.of(context)
        val writers = 8
        val iterations = 50
        val barrier = CyclicBarrier(writers)
        val executor = Executors.newFixedThreadPool(writers)
        try {
            val futures = List(writers) {
                executor.submit {
                    barrier.await(5, TimeUnit.SECONDS)
                    repeat(iterations) {
                        metadata.writeTo(workspace)
                        assertEquals(metadata, WorkspaceMetadata.readFrom(workspace))
                    }
                }
            }
            futures.forEach { it.get(30, TimeUnit.SECONDS) }
        } finally {
            executor.shutdownNow()
        }

        val entries = Files.list(workspace.path).use { stream -> stream.map { it.fileName.toString() }.toList() }
        assertEquals(listOf("workspace.json"), entries)
        assertEquals(metadata, WorkspaceMetadata.readFrom(workspace))
    }

    @Test
    fun `startup lock canonicalizes symlinked daemon home paths`() {
        assumeFalse(System.getProperty("os.name").startsWith("Windows"), "creating symlinks may require elevation on Windows")
        val realHome = Files.createDirectories(tempDir.resolve("real-daemon-home"))
        val linkedHome = Files.createSymbolicLink(tempDir.resolve("linked-daemon-home"), realHome)
        val context = context(directory("project"), mpsHome("mps", "MPS-251.1.1"))

        val stores = listOf(DaemonRecordStore.forDaemonHome(realHome), DaemonRecordStore.forDaemonHome(linkedHome))
        val barrier = CyclicBarrier(stores.size)
        val inCriticalSection = AtomicInteger(0)
        val maxConcurrent = AtomicInteger(0)
        val executor = Executors.newFixedThreadPool(stores.size)
        try {
            val futures = stores.map { store ->
                executor.submit {
                    barrier.await(5, TimeUnit.SECONDS)
                    repeat(10) {
                        store.withStartupLock(context) {
                            val active = inCriticalSection.incrementAndGet()
                            maxConcurrent.accumulateAndGet(active, ::maxOf)
                            Thread.sleep(5)
                            inCriticalSection.decrementAndGet()
                        }
                    }
                }
            }
            futures.forEach { it.get(15, TimeUnit.SECONDS) }
        } finally {
            executor.shutdownNow()
        }

        assertEquals(1, maxConcurrent.get())
    }

    @Test
    fun `startup lock blocks another OS process until the holder releases it`() {
        val daemonHome = Files.createDirectories(tempDir.resolve("cross-process-daemon-home"))
        val project = directory("project")
        val mps = mpsHome("mps", "MPS-251.1.1")
        val readyFile = tempDir.resolve("lock-ready")
        val releaseFile = tempDir.resolve("lock-release")
        val javaExecutable = javaHome.resolve(
            Path.of("bin", if (System.getProperty("os.name").startsWith("Windows")) "java.exe" else "java"),
        )

        val child = ProcessBuilder(
            javaExecutable.toString(),
            "-cp",
            System.getProperty("java.class.path"),
            DaemonPathsTest::class.java.name,
            daemonHome.toString(),
            project.toString(),
            mps.toString(),
            javaHome.toString(),
            readyFile.toString(),
            releaseFile.toString(),
        ).redirectErrorStream(true).start()

        try {
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(15)
            while (!Files.exists(readyFile) && child.isAlive && System.nanoTime() < deadline) {
                Thread.sleep(10)
            }
            assertTrue(Files.exists(readyFile)) {
                "child did not acquire startup lock (alive=${child.isAlive}): ${child.inputStream.bufferedReader().readText()}"
            }

            val acquired = CountDownLatch(1)
            val waiter = thread {
                DaemonRecordStore.forDaemonHome(daemonHome).withStartupLock(context(project, mps)) {
                    acquired.countDown()
                }
            }

            assertFalse(acquired.await(150, TimeUnit.MILLISECONDS), "parent must block while child holds startup lock")

            Files.writeString(releaseFile, "release")
            assertTrue(acquired.await(10, TimeUnit.SECONDS), "parent should acquire startup lock after child releases it")
            waiter.join(TimeUnit.SECONDS.toMillis(5))
            assertTrue(child.waitFor(10, TimeUnit.SECONDS), "child process should exit cleanly")
            assertEquals(0, child.exitValue()) {
                "child failed: ${child.inputStream.bufferedReader().readText()}"
            }
        } finally {
            if (!Files.exists(releaseFile)) {
                Files.writeString(releaseFile, "release")
            }
            if (child.isAlive) {
                child.destroyForcibly()
                child.waitFor(5, TimeUnit.SECONDS)
            }
        }
    }

    companion object {
        @JvmStatic
        fun main(args: Array<String>) {
            val daemonHome = Path.of(args[0])
            val project = Path.of(args[1])
            val mpsHome = Path.of(args[2])
            val javaHome = Path.of(args[3])
            val readyFile = Path.of(args[4])
            val releaseFile = Path.of(args[5])
            val store = DaemonRecordStore.forDaemonHome(daemonHome)
            val context = DaemonContext.fromLivePaths(project, mpsHome, javaHome)
            store.withStartupLock(context) {
                Files.writeString(readyFile, "locked")
                val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(15)
                while (!Files.exists(releaseFile) && System.nanoTime() < deadline) {
                    Thread.sleep(10)
                }
            }
        }
    }
}
