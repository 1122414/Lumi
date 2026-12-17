package com.lumi.camera.camera

import com.lumi.camera.guidance.*
import com.lumi.camera.shotplan.DirectorCategory
import com.lumi.camera.shotplan.DirectorCue
import com.lumi.camera.shotplan.ProactivityMode
import com.lumi.camera.ui.resolveGuidanceBanner
import com.lumi.camera.vision.HeadLine
import org.junit.Assert.*
import org.junit.Test

class CaptureReadinessTest {
    @Test fun holdingTheTargetDoesNotAuthorizeAnEarlyShot() {
        val guide = PoseGuidance(target)
        fun at(ms: Long, roll: Double = 0.0) = guide.update(target.pose, target.lens, ms * 1_000_000, rollDeg = roll)
        for (ms in 0L..500L step 100L) {
            val current = at(ms)
            assertTrue(current.settling)
            assertFalse(current.ready)
        }
        val ready = at(600)
        assertFalse(ready.settling)
        assertTrue(ready.ready)
        val tilted = at(650, 8.0)
        assertFalse(tilted.ready)
        assertFalse(tilted.settling)
    }

    @Test fun countdownAndShutterProtectFramingWithoutBypassingConfirmation() {
        val shutter = GuideShutter(1)
        assertFalse(shutter.framingCommitted)
        shutter.countingDown = true
        assertTrue(shutter.framingCommitted)
        assertFalse(shutter.claim(ready = false))
        shutter.countingDown = false
        assertFalse(shutter.framingCommitted)
        val shot = shutter.reserve(true, { true }) { complete -> complete(true) }!!
        assertTrue(shutter.framingCommitted)
        shot(true) {}
        assertTrue(shutter.fired && shutter.framingCommitted)
        assertFalse(GuideShutter(2).framingCommitted)
    }

    private val now = 1_000_000_000L
    private val target = Observation(0L, Pose(1.0, 0.0, 0.0, 0.0), Lens(1.0, 1.0, 0.5, 0.5), null)
    private val aligned = PoseGuidance(target).let { guidance ->
        for (t in 0L until now step 100_000_000L) guidance.update(target.pose, target.lens, t)
        guidance.update(target.pose, target.lens, now)
    }
    private val step = StepProgress(StepDirection.LEFT, 0.4f, satisfied = false)
    private val background = DirectorCue(DirectorCategory.BACKGROUND, "向左挪半步避开路牌")

    @Test fun steadyPoseRequiresFreshSubjectEvidenceBeforeItCanTriggerCapture() {
        assertTrue(aligned.ready)
        for (missing in listOf(null, now - RotationGuidance.FRESH_NS - 1, now + 1)) {
            val result = captureReadiness(aligned, now, missing, null, null, null, false)
            assertFalse(result.ready)
            assertEquals("已对齐 · 正在确认主体", result.alignedHint)
        }
        assertTrue(captureReadiness(aligned, now, now - RotationGuidance.FRESH_NS, null, null, null, false).ready)
        assertFalse(captureReadiness(aligned.copy(ready = false), now, now, null, null, null, false).ready)
    }

    @Test fun aFreshTextureMatchCannotAuthorizeAnUnconfirmedFace() {
        assertTrue(aligned.ready)
        assertFalse(captureReadiness(aligned, now, now, null, null, null, false, faceIdentityConfirmed = false).ready)
        assertTrue(captureReadiness(aligned, now, now, null, null, null, false, faceIdentityConfirmed = true).ready)
    }

