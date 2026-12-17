package com.lumi.camera.camera

import java.util.concurrent.Executor
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger

internal data class CaptureQueueState(
    val pendingCount: Int = 0,
) {
    val isProcessing: Boolean get() = pendingCount > 0
}

// Bounded asynchronous post-capture processing pipeline.
// Keeps the shutter button immediately responsive while heavy crop / offscreen GL filter / EXIF /
// MediaStore writes finish off the camera analysis thread without OOM spikes.
internal class CapturePipeline(
    private val maxPending: Int = 4,
    private val callbackExecutor: Executor,
    private val processorExecutor: ExecutorService = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "LumiCapturePipeline").apply { isDaemon = false }
    },
    private val onStateChanged: (CaptureQueueState) -> Unit = {},
    private val onError: (Throwable) -> Unit = {},
) {
    private val pending = AtomicInteger(0)
    @Volatile private var closed = false

    val pendingCount: Int get() = pending.get()

    /** Reserve at shutter time, before CameraX owns a JPEG. The UI can disappear after this. */
    fun reserve(): Reservation? {
        if (closed) return null
        while (true) {
            val cur = pending.get()
            if (cur >= maxPending) return null
            if (pending.compareAndSet(cur, cur + 1)) {
                publish()
                return Reservation()
            }
        }
    }

    inner class Reservation internal constructor() {
        private val claimed = java.util.concurrent.atomic.AtomicBoolean()

        fun cancel() {
            if (claimed.compareAndSet(false, true)) {
                pending.decrementAndGet()
                publish()
            }
        }

        fun <T> save(work: () -> T?, onComplete: (T?) -> Unit): Boolean =
            claimed.compareAndSet(false, true) && enqueue(work, onComplete)
    }

    fun <T> submit(work: () -> T?, onComplete: (T?) -> Unit): Boolean =
        reserve()?.save(work, onComplete) == true

    private fun <T> enqueue(work: () -> T?, onComplete: (T?) -> Unit): Boolean {
        return try {
            processorExecutor.execute {
                val result = try {
                    work()
                } catch (t: Throwable) {
                    runCatching { onError(t) }
                    null
                } finally {
                    pending.decrementAndGet()
                    publish()
                }
                if (!closed) {
                    callbackExecutor.execute {
                        if (!closed) onComplete(result)
                    }
                }
            }
            true
        } catch (_: RuntimeException) {
            pending.decrementAndGet()
            publish()
            false
        }
    }

    fun close() {
        closed = true
        processorExecutor.shutdown()
    }

    private fun publish() {
        if (closed) return
        callbackExecutor.execute {
            if (!closed) onStateChanged(CaptureQueueState(pendingCount = pendingCount))
        }
    }
}
