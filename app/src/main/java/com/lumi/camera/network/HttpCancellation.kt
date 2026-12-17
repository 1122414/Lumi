package com.lumi.camera.network

import java.io.IOException
import java.net.HttpURLConnection
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/** One handle per operation, including successive redirects or retries. */
internal class HttpCancellation {
    private val cancelled = AtomicBoolean()
    private val active = AtomicReference<HttpURLConnection?>()
    val isCancelled: Boolean get() = cancelled.get()

    fun attach(connection: HttpURLConnection) {
        active.set(connection)
        checkActive()
    }

    fun detach(connection: HttpURLConnection) {
        active.compareAndSet(connection, null)
    }

    fun checkActive() {
        if (isCancelled) throw IOException("CANCELLED")
    }

    fun cancel() {
        cancelled.set(true)
        active.getAndSet(null)?.let { connection ->
            disconnects.execute { runCatching { connection.disconnect() } }
        }
    }

    private companion object {
        val disconnects = Executors.newCachedThreadPool { task ->
            Thread(task, "Lumi-HTTP-disconnect").apply { isDaemon = true }
        }
    }
}