    @Test fun pureRememberedPoseUsesLiveSensorTimeAndBackgroundCanBeConfirmed() {
        val geometry = FrameGeometry(Extent(96, 128), Crop(0, 0, 96, 128), 0)
        val scene = com.lumi.camera.vision.SceneFrame(1, 0, geometry, target, null, null)
        val memory = com.lumi.camera.shotplan.RememberedComposition.remembered(scene)!!
        fun ready(sensorNs: Long?) = captureReadiness(aligned, now, memory.readinessEvidence(sensorNs, null),
            null, null, null, false).ready
        assertTrue(ready(now))
        assertFalse(ready(null))
        assertFalse(ready(now - RotationGuidance.FRESH_NS - 1))
        val horizon = captureReadiness(aligned, now, now, null, null, null, true, headLine = HeadLine.CHECK)
        assertFalse(horizon.ready)
        assertTrue(horizon.alignedHint!!.contains("水平线穿头"))
        for (direction in listOf(HeadLine.RAISE, HeadLine.LOWER)) {
            val warning = captureReadiness(aligned, now, now, null, null, null, true, headLine = direction)
            assertFalse(warning.ready)
            assertEquals(direction.tip, warning.alignedHint)
            val stale = captureReadiness(aligned, now, now - RotationGuidance.FRESH_NS - 1,
                null, null, null, true, headLine = direction)
            assertFalse(stale.ready)
            assertEquals("已对齐 · 正在确认主体", stale.alignedHint)
        }
        assertTrue(captureReadiness(aligned, now, now, null, null, null, true).ready)
        assertTrue(captureReadiness(aligned, now, now, null, null, background, false, backgroundConfirmed = true).ready)
        assertFalse(captureReadiness(aligned, now, now, null, null, background, false,
            faceIdentityConfirmed = false, backgroundConfirmed = true).ready)
    }

    @Test fun ageGapsHoldTheDisplayButCannotRearmOrAuthorizeTheShutter() {
        val cycle = GuideShutter(1)
        val display = ReadyDisplay()
        var displayed = 0
        var shots = 0
        for (tick in 0 until 180) {
            val t = tick * 16_666_667L
            val age = 210_000_000L + t % 66_666_667L
            val strict = captureReadiness(aligned, now + t, now + t - age, null, null, null, false).ready
            if (display.displayReady(strict, ageGap = !strict, now = now + t)) displayed++
            if (tick >= 27 && cycle.claim(strict)) shots++
        }
        assertEquals(180, displayed)
        assertEquals(1, shots)
        assertFalse(display.displayReady(false, ageGap = false, now = now + 3_000_000_000L))
        assertFalse(GuideShutter(2).claim(false))
        assertTrue(GuideShutter(3).claim(true))
    }

    @Test fun unresolvedStepAndZoomEachPreventReadyUntilBothActionsAreComplete() {
        val moving = captureReadiness(aligned, now, now, step, 2f, background, false)
        assertFalse(moving.ready)
        assertEquals("已对齐 · 向左挪半步", moving.alignedHint)
        val done = step.copy(progress = 1f, satisfied = true)
        val switchingLens = captureReadiness(aligned, now, now, done, 2f, background, false)
        assertFalse(switchingLens.ready)
        assertEquals("已对齐 · 请切至 2×", switchingLens.alignedHint)
        assertTrue(captureReadiness(aligned, now, now, done, null, background, false).ready)
    }

    @Test fun backgroundInstructionStaysVisibleWhenAlignedEvenDuringCloudRefinement() {
        val result = captureReadiness(aligned, now, now, null, null, background, false)
        assertFalse(result.ready)
        val frame = Viewfinder(hasTarget = true, ring = Point(500f, 500f), ready = result.ready,
            alignedHint = result.alignedHint, isOfflineBaseline = true)
        for (status in listOf(null, "端侧已就绪 · 云端精修中…")) {
            val banner = resolveGuidanceBanner(frame, true, false, status, true, false, ProactivityMode.MANUAL)!!
            assertEquals("已对齐 · 向左挪半步避开路牌", banner.text)
            assertFalse(banner.ready)
        }
        val advisory = captureReadiness(aligned, now, now, null, null, background, true)
        assertTrue(advisory.ready)
        assertEquals("已对齐 · 检查背景", advisory.alignedHint)
    }
}
