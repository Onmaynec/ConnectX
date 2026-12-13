package dev.connectx.app.connectivity

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.Future
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

internal data class ProbeViewState(
    val stage: ProbeStage? = null,
    val completed: List<ProbeStep> = emptyList(),
    val report: ConnectivityReport? = null,
    val cancelled: Boolean = false,
    val unavailable: Boolean = false,
)

/** Owned by the screen, independent of lazy row composition. Public methods run on the UI thread. */
internal class ProbeController(
    private val open: () -> ProbeTransport,
    private val post: (() -> Unit) -> Unit,
    private val build: () -> ProbeBuild? = { null },
    private val onResult: (ConnectivityReport) -> Unit = {},
    private val onCancelled: () -> Unit = {},
) : AutoCloseable {
    private class Attempt {
        val transport = AtomicReference<ProbeTransport?>(null)
        var future: Future<*>? = null
    }

    private val executor = ThreadPoolExecutor(1, 1, 0, TimeUnit.MILLISECONDS, ArrayBlockingQueue(1)) { task ->
        Thread(task, "connectx-direct-diagnostics").apply { isDaemon = true }
    }
    private var active: Attempt? = null
    var state by mutableStateOf(ProbeViewState())
        private set

    fun start(input: String) {
        if (active != null || executor.isShutdown) return
        val attempt = Attempt()
        active = attempt
        state = ProbeViewState(stage = ProbeStage.DNS)
        try {
            attempt.future = executor.submit {
                val result = try {
                    val probe = ConnectivityProbe({ open().also { attempt.transport.set(it) } })
                    val report = probe.run(input) { stage, steps ->
                        post {
                            if (active === attempt) state = ProbeViewState(stage, steps)
                        }
                    }
                    if (Thread.currentThread().isInterrupted) report
                    else report.copy(build = runCatching { build() }.getOrNull())
                } catch (_: Exception) {
                    null
                } finally {
                    attempt.transport.set(null)
                }
                post {
                    if (active === attempt) {
                        active = null
                        state = ProbeViewState(report = result, unavailable = result == null)
                        if (result != null) onResult(result)
                    }
                }
            }
        } catch (_: java.util.concurrent.RejectedExecutionException) {
            active = null
            state = ProbeViewState(unavailable = true)
        }
    }

    fun cancel() {
        val attempt = active ?: return
        active = null
        attempt.transport.get()?.cancel()
        attempt.future?.cancel(true)
        executor.purge()
        state = ProbeViewState(cancelled = true)
        onCancelled()
    }

    fun clearResult() {
        if (active == null) state = ProbeViewState()
    }

    override fun close() {
        cancel()
        executor.shutdownNow()
    }
}
