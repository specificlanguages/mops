package com.specificlanguages.mops.daemoncomms

import com.specificlanguages.mops.protocol.DaemonContext
import com.specificlanguages.mops.protocol.DaemonRecord
import com.specificlanguages.mops.protocol.DaemonRecordStore
import com.specificlanguages.mops.protocol.StoredDaemonRecord
import java.nio.file.Path
import java.time.Duration
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

interface DaemonPool {
    fun ensureDaemon(context: DaemonContext): DaemonClient

    sealed class Spec {
        object All : Spec()
        class ForProject(val projectPath: Path) : Spec()
    }

    fun findRecords(spec: Spec): List<StoredDaemonRecord>

    fun isReachable(record: DaemonRecord): Boolean

    fun stop(record: StoredDaemonRecord): StopOutcome

    enum class StopOutcome {
        /** A live daemon acknowledged the stop request and its process is now gone. */
        STOPPED,

        /**
         * The stop request got no response, so the record was removed as stale. The recorded process was not signalled
         * and may still be alive.
         */
        ALREADY_GONE,

        /** The daemon acknowledged the stop but its process could not be terminated, even by force. Its record is kept. */
        NOT_TERMINATED,
    }
}

class DefaultDaemonPool(
    private val records: DaemonRecordStore,
    private val launcher: DaemonLauncher,
    private val stopGrace: Duration = Duration.ofSeconds(5),
    private val killGrace: Duration = Duration.ofSeconds(5),
) : DaemonPool {
    override fun ensureDaemon(context: DaemonContext): DaemonClient {
        val initial = records.read(context)
        val failedInitialToken = if (initial != null) {
            tryConnect(initial.record, context).fold(
                onSuccess = { return it },
                onFailure = { initial.record.token to it },
            )
        } else {
            null
        }

        return records.withStartupLock(context) {
            val current = records.read(context)
            if (current != null) {
                val failure = if (failedInitialToken != null && current.record.token == failedInitialToken.first) {
                    failedInitialToken.second
                } else {
                    tryConnect(current.record, context).fold(
                        onSuccess = { return@withStartupLock it },
                        onFailure = { it },
                    )
                }
                // A recorded daemon that no longer answers has simply exited or crashed. This is routine, so note it
                // in one line on stderr and start a fresh daemon, rather than dumping a stack trace the caller has to
                // filter out of otherwise-clean output.
                System.err.println(
                    "mops: recorded daemon for ${context.realProjectPath} is not responding " +
                        "(${failure.message}); starting a new one",
                )
                records.deleteRecord(current.recordPath)
            }

            stopDaemonsInOtherWorkspaces(context)

            val result = launcher.startDaemon(context)

            records.checkRecordWasWritten(context)

            result
        }
    }

    private fun tryConnect(record: DaemonRecord, context: DaemonContext): Result<DaemonClient> {
        val client = launcher.connectToExistingDaemon(record)
        try {
            client.ping()
        } catch (e: Exception) {
            return Result.failure(e)
        }
        if (record.context != context) {
            throw IllegalStateException(
                "project is already owned by a mops daemon with a different context:\n" +
                    "  requested: ${context}\n" +
                    "  existing:  ${record.context}\n" +
                    "stop it with `mops daemon stop` to start one with the requested context",
            )
        }
        return Result.success(client)
    }

    /**
     * Stops the daemons of the project of [context] that run with another MPS home or build, so that two MPS instances
     * never open the project at once.
     */
    private fun stopDaemonsInOtherWorkspaces(context: DaemonContext) {
        val ownRecordPath = records.recordPath(context)
        for (other in records.readForProject(context.realProjectPath).filter { it.recordPath != ownRecordPath }) {
            val otherContext = other.record.context
            when (stop(other)) {
                DaemonPool.StopOutcome.STOPPED -> System.err.println(
                    "mops: stopped the daemon for ${context.realProjectPath} that used ${otherContext.mps()}; " +
                        "starting one for ${context.mps()}",
                )
                DaemonPool.StopOutcome.ALREADY_GONE -> Unit
                DaemonPool.StopOutcome.NOT_TERMINATED -> throw IllegalStateException(
                    "the daemon for ${context.realProjectPath} that uses ${otherContext.mps()} (pid ${other.record.pid}) " +
                        "is still running after a force-kill; stop it before starting one for ${context.mps()}",
                )
            }
        }
    }

    private fun DaemonContext.mps() = "MPS $mpsBuild at $realMpsHome"


    override fun findRecords(spec: DaemonPool.Spec): List<StoredDaemonRecord> = when (spec) {
        is DaemonPool.Spec.All -> records.readAll()
        is DaemonPool.Spec.ForProject -> records.readForProject(spec.projectPath)
    }

    override fun isReachable(record: DaemonRecord): Boolean = try {
        DefaultDaemonClient(record.port, record.token, timeout = Duration.ofSeconds(2)).ping()
        true
    } catch (_: Exception) {
        false
    }

    override fun stop(record: StoredDaemonRecord): DaemonPool.StopOutcome {
        val acknowledged = try {
            DefaultDaemonClient.fromRecord(record.record).stop()
            true
        } catch (_: Exception) {
            // An unreachable daemon has already exited or crashed; its record is stale.
            false
        }

        if (!acknowledged) {
            records.deleteRecord(record.recordPath)
            return DaemonPool.StopOutcome.ALREADY_GONE
        }

        // A live daemon acknowledged the stop. It must actually terminate, or it keeps holding the MPS workspace
        // directory lock and blocks the next start. Force-killing only ever targets a pid we just confirmed answered
        // as our daemon, so there is no risk of killing an unrelated process that reused the pid.
        if (!awaitExitOrKill(record.record)) {
            return DaemonPool.StopOutcome.NOT_TERMINATED
        }

        records.deleteRecord(record.recordPath)
        return DaemonPool.StopOutcome.STOPPED
    }

    /**
     * Waits for the acknowledged daemon process to exit and, if it outlives the grace period, force-kills it. Returns
     * whether the process is gone once this method returns.
     */
    private fun awaitExitOrKill(record: DaemonRecord): Boolean {
        val handle = ProcessHandle.of(record.pid).orElse(null)
            ?: return true // No such process: it has already exited.

        if (awaitExit(handle, stopGrace)) {
            return true
        }

        System.err.println("mops: daemon pid=${record.pid} did not exit after the stop request; force-killing it")
        handle.destroyForcibly()
        return awaitExit(handle, killGrace)
    }

    private fun awaitExit(handle: ProcessHandle, timeout: Duration): Boolean =
        try {
            handle.onExit().get(timeout.toMillis(), TimeUnit.MILLISECONDS)
            true
        } catch (_: TimeoutException) {
            false
        } catch (e: Exception) {
            System.err.println("Unexpected error waiting for daemon pid=${handle.pid()} to exit: ${e.message}")
            !handle.isAlive
        }

    companion object {
        fun forDaemonHome(path: Path): DefaultDaemonPool {
            val store = DaemonRecordStore.forDaemonHome(path)
            return DefaultDaemonPool(store, FullClasspathDaemonLauncher(store))
        }
    }
}
