package com.lumi.camera.shotplan

import com.lumi.camera.camera.Crop
import com.lumi.camera.camera.Extent
import com.lumi.camera.camera.FrameGeometry
import com.lumi.camera.guidance.Lens
import com.lumi.camera.guidance.Observation
import com.lumi.camera.guidance.Pose
import com.lumi.camera.guidance.PoseGuidance
import com.lumi.camera.guidance.Uv
import com.lumi.camera.vision.FaceBox
import com.lumi.camera.vision.SceneFrame
import com.lumi.camera.vision.SubjectOutline
import com.lumi.camera.vision.SubjectPixels
import com.lumi.camera.vision.TrackedFace
import com.lumi.camera.vision.TrackedShift
import org.junit.Assert.*
import org.junit.Test

class KeepPortraitTest {
    @Test fun keepAnAlreadyBalancedPortraitButLeaveSpaceInTheDirectionOfTheGaze() {
        val front = FaceBox(.40, .23, .60, .46)
        val body = FaceBox(.28, .14, .72, .85)
        fun plan(yaw: Float, preset: CompositionPreset = CompositionPreset.AUTO): Recommendation {
            val person = SubjectCandidate(1, "人物", true, body, Uv(.5,.32), associatedFace = front,
                associatedTrackingId = 8, headEulerAngleY = yaw)
            val scene = frame.copy(faces = listOf(front), box = front, trackedFaces = listOf(TrackedFace(8, front, yaw)))
            return OnDeviceCompositionAdvisor.advise(scene, listOf(person), preset, 1f, listOf(1f,2f))!!
        }
        val centered = plan(0f)
        assertEquals(CompositionChoice.KEEP, centered.choice)
        assertEquals(Uv.CENTER, centered.aimPoint)
        assertNull(centered.suggestedZoom)
        assertEquals(CompositionChoice.LEFT_THIRD, plan(28f).choice)
        assertEquals(CompositionChoice.RIGHT_THIRD, plan(-28f).choice)
        assertEquals(CompositionChoice.LEFT_THIRD, plan(0f, CompositionPreset.RULE_OF_THIRDS).choice)
    }

    private val lens = Lens(0.521, 0.391, .5, .5)
    private val pose = Pose(1.0, .0, .0, .0)
    private val source = Observation(0L, pose, lens, null)
    private val geometry = FrameGeometry(Extent(480, 640), Crop(0, 0, 480, 640), 0)
    private val face = FaceBox(.47, .13, .57, .23)
    private val frame = SceneFrame(1L, 0L, geometry, source, face, null, faces = listOf(face))
    private val pixels = SubjectPixels(480, 640, IntArray(480 * 640) { 0x888888 })

    // Measured 3:4 portrait with less space at the feet than above the head.
    private fun locked(input: SceneFrame = frame): RememberedComposition {
        val box = FaceBox(.349, .085, .654, .971)
        val subject = SelectedSubject.fromBox("人物", true, box, Uv(.52, .18))
        val plan = Recommendation.offline(Uv.CENTER, "保持当前构图", subject, CompositionChoice.KEEP)
        val outline = SubjectOutline.instantBox(source, subject, pixels)
        return (RememberedComposition.recommended(input, plan, outline) as PlanResult.Accepted).value
    }

    @Test fun anIntentionalTiltIsNotDriftUntilThePhoneLeavesTheRequestedRange() {
        fun tilt(deg: Double): Pose {
            val half = Math.toRadians(90.0 + deg) / 2
            return Pose(kotlin.math.cos(half), kotlin.math.sin(half), 0.0, 0.0)
        }
        val start = source.copy(pose = tilt(0.0))
        val input = SceneFrame(1L, 0L, geometry, start, null, null, pixels)
        for (cy in listOf(.34, .66)) {
            val box = FaceBox(.35, cy - .14, .65, cy + .14)
            val subject = SelectedSubject.fromBox("灯架", false, box, Uv(.5, cy))
            val plan = Recommendation.offline(Uv(.5, cy), "主体居中", subject, CompositionChoice.CENTER)
            val outline = SubjectOutline.instantBox(start, subject, pixels)
            val lock = (RememberedComposition.recommended(input, plan, outline) as PlanResult.Accepted).value
            val aim = lock.targetFor(start.pose, lens, null).pose
            val angle = aim.elevationDeg()
            assertTrue(kotlin.math.abs(angle) > 12.0)
            assertFalse("stationary phone", lock.isViewpointDrifted(start.pose, lens))
            assertFalse("tilting toward target", lock.isViewpointDrifted(tilt(angle / 2), lens))
            assertFalse(lock.isViewpointDrifted(aim, lens))
            assertTrue("wrong direction", lock.isViewpointDrifted(tilt(-angle), lens))
            assertTrue("overshot target", lock.isViewpointDrifted(tilt(2 * angle), lens))
            assertTrue("start is still unaligned", start.pose.degreesTo(aim) > 12.0)
        }
    }

