package com.lumi.camera.guidance

import com.lumi.camera.camera.CaptureAdmission
import com.lumi.camera.camera.Crop
import com.lumi.camera.camera.Extent
import com.lumi.camera.camera.FrameGeometry
import com.lumi.camera.camera.GuideShutter
import com.lumi.camera.camera.captureReadiness
import com.lumi.camera.shotplan.RememberedComposition
import com.lumi.camera.vision.FaceBox
import com.lumi.camera.vision.SceneFrame
import com.lumi.camera.vision.SubjectPixels
import com.lumi.camera.vision.TrackedFace
import com.lumi.camera.vision.TrackedShift
import kotlin.math.cos
import kotlin.math.sin
import org.junit.Assert.*
import org.junit.Test

class Round7Wave1GuidanceTest {
    private val pose = Pose(1.0, 0.0, 0.0, 0.0)
    private val lens = Lens(1.0, 1.0, .5, .5)
    private val source = Observation(0, pose, lens, null)
    private val aligned = PoseGuide(Uv.CENTER, ready = true)
    private val geometry = FrameGeometry(Extent(300, 400), Crop(0, 0, 300, 400), 0)
    private fun yaw(degrees: Double): Pose {
        val half = Math.toRadians(degrees) / 2
        return Pose(cos(half), 0.0, sin(half), 0.0)
    }
    private fun steady(guide: PoseGuidance, live: Pose, optics: Lens, target: Observation): PoseGuide {
        var result = PoseGuide(null)
        for (i in 0..40) result = guide.update(live, optics, i * 20_000_000L, target, rollDeg = 0.0)
        return result
    }

    @Test fun e1TelephotoProjectionBlocksSnapAndShutterUntilCenteredAndStable() {
        val tele = lens.copy(fx = 4.0, fy = 4.0)
        val target = source.copy(lens = tele)
        val guidance = PoseGuidance(target)
        val shutter = GuideShutter(1)
        for (i in 0..40) {
            val result = guidance.update(yaw(1.9), tele, i * 20_000_000L)
            assertEquals(.13269, result.ring!!.distance(Uv.CENTER), .0001)
            assertFalse(result.ready)
            assertFalse(shutter.claim(result.ready))
        }
        for (i in 41..81) guidance.update(pose, tele, i * 20_000_000L)
        assertTrue(guidance.update(pose, tele, 1_640_000_000L).ready)
    }

    @Test fun e1ExitHysteresisAllowsNormalLensButRejectsLargeTelephotoDisplacement() {
        for (fx in listOf(1.0, 4.0)) {
            val optics = lens.copy(fx = fx, fy = fx)
            val target = source.copy(lens = optics)
            val guidance = PoseGuidance(target)
            assertTrue(steady(guidance, pose, optics, target).ready)
            assertEquals(fx == 1.0, guidance.update(yaw(2.4), optics, 820_000_000L).ready)
        }
    }

    private val face = TrackedFace(17, FaceBox(.40, .30, .60, .50))
    private val aim = Uv(.52, .37)
    private val frame = SceneFrame(0, 0, geometry, source, face.box, null, trackedFaces = listOf(face))
    private val closeup = RememberedComposition.closeup(frame, aim, 2f, 1f, face)!!

    @Test fun e2LockedFaceCarriesAimThroughTranslationAndTwoAxisResize() {
        assertEquals(2f, closeup.suggestedZoom)
        val stationary = closeup.directFaceShift(source, listOf(face), null)
        assertEquals(0.0, closeup.observation.pose.degreesTo(closeup.targetFor(pose, lens, stationary).pose), 1e-5)
        val current = source.copy(timeNs = 80_000_000)
        for (box in listOf(FaceBox(.65,.30,.85,.50), FaceBox(.60,.28,.90,.52))) {
            val shift = closeup.directFaceShift(current, listOf(face.copy(box = box)), stationary)!!
            val target = closeup.targetFor(pose, lens, shift)
            val expectedAim = Uv(box.left + .6 * (box.right - box.left), box.top + .35 * (box.bottom - box.top))
            assertTrue(RotationProjection(current, target).project(expectedAim)!!.distance(Uv.CENTER) <= .03)
            assertFalse(steady(PoseGuidance(target), closeup.observation.pose, target.lens, target).ready)
            assertTrue(steady(PoseGuidance(target), target.pose, target.lens, target).ready)
        }
    }

