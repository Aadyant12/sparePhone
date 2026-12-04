package dev.deskhand.skills

import dev.deskhand.core.Log
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import java.util.concurrent.atomic.AtomicInteger

/** Brings the dock back after a run. The Android implementation starts DockActivity. */
interface DockPresenter {
    /** True while the dock is the foreground activity. */
    val isDockInFront: Boolean
    fun showDock()
}

/**
 * One screen, one queue: skill runs, teach sessions and repairs all take over the screen, so they
 * run strictly one at a time. After each job the dock is brought back to the front (if requested).
 */
class RunQueue(private val scope: CoroutineScope, private val presenter: DockPresenter? = null) {

    private class QueuedJob<T>(
        val label: String,
        val returnToDock: Boolean,
        val block: suspend () -> T,
        val result: CompletableDeferred<T>,
    )

    private var channel = Channel<QueuedJob<*>>(Channel.UNLIMITED)
    private var closed = false
    private val _busy = MutableStateFlow(false)
    private val _current = MutableStateFlow<String?>(null)
    private val pendingCount = AtomicInteger(0)
    private var worker: Job? = null

    /** True while a job owns the screen. The HID deck refuses user taps while this is true. */
    val busy: StateFlow<Boolean> get() = _busy
    val current: StateFlow<String?> get() = _current
    val pending: Int get() = pendingCount.get()

    fun start() {
        if (worker != null) return
        if (closed) { channel = Channel(Channel.UNLIMITED); closed = false }
        val ch = channel
        worker = scope.launch {
            for (job in ch) {
                pendingCount.decrementAndGet()
                execute(job)
            }
        }
    }

    private suspend fun <T> execute(job: QueuedJob<T>) {
        _busy.value = true
        _current.value = job.label
        try {
            job.result.complete(job.block())
        } catch (t: Throwable) {
            Log.e("queue job '${job.label}' failed", t)
            job.result.completeExceptionally(t)
        } finally {
            _current.value = null
            _busy.value = false
            if (job.returnToDock && pendingCount.get() == 0) {
                runCatching { presenter?.showDock() }.onFailure { Log.w("showDock failed", it) }
            }
        }
    }

    fun <T> submit(label: String, returnToDock: Boolean = true, block: suspend () -> T): Deferred<T> {
        val d = CompletableDeferred<T>()
        pendingCount.incrementAndGet()
        val sent = channel.trySend(QueuedJob(label, returnToDock, block, d))
        if (sent.isFailure) {
            pendingCount.decrementAndGet()
            d.completeExceptionally(IllegalStateException("run queue is closed"))
        }
        return d
    }

    suspend fun <T> run(label: String, returnToDock: Boolean = true, block: suspend () -> T): T =
        submit(label, returnToDock, block).await()

    fun stop() {
        closed = true
        channel.close()
        worker?.cancel()
        worker = null
    }
}
