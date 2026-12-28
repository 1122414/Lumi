package com.lumi.camera.camera

import com.lumi.camera.guidance.*
import com.lumi.camera.ui.dragWheel
import com.lumi.camera.ui.wheelStop
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.tan
import org.junit.Assert.*
import org.junit.Test

class ZoomOpticsTest {
    @Test fun narrowWideAngleRangesUseRealMinimum() {
        for (min in listOf(0.91f, 0.92f)) for (max in listOf(min, 1f, 8f)) {
            val stops = resolveZoomStops(listOf(1f), min, max)
            assertEquals(min, stops.first(), 0f)
            org.junit.Assert.assertTrue(stops.all { it in min..max })
        }
    }

    @Test fun keyStopsUseEquivalentFieldsOfViewAndTheConfirmedStockShortcut() {
        val main = 5.59f / 10.24f
        val tele = 7.1f / 6.5536f
        assertEquals(listOf(1f, 2f), lensZoomStops(main, listOf(main, tele), "other"))
        assertEquals(listOf(1f, 2f, 4f), lensZoomStops(main, listOf(main, tele), "PKX110"))
        assertEquals(listOf(1f, 2f), lensZoomStops(main, listOf(main, tele), "PKX110", rear = false))
        assertEquals(listOf(1f), lensZoomStops(null, emptyList(), "unknown"))
        assertEquals(listOf(0.6f, 1f, 3.5f), lensZoomStops(1f, listOf(0.6f, 1f, 3.5f, Float.NaN), "other"))
    }

    @Test fun resolveZoomStopsSynthesizesMultiFocalShortcutsWhenPhysicalIdsAreHidden() {
        // OnePlus Ace 2 / Ace 2 Pro (logical camera exposes 1..10× without physicalCameraIds)
        assertEquals(listOf(1f, 2f, 3f, 5f), resolveZoomStops(listOf(1f), 1f, 10f, rear = true))
        // Devices exposing ultrawide via minZoomRatio=0.6f without physicalCameraIds
        assertEquals(listOf(0.6f, 1f, 2f, 3f), resolveZoomStops(listOf(1f), 0.6f, 10f, rear = true))
        // PKX110 keeps its 1×, 2×, 4× layout
        assertEquals(listOf(1f, 2f, 4f), resolveZoomStops(listOf(1f, 2f, 4f), 1f, 20f, rear = true))
        // Flagship triple-lens (0.6×, 1×, 3×) gains 2× shortcut
        assertEquals(listOf(0.6f, 1f, 2f, 3f), resolveZoomStops(listOf(0.6f, 1f, 3f), 0.6f, 30f, rear = true))
        // Front camera exposes wide selfie if min < 0.92f without cluttering telephoto stops
        assertEquals(listOf(0.8f, 1f), resolveZoomStops(listOf(1f), 0.8f, 2f, rear = false))
        assertEquals(listOf(1f), resolveZoomStops(listOf(1f), 1f, 2f, rear = false))
    }

    @Test fun dialAccumulatesSmallMovesAndCanStopBetweenLenses() {
        val distance = -0.63 * kotlin.math.ln(2.8 / 2.0)
        var raw = 2.0
        repeat(30) { raw = dragWheel(raw, distance / 30, 1f, 20f) }
        assertEquals(2.8f, wheelStop(raw, 1f, 20f), 0f)
        assertEquals(2f, wheelStop(dragWheel(raw, -distance, 1f, 20f), 1f, 20f), 0f)
        assertEquals(0.65f, wheelStop(dragWheel(2.0, 9.0, 0.65f, 7.54f), 0.65f, 7.54f), 0f)
        assertEquals(7.54f, wheelStop(dragWheel(2.0, -9.0, 0.65f, 7.54f), 0.65f, 7.54f), 0f)
    }

