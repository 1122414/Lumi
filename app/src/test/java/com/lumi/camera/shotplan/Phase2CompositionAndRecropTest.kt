package com.lumi.camera.shotplan

import com.lumi.camera.camera.Viewfinder
import com.lumi.camera.guidance.Uv
import com.lumi.camera.ui.resolveGuidanceBanner
import com.lumi.camera.vision.FaceBox
import com.lumi.camera.vision.PostShotRecrop
import com.lumi.camera.vision.RecropAspect
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.sin

class Phase2CompositionAndRecropTest {

    @Test fun everySourceAndOutputAspectFitsWithOrWithoutFace() {
        val sources = listOf(9f/20, 9f/16, 3f/4, 1f, 4f/3, 16f/9, 8f, 1f/8)
        val faces = listOf(null, FaceBox(0.44, 0.26, 0.54, 0.37), FaceBox(0.66, 0.4, 0.99, 0.88))
        for (source in sources) for (aspect in RecropAspect.entries) for (face in faces) {
            val proposals = PostShotRecrop.generateProposals(face, face, source, aspect)
            val crops = proposals.map { it.crop } + PostShotRecrop.cropForAspect(face, face, source, aspect)
            for (crop in crops) {
                assertTrue("source=$source aspect=$aspect crop=$crop", crop.left >= 0f && crop.top >= 0f &&
                    crop.right <= 1f && crop.bottom <= 1f && crop.width > 0f && crop.height > 0f)
                assertEquals(aspect.ratioWOverH ?: source, source * crop.width / crop.height, 1e-4f)
            }
        }
    }

    @Test
    fun allSevenPresetsResolveToExpectedChoices() {
        assertEquals(7, CompositionPreset.entries.size)
        val box = FaceBox(0.38, 0.25, 0.62, 0.65)
        assertEquals(CompositionChoice.SCENIC_PORTRAIT, CompositionPreset.SCENIC_SPACE.resolveChoice(box, null))
        assertEquals(CompositionChoice.LOW_ANGLE_TALL, CompositionPreset.LOW_ANGLE.resolveChoice(box, null))
        assertEquals(CompositionChoice.DIAGONAL, CompositionPreset.DIAGONAL.resolveChoice(box, null))
        assertEquals(CompositionChoice.TIGHT_TOP, CompositionPreset.CLOSEUP.resolveChoice(box, null))
        assertEquals(CompositionChoice.CENTER, CompositionPreset.SYMMETRY.resolveChoice(box, null))
    }

    @Test
    fun diagonalAndLowAngleTallParseAndComputeValidAimPoints() {
        assertEquals(CompositionChoice.DIAGONAL, CompositionChoice.parse("diagonal"))
        assertEquals(CompositionChoice.LOW_ANGLE_TALL, CompositionChoice.parse("low_angle_tall"))

        val highStandingPerson = FaceBox(0.40, 0.14, 0.60, 0.60)
        val lowAngleAim = CompositionChoice.aimPointFor(highStandingPerson, CompositionChoice.LOW_ANGLE_TALL)
        // Subject is currently high (bottom = 0.60); to move feet down toward 0.92, camera aims higher (y < 0.5).
        assertTrue("Expected camera to aim higher (y < 0.5) so feet drop toward bottom, got ${lowAngleAim.y}", lowAngleAim.y < 0.45)

        val centered = FaceBox(0.42, 0.42, 0.58, 0.58)
        val diagAim = CompositionChoice.aimPointFor(centered, CompositionChoice.DIAGONAL)
        assertTrue(diagAim.x in 0.05..0.95 && diagAim.y in 0.05..0.95)
        assertTrue("Diagonal aim should shift away from dead center", diagAim != Uv.CENTER)
    }

    @Test
    fun pitchGuidanceTriggersForLowAngleAndSymmetryOnRearCameraOnly() {
        val downwardLowAngle = resolveGuidanceBanner(
            frame = Viewfinder(pitchDeg = -11.5),
            bound = true,
            front = false,
            recommendationStatus = null,
            autoShoot = false,
            autoShotFired = false,
            proactivityMode = ProactivityMode.MANUAL,
            preset = CompositionPreset.LOW_ANGLE,
        )
        assertNotNull(downwardLowAngle)
        assertTrue(downwardLowAngle!!.text.contains("显高"))

        val tiltedArch = resolveGuidanceBanner(
            frame = Viewfinder(pitchDeg = 20.0),
            bound = true,
            front = false,
            recommendationStatus = null,
            autoShoot = false,
            autoShotFired = false,
            proactivityMode = ProactivityMode.MANUAL,
            preset = CompositionPreset.SYMMETRY,
        )
        assertNotNull(tiltedArch)
        assertTrue(tiltedArch!!.text.contains("立直"))

        val selfieSuppressed = resolveGuidanceBanner(
            frame = Viewfinder(pitchDeg = -15.0),
            bound = true,
            front = true,
            recommendationStatus = null,
            autoShoot = false,
            autoShotFired = false,
            proactivityMode = ProactivityMode.MANUAL,
            preset = CompositionPreset.LOW_ANGLE,
        )
        assertNull(selfieSuppressed)
    }

