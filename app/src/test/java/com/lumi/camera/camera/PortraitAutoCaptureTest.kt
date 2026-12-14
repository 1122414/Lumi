package com.lumi.camera.camera

import com.lumi.camera.guidance.RotationGuidance
import com.lumi.camera.guidance.Uv
import com.lumi.camera.vision.FaceBox
import com.lumi.camera.vision.SubjectPixels
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PortraitAutoCaptureTest {
    private val body = FaceBox(.25, .14, .55, .86)
    private val steadyNs = 180_000_000L
    private val scene = SubjectPixels(100, 100, IntArray(10_000) {
        val x = it % 100
        val y = it / 100
        val value = if (x !in 25..54 || y !in 14..85) 195 else if (y < 40) 40 else 85
        value shl 16
    })

    @Test fun waitingForPermissionCannotMakeOneFrameStableOrPreserveAnExpiredLock() {
        val motion = PortraitStillness()
        motion.observe(0, body)
        assertFalse(motion.ready(steadyNs))
        motion.observe(steadyNs - 1, body)
        assertFalse(motion.ready(steadyNs))
        motion.observe(steadyNs, body)
        assertTrue(motion.ready(steadyNs))
        assertNull(motion.reference(steadyNs, null, 0))
        assertNull(motion.reference(steadyNs + RotationGuidance.FRESH_NS + 1, scene, 0))
        motion.observe(steadyNs + RotationGuidance.FRESH_NS + 1, body)
        assertFalse(motion.ready(steadyNs + RotationGuidance.FRESH_NS + 1))
    }

    @Test fun repeatedOrLateDetectionsNeitherCountAsNewEvidenceNorRestartStillness() {
        val motion = PortraitStillness()
        motion.observe(0, body)
        motion.observe(100_000_000L, body)
        repeat(6) { motion.observe(100_000_000L, body) }
        assertFalse(motion.ready(200_000_000L))
        motion.observe(200_000_000L, body)
        assertTrue(motion.ready(220_000_000L))
        motion.observe(120_000_000L, body.copy(left = .44))
        assertTrue(motion.ready(220_000_000L))
        motion.observe(240_000_000L, null)
        motion.observe(200_000_000L, body)
        motion.observe(400_000_000L, body)
        assertFalse(motion.ready(400_000_000L))
    }

    @Test fun driftingTowardEitherEdgeOrChangingScaleRequiresSettlingAgain() {
        for (moved in listOf(body.copy(left = .31, right = .61), body.copy(left = .19, right = .49),
            body.copy(top = .08, bottom = .8), body.copy(top = .2, bottom = .92),
            body.copy(left = .32, right = .48))) {
            val motion = PortraitStillness()
            motion.observe(0, body)
            motion.observe(steadyNs, body.copy(left = .26, right = .56))
            assertTrue(motion.ready(steadyNs))
            motion.observe(steadyNs + 1, moved)
            assertFalse(motion.ready(steadyNs + 1))
            motion.observe(2 * steadyNs + 1, moved)
            assertTrue(motion.ready(2 * steadyNs + 1))
            motion.observe(2 * steadyNs + 2, null)
            assertFalse(motion.ready(2 * steadyNs + 2))
        }
    }

    @Test fun movementAccumulatesAcrossSmallStepsAndLostEvidenceCannotBeReused() {
        val motion = PortraitStillness()
        for (i in 0..4) {
            motion.observe(i * 50_000_000L, body.copy(left = body.left + .02 * i, right = body.right + .02 * i))
        }
        assertFalse(motion.ready(200_000_000L))
        motion.observe(210_000_000L, null)
        motion.observe(400_000_000L, body)
        assertNull(motion.reference(400_000_000L, scene, 0))
    }

    @Test fun leavingDuringExposureCannotBeHiddenByALargeUnchangedBackground() {
        val reference = PortraitReference.sample(body, scene, 0)!!
        assertFalse(reference.matches { 195 })
        assertFalse(reference.matches { if (it.x < .40) 195 else 85 })
        assertTrue(reference.matches { (scene.at(it.x, it.y)!! ushr 16) + 22 })
        assertTrue(reference.matches { if (it.x < .32) 195 else scene.at(it.x, it.y)!! ushr 16 })
    }

    @Test fun rotatedPortraitIsComparedInCaptureCoordinates() {
        for (turn in 0..3) {
            val reference = PortraitReference.sample(body, scene, turn)!!
            assertTrue(reference.matches { p ->
                val origin = when (turn) {
                    1 -> Uv(1 - p.y, p.x)
                    2 -> Uv(1 - p.x, 1 - p.y)
                    3 -> Uv(p.y, 1 - p.x)
                    else -> p
                }
                scene.at(origin.x, origin.y)!! ushr 16
            })
        }
        assertNull(PortraitReference.sample(FaceBox(-1.0, .1, .2, .9), scene, 0))
    }

    @Test fun frontCameraAndRotatedExifMapToEncodedPixelsExactlyOnce() {
        val point = Uv(.125, .25)
        val expected = listOf(point, point, Uv(.875,.25), Uv(.875,.75), Uv(.125,.75),
            Uv(.25,.125), Uv(.25,.875), Uv(.75,.875), Uv(.75,.125))
        expected.forEachIndexed { code, p -> assertEquals(p, point.encodedPoint(code)) }
    }
}
