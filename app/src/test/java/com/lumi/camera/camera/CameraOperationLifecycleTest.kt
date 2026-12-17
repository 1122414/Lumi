package com.lumi.camera.camera

import com.google.common.util.concurrent.ListenableFuture
import com.lumi.camera.shotplan.SessionShotMemory
import com.lumi.camera.shotplan.SessionShotRecord
import com.lumi.camera.shotplan.ShotOrder
import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executor
import java.util.concurrent.TimeUnit

class CameraOperationLifecycleTest {
    private val direct = Executor { it.run() }
    private class HardwareFuture : CompletableFuture<Int>(), ListenableFuture<Int> {
        override fun addListener(listener: Runnable, executor: Executor) {
            whenComplete { _, _ -> executor.execute(listener) }
        }
    }

    @Test fun partialExposureSuccessCannotConfirmAndAnOldFutureCannotRollbackNewSettings() {
        val gate = HardwareRequests()
        val reports = mutableListOf<String>()
        val evA = HardwareFuture()
        val optionsA = HardwareFuture()
        gate.apply(direct, { listOf(evA, optionsA) }, { reports += "A" }, { reports += "failed A" })
        evA.complete(1)
        assertTrue(reports.isEmpty())
        val evB = HardwareFuture()
        val optionsB = HardwareFuture()
        gate.apply(direct, { listOf(evB, optionsB) }, { reports += "B" }, { reports += "failed B" })
        optionsA.completeExceptionally(IllegalStateException())
        optionsB.complete(1)
        evB.completeExceptionally(IllegalStateException())
        assertEquals(listOf("failed B"), reports)
    }

    @Test fun torchFailureCanRetryAndOldLensCannotConfirm() {
        val gate = HardwareRequests()
        var confirmed = false
        var rolledBack = 0
        fun request(future: HardwareFuture) {
            gate.apply(direct, { listOf(future) }, { confirmed = true }, { rolledBack++ })
        }
        val first = HardwareFuture()
        request(first)
        first.completeExceptionally(IllegalStateException())
        assertFalse(confirmed)
        assertEquals(1, rolledBack)
        val second = HardwareFuture()
        request(second)
        gate.invalidate()
        second.complete(1)
        assertFalse(confirmed)
        val retry = HardwareFuture()
        request(retry)
        retry.complete(1)
        assertTrue(confirmed)
    }

    @Test fun filterOnlyRebindKeepsUserEvWhileLensChangeClearsTransientCompensation() {
        val control = ExposureHardwareController(onMessage = {}, onExposureState = {}, onNativeProcessingState = {})
        assertTrue(control.setQuickEv(1.5f))
        control.releaseHardware(preserveExposure = true)
        assertEquals(1.5f, control.quickEvSteps, 0f)
        control.releaseHardware(preserveExposure = false)
        assertEquals(0f, control.quickEvSteps, 0f)
    }

    @Test fun dualSensorLockDisablesEvAndSingleLockUsesMeteredProduct() {
        val cap = CameraCapabilities(supportsManualSensor = true)
        val shutter = ManualExposureSettings(shutterNs = 10_000_000)
        assertFalse(shutter.bothSensorValuesLocked)
        assertTrue(shutter.oneSensorValueLocked)
        val baseline = ExposureBaseline(400, 20_000_000)
        assertEquals(800, ExposureSolver.resolve(shutter, cap, baseline).manualIso)
        val both = shutter.copy(iso = 100)
        assertTrue(both.bothSensorValuesLocked)
        assertFalse(both.oneSensorValueLocked)
        assertEquals(ExposureSolver.resolve(both, cap, baseline),
            ExposureSolver.resolve(both.copy(evSteps = 2f), cap, baseline))
    }

    @Test fun whiteBalanceFitsHalFloorWithoutChangingColdOrWarmOrdering() {
        for (temperature in listOf(2800, 3200, 5200, 7500)) {
            val (r, g, b) = ExposureSolver.kelvinToRgbGains(temperature)
            assertTrue(r >= 1f && g >= 1f && b >= 1f)
            assertEquals(1f, minOf(r, g, b), 0.00001f)
            if (temperature < 5200) assertTrue(b > r)
            if (temperature > 5200) assertTrue(r > b)
        }
    }

