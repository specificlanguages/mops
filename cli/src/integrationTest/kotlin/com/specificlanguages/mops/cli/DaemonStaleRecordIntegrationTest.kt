package com.specificlanguages.mops.cli

import com.specificlanguages.mops.protocol.DaemonContext
import com.specificlanguages.mops.protocol.DaemonRecord
import com.specificlanguages.mops.protocol.DaemonRecordStore
import com.specificlanguages.mops.protocol.PongResponse
import com.specificlanguages.mops.protocol.ProtocolJson
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.io.CleanupMode
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.api.parallel.ResourceLock
import java.nio.file.Path
import kotlin.io.path.createDirectories
import kotlin.io.path.pathString
import kotlin.io.path.writeText
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs

@ResourceLock("system-streams")
@Tag("smoke")
class DaemonStaleRecordIntegrationTest {

    @TempDir(cleanup = CleanupMode.ON_SUCCESS)
    lateinit var tempDir: Path

    @Test
    fun `daemon ping output remains a single JSON response after replacing a stale project daemon record`() {
        val project = copyTestProject("mps-json", tempDir.resolve("mps-json"))
        val daemonHome = tempDir.resolve("daemon-home").createDirectories()
        val staleMpsHome = tempDir.resolve("stale-mps").createDirectories().toRealPath()
        staleMpsHome.resolve("build.properties").writeText("mps.build.number=MPS-213.7172.1079\n")
        val javaHome = Path.of(System.getProperty("java.home")).toRealPath()

        val store = DaemonRecordStore.forDaemonHome(daemonHome)
        val staleContext = DaemonContext.fromLivePaths(projectPath = project, mpsHome = staleMpsHome, javaHome = javaHome)
        store.write(
            DaemonRecord(
                port = 9,
                token = "stale-token",
                pid = 999_999L,
                daemonVersion = "0.3.0-SNAPSHOT",
                context = staleContext,
                workspace = store.workspacePath(staleContext),
                startupTime = "2026-05-12T12:02:00Z",
            ),
        )

        val ping = runCommandLine(
            project,
            *javaAndMpsHomeArgs(),
            "--daemon-home", daemonHome.pathString,
            "daemon", "ping",
        )

        try {
            assertEquals(0, ping.exitCode, ping.output)

            val response = try {
                ProtocolJson.decodeResponse(ping.stdout)
            } catch (exception: RuntimeException) {
                throw AssertionError(
                    "daemon ping stdout should be parseable as a single JSON response, but was:\n${ping.stdout}",
                    exception,
                )
            }

            assertIs<PongResponse>(response)
            assertEquals(project.toRealPath().pathString, response.projectPath)
        } finally {
            stopDaemons(project, daemonHome)
        }
    }
}
