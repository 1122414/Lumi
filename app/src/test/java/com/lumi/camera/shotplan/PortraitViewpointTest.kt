package com.lumi.camera.shotplan

import com.lumi.camera.guidance.Lens
import com.lumi.camera.guidance.Observation
import com.lumi.camera.guidance.Pose
import com.lumi.camera.guidance.RotationProjection
import com.lumi.camera.guidance.Uv
import com.lumi.camera.vision.CaptureAxes
import com.lumi.camera.vision.FaceBox
import kotlin.math.cos
import kotlin.math.sin
import org.junit.Assert.*
import org.junit.Test

class PortraitViewpointTest {
    private fun camera(pitch: Double = 0.0, focal: Double = 1.0): Observation {
        val half = Math.toRadians(90.0 + pitch) / 2
        return Observation(100, Pose(cos(half),sin(half),0.0,0.0), Lens(focal,focal,.5,.5), null)
    }
    private fun face(x: Double, eye: Double) = FaceBox(x-.05,eye-.084,x+.05,eye+.116)

    @Test fun tiltingTheLensDoesNotChangeEyeLevelOrRecommendTheOppositePhysicalMove() {
        for (elevation in listOf(-14.0, 0.0, 14.0)) {
            val source = camera(elevation)
            for (tilt in listOf(-12.0, 0.0, 12.0)) {
                val current = camera(elevation + tilt)
                val eye = RotationProjection(source, current).project(Uv.CENTER)!!
                val expected = when {
                    elevation < 0 -> PortraitViewpoint.LOWER_EYES
                    elevation > 0 -> PortraitViewpoint.RAISE_EYES
                    else -> null
                }
                assertEquals(expected, PortraitViewpoint.recommend(current, CaptureAxes(), ShotScale.CLOSEUP,
                    listOf(face(eye.x, eye.y))))
            }
        }
    }

    @Test fun photoAxesAndFocalLengthMatterAndChestHeightIsValidForHalfLength() {
        val face = face(.5,.27)
        for (turn in 0..3) {
            val axes = CaptureAxes(turn)
            val current = camera().let { it.copy(pose = it.pose.forDisplay(-turn)) }
            val faces = listOf(axes.inverse.box(face))
            assertEquals(PortraitViewpoint.RAISE_EYES,
                PortraitViewpoint.recommend(current, axes, ShotScale.CLOSEUP, faces))
            assertNull(PortraitViewpoint.recommend(current, axes, ShotScale.HALF_BODY, faces))
            assertNull(PortraitViewpoint.recommend(current.copy(lens = Lens(2.0,2.0,.5,.5)), axes, ShotScale.CLOSEUP, faces))
            assertNull(PortraitViewpoint.recommend(current.copy(lens = current.lens.copy(front = true)), axes, ShotScale.CLOSEUP, faces))
        }
    }

    @Test fun fullLengthRequiresAWholeLiveBodyAndDoesNotRevertToEyeHeight() {
        val body = FaceBox(.32,.07,.68,.93)
        fun advice(pitch: Double, rect: FaceBox?) = PortraitViewpoint.recommend(camera(pitch), CaptureAxes(),
            ShotScale.FULL_BODY, listOf(face(.5,.18)), rect)
        assertEquals(PortraitViewpoint.LOWER_WAIST, advice(-15.0, body))
        assertEquals(PortraitViewpoint.RAISE_WAIST, advice(15.0, body))
        assertNull(advice(0.0, body))
        assertNull(advice(15.0, body.copy(bottom = .995)))
        assertNull(advice(15.0, null))
    }

    @Test fun wideAngleEdgeAndGroupHeightRequireEvidenceFromTheWholeGroup() {
        fun group(focal: Double, vararg members: FaceBox) = PortraitViewpoint.recommend(
            camera(focal = focal), CaptureAxes(), ShotScale.GROUP, members.toList())
        val left = face(.09,.48)
        val right = face(.74,.54)
        assertEquals(PortraitViewpoint.GROUP_EDGE, group(.60, left, right))
        assertNull(group(1.1, left, right))
        assertNull(group(.60, left))
        assertNull(group(1.0, face(.25,.25), right))
        assertEquals(PortraitViewpoint.GROUP_LOW, group(1.0, face(.25,.25), face(.75,.24)))
        assertEquals(PortraitViewpoint.GROUP_HIGH, group(1.0, face(.25,.75), face(.75,.74)))
    }
}