    @Test fun e2MissingOrReplacementFaceCannotAuthorizeTheCloseup() {
        assertNull(RememberedComposition.closeup(frame, aim, 2f, lockedFace = face.copy(id = null)))
        for (faces in listOf(emptyList(), listOf(face.copy(id = 18)), listOf(face))) {
            val shift = closeup.directFaceShift(source, faces, null)
            val evidence = closeup.readinessEvidence(0L, shift?.timeNs)
            assertEquals(faces == listOf(face), captureReadiness(aligned, 0, evidence, null, null, null, false,
                faceIdentityConfirmed = shift?.faceConfirmed == true).ready)
        }
    }

    @Test fun e3RefusalReleasesReservationAndOnlyOneAcceptedShotGetsFeedback() {
        val shutter = GuideShutter(7)
        var full = true
        var shots = 0
        var feedback = 0
        var cameraResult: CaptureAdmission? = null
        fun reserve() = shutter.reserve(true, { true }) { callback ->
            if (full) callback(false) else {
                shots++
                cameraResult = CaptureAdmission(callback)
            }
        }
        val first = reserve()!!
        assertNull(reserve())
        first(true) { feedback++ }
        assertFalse(shutter.fired)
        assertEquals(0, shots)
        assertEquals(0, feedback)
        full = false
        val retry = reserve()!!
        first(true) { feedback++ }
        repeat(2) { retry(true) { feedback++ } }
        assertEquals(0, feedback)
        assertFalse(shutter.fired)
        assertNull(reserve())
        cameraResult!!.finish(true)
        cameraResult!!.finish(true)
        cameraResult!!.finish(false)
        assertTrue(shutter.fired)
        assertNull(reserve())
        assertEquals(1, shots)
        assertEquals(1, feedback)
    }

    @Test fun e3PermissionDenialOrLostReadinessDoesNotStartOrConsumeShot() {
        var current = true
        var shots = 0
        var feedback = 0
        var starts = false
        val guide = GuideShutter(8)
        fun reserve() = guide.reserve(true, { current }) { report ->
            if (starts) shots++
            report(starts)
        }!!
        reserve()(false) { feedback++ }
        val pending = reserve()
        current = false
        pending(true) { feedback++ }
        assertEquals(0, shots)
        current = true
        reserve()(true) { feedback++ } // CameraX onError before onCaptureStarted
        assertFalse(guide.fired)
        assertEquals(0, feedback)
        starts = true
        reserve()(true) { feedback++ }
        pending(true) { feedback++ }
        assertEquals(1, shots)
        assertEquals(1, feedback)
    }

    private fun stepSequence(direction: StepDirection, scales: List<Double>): List<StepProgress> {
        val pixels = SubjectPixels(32, 32, IntArray(1024))
        val tracker = ParallaxStepTracker.fromBounds(direction, source, face.box, pixels)
        return scales.mapIndexed { i, scale ->
            val observation = source.copy(timeNs = i * 60_000_000L)
            tracker.update(observation, pixels, TrackedShift(0.0, 0.0, lens, observation.timeNs, true, scale))
        }
    }

    @Test fun e7FiveRetreatFramesRevokeCurrentStepAndShutterButPreserveCompletion() {
        val steps = stepSequence(StepDirection.CLOSER, List(8) { 1.18 } + List(10) { 1.0 })
        assertTrue(steps[7].satisfied)
        assertTrue(steps[11].satisfied)
        assertTrue(steps.drop(12).all { it.completedOnce && !it.satisfied })
        assertFalse(captureReadiness(aligned, 0, 0, steps[12], null, null, false).ready)
    }

    @Test fun e7OneFrameDipAndHysteresisBandDoNotCancelBackwardStep() {
        val steps = stepSequence(StepDirection.BACK, List(8) { .82 } + listOf(1.0) + List(8) { .885 } +
            List(5) { 1.0 } + List(8) { .82 })
        assertTrue(steps.subList(7, 17).all { it.satisfied })
        assertFalse(steps[21].satisfied)
        assertTrue(steps.last().satisfied)
    }
}
