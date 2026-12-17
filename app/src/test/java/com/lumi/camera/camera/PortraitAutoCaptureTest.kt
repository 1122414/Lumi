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

    @Test fun anAutomaticObjectShotRejectsOnlyUniformRgbIncludingBlackAndWhite() {
        for (color in listOf(0, 0x797979, 0xFFFFFF, 0x002244)) {
            assertFalse(hasRgbVariation(13, 19) { y, row ->
                row.fill(color or (y shl 24)) // Alpha cannot rescue a flat JPEG.
            })
        }
        // Even a single level of blue in the last corner matters, despite unchanged luma.
        assertTrue(hasRgbVariation(13, 19) { y, row ->
            row.fill(0x101010)
            if (y == 18) row[row.lastIndex] = 0x101011
        })
    }

    @Test fun objectCheckComparesRowsAndStopsReadingWhenDetailIsFound() {
        var reads = 0
        assertTrue(hasRgbVariation(12, 30) { y, row ->
            reads++
            row.fill(if (y == 0) 0x121212 else 0x141414)
        })
        assertEquals(2, reads)
    }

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

    @Test fun anObjectCannotBecomeAPlainWallButCanMoveOrLoseContrast() {
        val item = PortraitReference.sample(body, scene, 0)!!
        assertFalse(item.keepsObjectDetail { 108 })
        assertFalse(item.keepsObjectDetail { if (it.x < .4) 108 else 112 })
        assertTrue(item.keepsObjectDetail { if (it.y < .4) 108 else 112 })
        assertTrue(item.keepsObjectDetail { if (it.x < .4) 40 else 85 })
        val dim = SubjectPixels(100, 100, IntArray(10_000) { (if (it % 100 < 40) 14 else 21) shl 16 })
        assertTrue(PortraitReference.sample(body, dim, 0)!!.keepsObjectDetail { 18 })
    }

    @Test fun rotatedObjectChecksCompareTheSamePartOfThePhoto() {
        for (turn in 0..3) {
            val item = PortraitReference.sample(body, scene, turn)!!
            assertTrue(item.keepsObjectDetail {
                val y = when (turn) { 1 -> it.x; 2 -> 1 - it.y; 3 -> 1 - it.x; else -> it.y }
                if (y < .4) 110 else 113
            })
            assertFalse(item.keepsObjectDetail { 110 })
        }
    }

    @Test fun aGroupCannotLoseItsLayoutWhileKeepingTheSameLumaHistogram() {
        val motion = PortraitStillness()
        motion.observe(0, body)
        motion.observe(steadyNs, body)
        val pair = SubjectPixels(100, 100, IntArray(10_000) {
            (if (it % 100 < 40) 94 else 126) shl 16
        })
        val group = motion.reference(steadyNs, pair, 0, group = true)!!
        val single = motion.reference(steadyNs, pair, 0)!!
        // All changes are below the per-pixel tolerance, even after the pan.
        val changed: (Uv) -> Int = { if (it.y < .5) 94 else 126 }
        assertTrue(single.matches(changed))
        assertFalse(group.matches(changed))
        assertFalse(group.matches { if (it.x < .4) 126 else 94 })
        assertTrue(group.matches { if (it.x < .4) 110 else 134 })
        assertTrue(group.matches { if (it.x < .46) 94 else 126 })
        assertTrue("same layout, lower contrast", group.matches { if (it.x < .4) 106 else 114 })
        assertTrue("strong local contrast with movement", group.matches {
            110 + (if (it.x < .4) -8 else 8) + (if (it.y < .5) -24 else 24)
        })
    }

    @Test fun weakGroupTextureKeepsTheExistingContrastAndPresenceChecks() {
        val dim = SubjectPixels(100, 100, IntArray(10_000) {
            (if (it % 100 < 40) 29 else 35) shl 16
        })
        val group = PortraitReference.sample(body, dim, 0, group = true)!!
        assertTrue(group.matches { if (it.y < .5) 31 else 36 })
        assertFalse(group.matches { 32 })
        assertFalse(group.matches { if (it.y < .5) 190 else 210 })
    }

    @Test fun groupLayoutUsesTheUprightCaptureCoordinates() {
        val reference = PortraitReference.sample(body, scene, 1, group = true)!!
        assertTrue(reference.matches { p -> (scene.at(1 - p.y, p.x)!! ushr 16) + 10 })
        assertFalse(reference.matches { p -> if (p.y < .6) 45 else 80 })
    }

    @Test fun losingPortraitContrastCannotBeExplainedAwayAsExposure() {
        // Only a quarter of the grid changes enough to trip the old per-point test.
        val dancer = SubjectPixels(100, 100, IntArray(10_000) {
            val y = it / 100
            (if (y < 36) 24 else if (y < 60) 83 else 143) shl 16
        })
        val reference = PortraitReference.sample(body, dancer, 0)!!
        assertFalse("plain background", reference.matches { 123 })
        assertFalse("almost flat, with an outlier", reference.matches {
            when {
                it.x < .31 && it.y < .25 -> 210
                it.x < .4 -> 120
                else -> 126
            }
        })
        assertTrue("small exposure change", reference.matches { (dancer.at(it.x, it.y)!! ushr 16) + 20 })
    }

    @Test fun aDimSubjectCanKeepItsOriginalLowContrast() {
        val dim = SubjectPixels(100, 100, IntArray(10_000) {
            (if (it / 100 < 50) 18 else 24) shl 16
        })
        val reference = PortraitReference.sample(body, dim, 0)!!
        assertTrue(reference.matches { (dim.at(it.x, it.y)!! ushr 16) + 9 })
        assertFalse(reference.matches { 22 })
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
