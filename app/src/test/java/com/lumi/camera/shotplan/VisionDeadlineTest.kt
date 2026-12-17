package com.lumi.camera.shotplan

import com.lumi.camera.FakeHttp
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import org.junit.Assert.*
import org.junit.Test

class VisionDeadlineTest {
    private val config = ModelConfig("https://example.test", "vision", "example")

    @Test fun slowErrorBodyChecksAbsoluteTimeOnEveryRead() {
        var now = 0L
        var count = 0
        val conn = object : FakeHttp() {
            override fun getResponseCode() = 400
            override fun getErrorStream() = object : InputStream() {
                override fun read() = error("use bulk read")
                override fun read(b: ByteArray, off: Int, len: Int): Int {
                    now += TimeUnit.SECONDS.toNanos(1)
                    count++
                    b[off] = 1
                    return 1
                }
            }
        }
        val call = VisionChat(config, TimeUnit.SECONDS.toNanos(3), { now }) { conn }
        val failure = assertThrows(ModelFailure::class.java) { call.postJson(byteArrayOf(1)) }
        assertEquals(ConnectionResult.UNREACHABLE, failure.kind)
        assertEquals(3, count)
    }

    private class BlockedUpload(val entered: CountDownLatch) : FakeHttp() {
        private val release = CountDownLatch(1)
        override fun disconnect() { release.countDown() }
        override fun getOutputStream() = object : OutputStream() {
            override fun write(b: Int) {
                entered.countDown()
                check(release.await(4, TimeUnit.SECONDS)) { "disconnect did not run" }
                throw IOException("closed")
            }
        }
    }

    @Test fun watchdogInterruptsBlockedUploadWithoutFurtherReads() {
        val entered = CountDownLatch(1)
        val conn = BlockedUpload(entered)
        val call = VisionChat(config, System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(350), System::nanoTime) { conn }
        val failure = assertThrows(ModelFailure::class.java) { call.postJson(byteArrayOf(1)) }
        assertEquals(0L, entered.count)
        assertEquals(ConnectionResult.UNREACHABLE, failure.kind)
    }

    @Test fun cancellingCritiqueOwnerDisconnectsItsWorker() = runBlocking {
        val pool = Executors.newSingleThreadExecutor()
        val entered = CountDownLatch(1)
        val call = VisionChat(config, System.nanoTime() + TimeUnit.SECONDS.toNanos(30), System::nanoTime) { BlockedUpload(entered) }
        try {
            val dialog = launch(start = CoroutineStart.UNDISPATCHED) {
                call.executeCancellable(pool) { call.postJson(byteArrayOf(1)) }
                fail("closed dialog received a result")
            }
            assertTrue(entered.await(2, TimeUnit.SECONDS))
            dialog.cancelAndJoin()
            // The same worker must now be able to pick up another job.
            pool.submit {}.get(2, TimeUnit.SECONDS)
            Unit
        } finally { pool.shutdownNow() }
    }

    @Test fun critiqueCanExpireInQueueWithoutSending() = runBlocking {
        lateinit var queued: Runnable
        var sent = false
        val call = VisionChat(config, System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(200), System::nanoTime)
        val result = call.executeCancellable({ queued = it }) { sent = true }
        assertTrue(result.isFailure)
        queued.run()
        assertFalse(sent)
    }

    @Test fun explicitCancelReleasesAllFourOccupiedWorkers() {
        val pool = Executors.newFixedThreadPool(4)
        val entered = CountDownLatch(4)
        val calls = List(4) { VisionChat(config, System.nanoTime() + TimeUnit.SECONDS.toNanos(30),
            System::nanoTime) { BlockedUpload(entered) } }
        try {
            val results = calls.map { call -> pool.submit<ModelFailure> {
                assertThrows(ModelFailure::class.java) { call.postJson(byteArrayOf(1)) }
            } }
            assertTrue(entered.await(3, TimeUnit.SECONDS))
            calls.forEach(VisionChat::cancel)
            results.forEach { assertEquals(ConnectionResult.UNREACHABLE, it.get(2, TimeUnit.SECONDS).kind) }
        } finally { pool.shutdownNow() }
    }
}
