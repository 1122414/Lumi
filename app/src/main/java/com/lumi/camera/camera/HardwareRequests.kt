package com.lumi.camera.camera

import com.google.common.util.concurrent.ListenableFuture
import java.util.concurrent.Executor

/** Called on the main thread. Treat Camera2 options and CameraX EV as one UI change. */
internal class HardwareRequests {
    var generation = 0L
        private set
    fun invalidate() { generation++ }

    fun apply(main: Executor, submit: () -> List<ListenableFuture<*>>, confirmed: () -> Unit,
        rejected: (Throwable) -> Unit) {
        val request = ++generation
        fun fail(error: Throwable) {
            if (generation != request) return
            invalidate()
            rejected(error)
        }
        try {
            val futures = submit()
            var remaining = futures.size
            for (future in futures) {
                future.addListener({
                    if (request == generation) {
                        runCatching { future.get() }.onSuccess {
                            if (--remaining == 0) confirmed()
                        }.onFailure(::fail)
                    }
                }, main)
            }
        } catch (error: RuntimeException) {
            fail(error)
        }
    }
}
