package com.specificlanguages.mops.cli

import com.specificlanguages.mops.protocol.DaemonRecordStore
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.io.CleanupMode
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.api.parallel.ResourceLock
import java.nio.file.Path
import java.util.concurrent.TimeUnit
import kotlin.io.path.createDirectories
import kotlin.io.path.pathString
import kotlin.io.path.writeText
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull

@ResourceLock("system-streams")
@Tag("smoke")
class DaemonControlIntegrationTest {

    @TempDir(cleanup = CleanupMode.ON_SUCCESS)
    lateinit var tempDir: Path

    @Test
    fun `daemon detaches and status detects a killed daemon`() {
        val windows = System.getProperty("os.name").startsWith("Windows")
        val project = copyTestProject("mps-json", tempDir.resolve("mps-json"))
        val daemonHome = tempDir.resolve("daemon-home").createDirectories()
        val store = DaemonRecordStore.forDaemonHome(daemonHome)
        try {
            val ping = runCommandLine(project, *javaAndMpsHomeArgs(),
                "--daemon-home", daemonHome.pathString, "daemon", "ping")
            assertEquals(0, ping.exitCode, ping.output)
            val record = requireNotNull(store.recordOf(project)).record
            // Calls an int-returning native function with int arguments, the same way DaemonProcess does: through the
            // Foreign Function API on Java 22 and newer, otherwise through JNA from the MPS boot classpath. Starting
            // with MPS 2026.3, JNA is no longer on the boot classpath.
            val nativeCall = """
                def windows = $windows
                def call
                if (Runtime.version().feature() >= 22) {
                    def linker = java.lang.foreign.Linker.nativeLinker()
                    def symbols = windows
                        ? java.lang.foreign.SymbolLookup.libraryLookup('kernel32', java.lang.foreign.Arena.global())
                        : linker.defaultLookup()
                    def int32 = java.lang.foreign.ValueLayout.JAVA_INT
                    call = { String name, List<Integer> args ->
                        def descriptor = java.lang.foreign.FunctionDescriptor.of(int32, *([int32] * args.size()))
                        linker.downcallHandle(symbols.find(name).orElseThrow(), descriptor).invokeWithArguments(args) as int
                    }
                } else {
                    def library = com.sun.jna.NativeLibrary.getInstance(windows ? 'kernel32' : 'c')
                    def convention = windows ? com.sun.jna.Function.ALT_CONVENTION : com.sun.jna.Function.C_CONVENTION
                    call = { String name, List<Integer> args ->
                        library.getFunction(name, convention).invokeInt(args as Object[])
                    }
                }
            """.trimIndent()
            val program = tempDir.resolve("process-group.groovy").also {
                it.writeText(nativeCall + "\n" + if (windows) """
                    assert call('GetConsoleCP', []) == 0
                    assert call('AllocConsole', []) != 0
                    assert call('GetConsoleCP', []) != 0
                    com.specificlanguages.mops.daemon.DaemonProcess.INSTANCE.detach()
                    assert call('GetConsoleCP', []) == 0
                    com.specificlanguages.mops.daemon.DaemonProcess.INSTANCE.detach()
                    return [consoleCodePage: call('GetConsoleCP', [])]
                """.trimIndent() else """
                    return [processGroup: call('getpgrp', []), session: call('getsid', [0])]
                """.trimIndent())
            }
            val group = runCommandLine(project, *javaAndMpsHomeArgs(),
                "--daemon-home", daemonHome.pathString, "code", "run", program.pathString)
            assertEquals(0, group.exitCode, group.output)
            if (windows) {
                assertContains(group.stdout, "\"consoleCodePage\":0")
            } else {
                assertContains(group.stdout, "\"processGroup\":${record.pid}")
                assertContains(group.stdout, "\"session\":${record.pid}")
            }

            val running = runCommandLine(project, "--daemon-home", daemonHome.pathString, "daemon", "status")
            assertEquals(0, running.exitCode, running.output)
            assertContains(running.stdout, "running ")

            val handle = ProcessHandle.of(record.pid).orElseThrow()
            handle.destroyForcibly()
            handle.onExit().get(10, TimeUnit.SECONDS)
            val stopped = runCommandLine(project, "--daemon-home", daemonHome.pathString, "daemon", "status")
            assertEquals(0, stopped.exitCode, stopped.output)
            assertContains(stopped.stdout, "unreachable ")
            assertEquals(record, store.recordOf(project)?.record)
        } finally {
            stopDaemons(project, daemonHome)
        }
    }

    @Test
    fun `daemon stop removes the current project record`() {
        val project = copyTestProject("mps-json", tempDir.resolve("mps-json"))
        val daemonHome = tempDir.resolve("daemon-home").createDirectories()

        val store = DaemonRecordStore.forDaemonHome(daemonHome)

        val ping = runCommandLine(
            project,
            *javaAndMpsHomeArgs(),
            "--daemon-home", daemonHome.pathString,
            "daemon", "ping"
        )
        assertEquals(0, ping.exitCode, ping.output)

        val daemonPid = store.recordOf(project)?.record?.pid
            ?: throw AssertionError("a running daemon should have published its record")

        val stop = runCommandLine(
            project,
            *javaAndMpsHomeArgs(),
            "--daemon-home", daemonHome.pathString,
            "daemon", "stop"
        )

        assertEquals(0, stop.exitCode, stop.output)
        assertContains(stop.stdout, "stopped")
        assertNull(store.recordOf(project))
        // The daemon must actually terminate, not just drop its record: a surviving process would keep holding the
        // MPS workspace lock and block the next start.
        assertFalse(
            ProcessHandle.of(daemonPid).map { it.isAlive }.orElse(false),
            "daemon process pid=$daemonPid should have exited after stop",
        )
    }
}
