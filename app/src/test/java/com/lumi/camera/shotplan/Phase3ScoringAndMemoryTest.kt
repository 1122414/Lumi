package com.lumi.camera.shotplan

import com.lumi.camera.filter.FilterPreset
import com.lumi.camera.vision.FaceBox
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class Phase3ScoringAndMemoryTest {

    @Test
    fun landscapeSceneDoesNotPenalizeNaturalTextureClutter() {
        val texturedLandscape = PhotoQualityEvaluator.evaluate(
            subjectBounds = null,
            rollDeg = 0.6,
            wasReady = true,
            meanLuma = 135,
            zoomRatio = 1.0f,
            backgroundClutter = 0.95, // e.g., waves, foliage, city skyline
            unresolvedStep = false,
            directorCue = null,
            hasFace = false,
        )
        assertEquals(PhotoSceneKind.LANDSCAPE, texturedLandscape.sceneKind)
        assertTrue(
            "Landscape background score (${texturedLandscape.backgroundCleanliness}) must not suffer false texture penalty",
            texturedLandscape.backgroundCleanliness >= 85,
        )
        assertTrue("Well-levelled landscape should achieve A/S grade, got ${texturedLandscape.overall}", texturedLandscape.overall >= 85)
        assertTrue(texturedLandscape.deductions.isEmpty())
    }

    @Test
    fun portraitSceneExplainsBacklightAndHeadroomDeductionsWithActionableTip() {
        val backlitPortrait = PhotoQualityEvaluator.evaluate(
            subjectBounds = FaceBox(0.32, 0.03, 0.68, 0.68),
            rollDeg = 4.2,
            wasReady = false,
            meanLuma = 128,
            zoomRatio = 2.0f,
            backgroundClutter = 0.25,
            unresolvedStep = false,
            directorCue = null,
            hasFace = true,
            subjectVsBgDiff = -30,
        )
        assertEquals(PhotoSceneKind.PORTRAIT, backlitPortrait.sceneKind)
        assertTrue(backlitPortrait.deductions.isNotEmpty())
        val labels = backlitPortrait.deductions.joinToString(" ") { it.label }
        assertTrue("Expected tilt or backlight/headroom attribution, got: $labels", "偏斜" in labels || "逆光" in labels || "头顶" in labels)
        assertNotNull(backlitPortrait.nextShotTip)
        assertEquals("光影肤色", backlitPortrait.dimensionEntries.last().first)
    }

    @Test
    fun photoCritiqueProtocolParsesValidThreePartJsonAndRejectsBrokenReplies() {
        val parsed = PhotoCritiqueProtocol.parseFields(
            mapOf(
                "highlight" to "人物落左三分，侧逆光轮廓清透",
                "regret" to "地平线微倾 3 度，右下角杂物略抢镜",
                "next_shot" to "先自动拉平并切 2x 半身会更纯净",
            ),
        )
        assertNotNull(parsed)
        assertEquals("人物落左三分，侧逆光轮廓清透", parsed!!.highlight)
        assertEquals("地平线微倾 3 度，右下角杂物略抢镜", parsed.regret)
        assertEquals("先自动拉平并切 2x 半身会更纯净", parsed.nextShotPlan)

        assertNull(PhotoCritiqueProtocol.parseFields(mapOf("highlight" to "很好")))
        assertNull(
            PhotoCritiqueProtocol.parseFields(
                mapOf(
                    "highlight" to "",
                    "regret" to "无",
                    "next_shot" to "继续",
                ),
            ),
        )
    }

    @Test
    fun dualSlotPreferenceMemoryKeepsPortraitAndLandscapeIsolatedAndAppliesNegativeFeedback() {
        var profile = AestheticPreferenceProfile()
        // Portrait shots prefer 2x + thirds + creamy portrait filter
        repeat(4) {
            profile = profile.recordComposition(
                choice = CompositionChoice.LEFT_THIRD,
                zoomRatio = 2.0f,
                isPortrait = true,
                filterId = FilterPreset.SOFT_PORTRAIT.id,
            )
        }
        // Landscape shots prefer 0.6x wide + scenic space
        repeat(4) {
            profile = profile.recordComposition(
                choice = CompositionChoice.SCENIC_PORTRAIT,
                zoomRatio = 0.6f,
                isPortrait = false,
                filterId = FilterPreset.ORIGINAL.id,
            )
        }

        val portraitPrior = profile.promptPrior(isPortrait = true)
        val scenePrior = profile.promptPrior(isPortrait = false)
        assertNotNull(portraitPrior)
        assertNotNull(scenePrior)
        assertTrue("Portrait prior should mention thirds: $portraitPrior", "三分" in portraitPrior!!)
        assertTrue("Portrait prior should mention tele zoom: $portraitPrior", "中长焦" in portraitPrior)
        assertTrue("Portrait prior should mention filter: $portraitPrior", FilterPreset.SOFT_PORTRAIT.displayName in portraitPrior)
        assertFalse("Portrait prior must not leak wide-angle landscape preference", "广角" in portraitPrior)

        assertTrue("Landscape prior should mention wide zoom: $scenePrior", "广角" in scenePrior!!)
        assertTrue("Landscape prior should mention headroom/scenic: $scenePrior", "留白" in scenePrior)
        assertFalse("Landscape prior must not leak portrait tele preference", "中长焦" in scenePrior)

        val summary = profile.summaryLabel()
        assertTrue("Summary should show both scenes: $summary", "人像" in summary && "风景" in summary)

        // Negative feedback from quick deletion reduces portrait thirds/tele weight cleanly without going negative
        val beforeThirds = profile.portrait.thirdsWeight
        val beforeTele = profile.portrait.teleZoomWeight
        val afterDelete = profile.recordNegativeFeedback(
            choice = CompositionChoice.LEFT_THIRD,
            zoomRatio = 2.0f,
            isPortrait = true,
            filterId = FilterPreset.SOFT_PORTRAIT.id,
            weight = 1.0f,
        )
        assertTrue(afterDelete.portrait.thirdsWeight < beforeThirds)
        assertTrue(afterDelete.portrait.teleZoomWeight < beforeTele)
        // Landscape slot remains untouched
        assertEquals(profile.scene, afterDelete.scene)

        // Over-subtraction clamps safely at 0
        val clamped = afterDelete.recordNegativeFeedback(
            choice = CompositionChoice.LEFT_THIRD,
            zoomRatio = 2.0f,
            isPortrait = true,
            weight = 99f,
        )
        assertEquals(0f, clamped.portrait.thirdsWeight, 1e-6f)
        assertEquals(0f, clamped.portrait.teleZoomWeight, 1e-6f)
    }

    @Test
    fun sessionShotMemoryDeduplicatesPreviousTipAndPoseCue() {
        val memory = SessionShotMemory()
        memory.record(
            SessionShotRecord(
                capturedAtMs = 10_000L,
                subjectName = "女孩",
                choice = CompositionChoice.LEFT_THIRD,
                zoomRatio = 1.0f,
                wasReady = true,
                rollDeg = 0.5,
                lightTag = "LEFT_SIDE",
                tipGiven = "往右半步避开身后柱子",
                poseCue = "侧身 45°，右手轻撩发丝",
            ),
        )
        val summary = memory.promptSummary(nowMs = 25_000L)
        assertNotNull(summary)
        assertTrue("Should include previous tip: $summary", "往右半步避开身后柱子" in summary!!)
        assertTrue("Should include previous pose cue: $summary", "侧身 45°，右手轻撩发丝" in summary)
        assertTrue("Should explicitly instruct not to repeat: $summary", "请勿重复" in summary)
    }
}
