package com.lumi.camera.observability

import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import org.junit.Assert.*
import org.junit.Test

class DebugSampleStoreTest {
    @Test fun offlineJpegRunsOnWorkerAndHasNoPreviousReplyEvenWithQueuedWrites() {
        val worker = Executors.newSingleThreadExecutor()
        val queue = DebugSampleQueue(worker)
        val gate = CountDownLatch(1)
        val saved = mutableListOf<DebugSample>()
        val caller = Thread.currentThread()
        var encoderThread: Thread? = null
        try {
            worker.execute { gate.await() }
            val cloudJpeg = byteArrayOf(1)
            queue.submit(DebugSample(cloudJpeg, cloudReply = "场景一", cloudLatencyMs = 800), null, saved::add)
            cloudJpeg[0] = 9
            queue.submit(DebugSample(firstAdviceMs = 251), {
                encoderThread = Thread.currentThread()
                byteArrayOf(2)
            }, saved::add)
            queue.tag(saved::add)
            gate.countDown()
            worker.submit { }.get(2, TimeUnit.SECONDS)
            assertNotSame(caller, encoderThread)
            assertArrayEquals(byteArrayOf(1), saved[0].jpeg)
            assertEquals("场景一", saved[0].cloudReply)
            assertEquals(3, saved.size)
            for (s in saved.drop(1)) {
                assertArrayEquals(byteArrayOf(2), s.jpeg)
                assertEquals(251L, s.firstAdviceMs)
                assertNull(s.cloudReply)
                assertNull(s.cloudLatencyMs)
            }
        } finally { gate.countDown(); worker.shutdownNow() }
    }
}
