package com.specificlanguages.mops.cli

import com.specificlanguages.mops.daemoncomms.DefaultDaemonClient
import com.specificlanguages.mops.protocol.DaemonRecordStore
import com.specificlanguages.mops.protocol.PongResponse
import com.specificlanguages.mops.protocol.ProtocolJson
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.io.CleanupMode
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.api.parallel.ResourceLock
import java.nio.file.Files
import java.nio.file.Path
import java.time.Duration
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import kotlin.io.path.createDirectories
import kotlin.io.path.pathString
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

@ResourceLock("system-streams")
@Tag("smoke")
class DaemonBusyPingIntegrationTest {

    @TempDir(cleanup = CleanupMode.ON_SUCCESS)
    lateinit var tempDir: Path

    @Test
    fun `discovery pings keep using a daemon during blocked code mode`() {
        val project = copyTestProject("mps-json", tempDir.resolve("mps-json"))
        val daemonHome = tempDir.resolve("daemon-home").createDirectories()
        val store = DaemonRecordStore.forDaemonHome(daemonHome)
        val entered = tempDir.resolve("code-entered")
        val release = tempDir.resolve("code-release")
        var work: FutureTask<*>? = null
        fun literal(path: Path) = "'" + path.pathString.replace("\\", "\\\\").replace("'", "\\'") + "'"
        try {
            val started = runCommandLine(project, *javaAndMpsHomeArgs(),
                "--daemon-home", daemonHome.pathString, "daemon", "ping")
            assertEquals(0, started.exitCode, started.output)
            val record = requireNotNull(store.recordOf(project)).record
            val client = DefaultDaemonClient.fromRecord(record)
            val request = FutureTask {
                client.runCode("""
                    java.nio.file.Files.writeString(java.nio.file.Path.of(${literal(entered)}), 'entered')
                    while (!java.nio.file.Files.exists(java.nio.file.Path.of(${literal(release)}))) {
                        Thread.sleep(20)
                    }
                    return 'finished'
                """.trimIndent(), "blocked-code.groovy", Duration.ofSeconds(60))
            }
            work = request
            thread(isDaemon = true) { request.run() }
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30)
            while (!Files.exists(entered) && !request.isDone && System.nanoTime() < deadline) Thread.sleep(20)
            assertTrue(Files.exists(entered), "Code Mode must enter the blocked operation")
            val ping = runCommandLine(project, *javaAndMpsHomeArgs(),
                "--daemon-home", daemonHome.pathString, "daemon", "ping")
            assertEquals(0, ping.exitCode, ping.output)
            assertIs<PongResponse>(ProtocolJson.decodeResponse(ping.stdout.trim()))
            assertEquals(record, store.recordOf(project)?.record, "discovery must retain the busy daemon")
            assertFalse(request.isDone, "ping must finish while Code Mode is blocked")
        } finally {
            Files.writeString(release, "release")
            try {
                work?.get(30, TimeUnit.SECONDS)
            } finally {
                stopDaemons(project, daemonHome)
            }
        }
    }
}
