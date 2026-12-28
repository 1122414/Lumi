package com.lumi.camera.vision

import com.lumi.camera.guidance.*
import com.google.android.gms.tasks.TaskCompletionSource
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import org.junit.Assert.*
import org.junit.Test

class DetectorLifecycleTest {
    @Test fun sharedFrameLivesUntilBothIndependentDetectorsFinishInEitherOrder() {
        for (faceFirst in listOf(false, true)) {
            var disposed = 0
            val lease = FrameLease { disposed++ }
            val face = TaskCompletionSource<Int>()
            val body = TaskCompletionSource<Int>()
            if (faceFirst) face.setResult(1)
            assertSame(face.task, lease.retainUntilComplete(face.task))
            assertSame(body.task, lease.retainUntilComplete(body.task))
            assertNull(lease.retainUntilComplete<Int>(null))
            lease.release()
            assertEquals(0, disposed)
            body.setException(IllegalStateException("detector failed"))
            if (!faceFirst) {
                assertEquals(0, disposed)
                face.setResult(1)
            }
            assertEquals(1, disposed)
        }
    }

    @Test fun latePrepareCannotReopenClosedNativeEngine() {
        val created = AtomicInteger()
        val released = AtomicInteger()
        val detector = DetectorEngine {
            created.incrementAndGet()
            AutoCloseable { released.incrementAndGet() }
        }
        detector.useEngine { }
        val pool = Executors.newSingleThreadExecutor()
        val begin = CountDownLatch(1)
        try {
            val late = pool.submit<Boolean> {
                begin.await()
                detector.useEngine { true } ?: false
            }
            detector.close()
            begin.countDown()
            assertFalse(late.get(2, TimeUnit.SECONDS))
            detector.close()
            assertEquals(1, created.get())
            assertEquals(1, released.get())
        } finally { begin.countDown(); pool.shutdownNow() }
    }

    @Test fun aRequestTimeoutCancelsDetectorWorkAndTimedOutMlInputLivesUntilCompletion() {
        val task = FutureTask { listOf(1) }
        assertNull(task.awaitDetection(1L))
        assertTrue(task.isCancelled)
        var recycled = 0
        val bitmap = FrameLease { recycled++ }
        bitmap.retain() // still-running ML task
        bitmap.retain() // JPEG consumer
        bitmap.release() // analyzer closes ImageProxy
        bitmap.release() // JPEG completes
        assertEquals(0, recycled)
        bitmap.release() // ML completion listener
        assertEquals(1, recycled)
    }

    @Test fun discardObsoleteRequestsWithoutInterruptingAFileReadInsideTheDetector() {
        for (replace in listOf(false, true)) {
            val slot = SubjectTrackingSlot()
            val started = CountDownLatch(1)
            val release = CountDownLatch(1)
            val finished = CountDownLatch(1)
            val interrupted = AtomicBoolean()
            val worker = Executors.newSingleThreadExecutor()
            try {
                val task = worker.submit {
                    started.countDown()
                    try {
                        release.await()
                        interrupted.set(Thread.currentThread().isInterrupted)
                    } catch (_: InterruptedException) {
                        interrupted.set(true)
                    } finally {
                        finished.countDown()
                    }
                }
                assertTrue(started.await(2, TimeUnit.SECONDS))
                if (replace) {
                    slot.schedule(slot.current.generation) { task }
                    slot.replace()
                } else {
                    assertNull(task.awaitDetection(1L))
                }
                assertTrue(task.isCancelled)
                release.countDown()
                assertTrue(finished.await(2, TimeUnit.SECONDS))
                assertFalse("replace=$replace", interrupted.get())
            } finally {
                release.countDown()
                worker.shutdownNow()
            }
        }
    }

    @Test fun replacingSubjectCancelsWorkAndRejectsALatePublish() {
        val slot = SubjectTrackingSlot()
        val obs = Observation(1L, Pose(1.0, 0.0, 0.0, 0.0), Lens(1.0, 1.0, 0.5, 0.5), null)
        val step = ParallaxStepTracker.fromBounds(StepDirection.LEFT, obs, FaceBox(0.2, 0.2, 0.4, 0.5),
            SubjectPixels(32, 32, IntArray(1024)))
        slot.replace(step = step)
        assertSame(step, slot.current.step)
        val old = slot.current.generation
        val task = FutureTask { true }
        slot.schedule(old) { task }
        val result = AsyncDetections(1L, Pose(1.0, 0.0, 0.0, 0.0), Lens(1.0, 1.0, 0.5, 0.5), emptyList(), old)
        slot.publish(result)
        slot.replace()
        assertTrue(task.isCancelled)
        val current = slot.current.generation
        assertTrue(current > old)
        assertNull(slot.current.step)
        slot.publish(result)
        assertNull(slot.take(current))
        slot.publish(result.copy(generation = current))
        assertNull(slot.take(old))
        assertEquals(current, slot.take(current)?.generation)
    }
}