    @Test fun effectiveFocalUsesTheAppliedFieldOfViewAndRejectsTransitionFrames() {
        for (ratio in listOf(0.6f, 1f, 2f, 3.25f)) {
            assertEquals(5f*ratio, zoomedFocal(5f, ratio, ratio)!!, 0.0001f)
        }
        assertEquals(5f * 1.98f, zoomedFocal(5f, 1.98f, 2.0f)!!, 0.0001f)
        assertNull(zoomedFocal(5f, 1f, 2f))
        assertNull(zoomedFocal(null, 2f, 2f))
        assertNull(zoomedFocal(5f, Float.NaN, 2f))
        assertNull(zoomedFocal(5f, 2f, Float.NaN))
    }

    private fun pendingFocalReading(action: (FrameFocals, Thread) -> Unit): Pair<Float?, Boolean> {
        val focals = FrameFocals(waitNs = TimeUnit.SECONDS.toNanos(5))
        val lookup = FutureTask {
            val reading = focals.effectiveFocal(100L, 2f, 640, 480, true, 5f)
            reading to Thread.currentThread().isInterrupted
        }
        val worker = Thread(lookup).apply { start() }
        try {
            val until = System.nanoTime() + TimeUnit.SECONDS.toNanos(2)
            while (worker.state != Thread.State.TIMED_WAITING && !lookup.isDone && System.nanoTime() < until) {
                Thread.sleep(1)
            }
            assertEquals(Thread.State.TIMED_WAITING, worker.state)
            action(focals, worker)
            return lookup.get(2, TimeUnit.SECONDS)
        } finally {
            worker.interrupt()
            worker.join(2000)
        }
    }

    @Test fun aDelayedFocalReadingOnlyUnblocksTheIdenticalCameraTimestamp() {
        val result = pendingFocalReading { focals, _ ->
            focals.record(101L, 9f, 1f, null)
            focals.record(100L, 5f, 2f, null)
        }
        assertEquals(10f to false, result)
    }

    @Test fun resetAndInterruptionCancelPendingFramesEvenIfTheNextCameraReusesTheirTimestamp() {
        val reset = pendingFocalReading { focals, _ ->
            focals.reset()
            focals.record(100L, 5f, 2f, null)
        }
        assertEquals(null to false, reset)
        val interrupted = pendingFocalReading { _, worker -> worker.interrupt() }
        assertEquals(null to true, interrupted)
    }

    @Test fun missingOrMismatchedOpticsExpireWithoutBorrowingAnAdjacentFrame() {
        val focals = FrameFocals()
        fun read(ts: Long, requested: Float = 1f) = focals.effectiveFocal(ts, requested, 640, 480, true, null)
        focals.record(5, 5f, 1f, null)
        assertEquals(5f, read(5)!!, .0001f)
        assertNull(read(6))
        assertNull(read(5, 2f))
        focals.record(7, 10f, 2f, null)
        assertEquals(10f, read(7, 2f)!!, .0001f)
        focals.reset()
        assertNull(read(7, 2f))
        focals.record(8, 10f, 2f, null)
        assertNull(read(8, 2f))
        for (t in 9L..41L) focals.record(t, 5f, 1f, null)
        assertNull(read(9))
        assertEquals(5f, read(10)!!, .0001f)
    }

    @Test fun theSameRotationMovesTheRingTwiceAsFarAtDoubleZoom() {
        val turn = Math.toRadians(3.0)
        val pose = Pose(cos(turn/2), 0.0, -sin(turn/2), 0.0)
        for (ratio in listOf(1f, 2f)) {
            val fx = zoomedFocal(1f, ratio, ratio)!!.toDouble()
            val source = Observation(0L, Pose(1.0,0.0,0.0,0.0), Lens(fx,fx,.5,.5), null)
            val projected = RotationProjection(source, source.copy(pose = pose)).project(Uv.CENTER)!!
            assertEquals(0.5-ratio*tan(turn), projected.x, 1e-6)
        }
    }
}