    @Test fun failedTargetFallsBackOnceAndBothLensesRemainSelectable() {
        val choice = LensBindingChoice(1)
        choice.request(0)
        assertEquals(0, choice.target)
        assertEquals(1, choice.active)
        assertTrue(choice.fallback())
        assertEquals(1, choice.target)
        assertFalse(choice.fallback())
        choice.request(0)
        choice.bound(0)
        assertEquals(0, choice.active)
        assertFalse(choice.fallback())
    }

    @Test fun countdownRejectsSwitchStopAndEvenImmediateRebindOfSameLens() {
        val frames = FrameGate()
        val start = ShutterSession(1, frames.session)
        assertTrue(start.canFire(ShutterSession(1, frames.session)))
        assertFalse(start.canFire(ShutterSession(0, frames.session)))
        assertFalse(start.canFire(null))
        frames.reset()
        assertFalse(start.canFire(ShutterSession(1, frames.session)))
    }

    @Test fun slowSaveAndOldLensCannotOverwriteLastShotOrRestartTtl() {
        val order = ShotOrder()
        val slow = order.shutter()
        val fast = order.shutter()
        assertTrue(order.accept(fast))
        assertFalse(order.accept(slow))
        val oldLens = order.shutter()
        order.switchLens()
        assertFalse(order.accept(oldLens))
        assertTrue(order.accept(order.shutter()))
        var elapsed = 10_000L
        val memory = SessionShotMemory(expiryMs = 200, now = { elapsed })
        val captured = elapsed
        elapsed += 150
        memory.record(SessionShotRecord(captured, "花", null, 1f, true, null, null, null))
        elapsed += 50
        assertEquals(1, memory.recentCount())
        elapsed++
        assertNull(memory.promptSummary())
    }

    @Test fun slowReferenceIsInterruptedAndReplacementRunsWhileProviderUnwinds() {
        val queue = ReferenceDecodeQueue()
        val reading = CountDownLatch(1)
        val unwinding = CountDownLatch(1)
        val release = CountDownLatch(1)
        val newImage = CountDownLatch(1)
        try {
            queue.submit {
                reading.countDown()
                try {
                    release.await(3, TimeUnit.SECONDS)
                } catch (_: InterruptedException) {
                    unwinding.countDown()
                    release.await(3, TimeUnit.SECONDS)
                }
            }
            assertTrue(reading.await(2, TimeUnit.SECONDS))
            queue.submit { newImage.countDown() }
            assertTrue(unwinding.await(2, TimeUnit.SECONDS))
            assertTrue(newImage.await(2, TimeUnit.SECONDS))
        } finally {
            release.countDown()
            queue.close()
        }
    }

    @Test fun reservedJpegCanArriveAfterSessionExitAndSavesExactlyOnce() {
        val queue = CapturePipeline(maxPending = 1, callbackExecutor = direct)
        try {
            val ticket = checkNotNull(queue.reserve())
            assertNull(queue.reserve())
            val uiActive = java.util.concurrent.atomic.AtomicBoolean(true)
            val writes = mutableListOf<String>()
            val done = CountDownLatch(1)
            uiActive.set(false)
            assertTrue(ticket.save({ writes.add("jpeg"); "row" }) {
                if (uiActive.get()) writes.add("review")
                done.countDown()
            })
            assertFalse(ticket.save({ writes.add("duplicate") }) {})
            assertTrue(done.await(2, TimeUnit.SECONDS))
            assertEquals(listOf("jpeg"), writes)
            assertEquals(0, queue.pendingCount)
            val beforeCapture = checkNotNull(queue.reserve())
            beforeCapture.cancel()
            beforeCapture.cancel()
            assertEquals(0, queue.pendingCount)
        } finally {
            queue.close()
        }
    }
}