    @Test fun presetSwitchRetainsTheTwoLockedPoseAnchors() {
        val pair = listOf(TrackedFace(7, face), TrackedFace(8, FaceBox(.36, .15, .45, .24)))
        val group = locked(frame.copy(faces = pair.map { it.box }, trackedFaces = pair))
        val preset = PresetSelection(CompositionPreset.SYMMETRY)
        val switched = group.withPreset(preset, pose, lens, null)
        assertEquals(setOf(7, 8), switched.groupFaceIds)
        assertEquals(PoseSilhouette.COUPLE_GROUP, switched.poseSilhouette)
        assertEquals(PoseSilhouette.CENTER_PORTRAIT, locked().withPreset(preset, pose, lens, null).poseSilhouette)
    }

    @Test fun onlySmallMotionOfTheIdentifiedPersonCanSettle() {
        val lock = locked(frame.copy(trackedFaces = listOf(TrackedFace(7, face))))
        val center = lock.desiredSubjectCenter!!
        fun angle(subject: RememberedComposition, movement: Double, displacement: Double): Double {
            val shift = TrackedShift(movement, .0, lens, 1L, true, 1.0, true, Uv(center.x + displacement, center.y))
            return pose.degreesTo(subject.targetFor(pose, lens, shift).pose)
        }
        assertTrue(angle(lock, .034, .034) < 2)
        assertTrue(angle(lock, .080, .080) > 2)
        assertTrue("camera movement is not subject drift", angle(lock, .0, .034) > 2)
        assertTrue("anonymous face", angle(locked(), .034, .034) > 2)
        val pair = listOf(TrackedFace(7, face), TrackedFace(8, FaceBox(.36, .15, .45, .24)))
        assertTrue("group", angle(locked(frame.copy(faces = pair.map { it.box }, trackedFaces = pair)), .034, .034) > 2)
    }

    @Test fun aSmallAllowanceCannotCrossTheRequiredHeadOrFootMargin() {
        val box = FaceBox(.35, .10, .65, .90)
        val required = FaceBox(.35, .01, .65, .97)
        val size = Uv(.30, .80)
        val down = portraitKeepAim(Uv.CENTER, Uv(.10, .10), size, box, required)
        val up = portraitKeepAim(Uv.CENTER, Uv(-.10, -.10), size, box, required)
        assertEquals(.525, down.x, 1e-6)
        assertEquals(.51, down.y, 1e-6)
        assertEquals(.475, up.x, 1e-6)
        assertEquals(.50, up.y, 1e-6)
        val tiny = portraitKeepAim(Uv.CENTER, Uv(.04, .0), Uv(.08, .16), box, box)
        assertEquals(.508, tiny.x, 1e-6)
    }

    @Test fun slightScaleChangesDoNotMoveAStationaryPortraitOutOfAlignment() {
        val lock = locked()
        assertEquals(CompositionChoice.KEEP, lock.choice)
        val guide = PoseGuidance(lock.observation)
        val center = lock.desiredSubjectCenter!!
        for (i in 0..14) {
            val now = i * 50_000_000L
            val scale = listOf(1.0, .999, .993, 1.001)[i % 4]
            val shift = TrackedShift(.0, .0, lens, now, true, scale, true, center)
            val target = lock.targetFor(pose, lens, shift)
            assertEquals("scale $scale", 0.0, pose.degreesTo(target.pose), .15)
            val result = guide.update(pose, lens, now, target)
            assertEquals(i >= 12, result.ready)
        }
        val moved = TrackedShift(.08, .0, lens, 800_000_000L, true, .999, true, Uv(center.x + .08, center.y))
        assertFalse(guide.update(pose, lens, moved.timeNs, lock.targetFor(pose, lens, moved)).ready)
    }

    @Test fun largerPortraitsKeepBothEdgesInsideWhileSmallerOnesKeepTheAim() {
        val body = FaceBox(.27, .05, .61, .92)
        val center = Uv(.44, .485)
        val required = listOf(FaceBox(.04, .03, .8, .78))
        val smaller = keptCenter(body, center, .32, .86, required)
        assertEquals(center, smaller)
        val larger = keptCenter(body, center, .34 * 1.2, .87 * 1.05, required)
        assertEquals(.04, larger.x - .40 * 1.2, 1e-6)
        assertTrue(larger.x + .36 * 1.2 < 1)
        assertTrue(larger.y - .455 * 1.05 >= 0)
        assertTrue(larger.y + .435 * 1.05 <= 1)
    }

    @Test fun aTightEdgeOnOneAxisDoesNotMoveTheOther() {
        val horizontal = FaceBox(.02, .20, .42, .60)
        val center = Uv(.22, .40)
        for (size in listOf(.399, .40, .401, .42, .70, 1.0)) {
            val result = keptCenter(horizontal, center, size, .40)
            assertEquals(center.y, result.y, 1e-6)
            assertTrue(result.x >= size / 2 && result.x <= 1 - size / 2)
            assertTrue(result.x - center.x <= maxOf(0.0, (size - .40) / 2) + 1e-6)
        }
    }
}