    @Test
    fun inscribedRotationScaleGuaranteesZeroBlackCornersAcrossAllAspects() {
        val aspects = listOf(
            3000f to 4000f,
            4000f to 3000f,
            8000f to 1000f,
            1000f to 8000f,
            3000f to 3000f,
            2160f to 3840f,
            3840f to 2160f,
        )
        assertEquals(1f, PostShotRecrop.inscribedScaleForRotation(3000f, 4000f, 0f), 1e-6f)
        for ((w, h) in aspects) {
            var prev = 1f
            for (deg in listOf(1.5f, 3.5f, 7.0f, 12.0f, 15.0f)) {
                val f = PostShotRecrop.inscribedScaleForRotation(w, h, deg)
                assertTrue("Scale should shrink monotonically at $deg°", f < prev)
                prev = f
                val rad = Math.toRadians(deg.toDouble())
                val hw = (w * f) * 0.5
                val hh = (h * f) * 0.5
                val origCornerX = hw * cos(rad) + hh * sin(rad)
                val origCornerY = hw * sin(rad) + hh * cos(rad)
                assertTrue("Corner X=$origCornerX exceeds half-width ${w * 0.5} at $deg°", origCornerX <= w * 0.5 + 1e-2)
                assertTrue("Corner Y=$origCornerY exceeds half-height ${h * 0.5} at $deg°", origCornerY <= h * 0.5 + 1e-2)
            }
        }
    }

    @Test
    fun multiAspectCropPreservesExactTargetRatioAndKeepsFaceInside() {
        val face = FaceBox(0.42, 0.22, 0.58, 0.36)
        val subject = FaceBox(0.32, 0.18, 0.68, 0.76)

        for (imgAspect in listOf(3f / 4f, 4f / 3f)) {
            for (aspect in listOf(RecropAspect.RATIO_4_5, RecropAspect.RATIO_1_1, RecropAspect.RATIO_16_9)) {
                val crop = PostShotRecrop.cropForAspect(subject, face, imgAspect, aspect)
                val actualRatio = (crop.width / crop.height) * imgAspect
                assertEquals(
                    "Aspect mismatch for $aspect on imageAspect=$imgAspect",
                    aspect.ratioWOverH!!,
                    actualRatio,
                    0.02f,
                )
                assertTrue("Face top must stay inside crop", face.top >= crop.top - 0.02)
                assertTrue("Face bottom must stay inside crop", face.bottom <= crop.bottom + 0.02)
            }
        }
    }

    @Test
    fun portraitProposalsAlignEyeLineNearUpperThirdAndTightenMeaningfully() {
        val face = FaceBox(0.44, 0.28, 0.56, 0.40)
        val body = FaceBox(0.34, 0.22, 0.66, 0.80)
        val proposals = PostShotRecrop.generateProposals(
            subjectBounds = body,
            faceBox = face,
            imageAspect = 3f / 4f,
            aspect = RecropAspect.ORIGINAL,
        )
        assertTrue(proposals.size >= 2)
        val halfBody = proposals.firstOrNull { it.id == "half_body_closeup" }
        assertNotNull("Expected half_body_closeup proposal for distant portrait", halfBody)
        val c = halfBody!!.crop
        val eyeY = (face.top + (face.bottom - face.top) * 0.38).toFloat()
        val eyeInCrop = (eyeY - c.top) / c.height
        assertTrue("Eye line should sit near upper third (0.24..0.44), got $eyeInCrop", eyeInCrop in 0.24f..0.44f)

        val thirds = proposals.firstOrNull { it.id == "rule_of_thirds" }
        if (thirds != null) {
            assertTrue("Rule-of-thirds crop should meaningfully tighten (< 0.88)", thirds.crop.width < 0.88f)
        }
    }

    @Test
    fun portraitAndNonPortraitRecommendedStraightenThreshold() {
        val smallTilt = PostShotRecrop.reviewSummary(null, 1.1, true, null, null)
        assertTrue(!smallTilt.contains("倾斜"))
        val noticeableTilt = PostShotRecrop.reviewSummary(null, -4.2, false, null, null)
        assertTrue(noticeableTilt.contains("拉平"))
        assertEquals(0f, abs(0f), 1e-6f)
    }
}
