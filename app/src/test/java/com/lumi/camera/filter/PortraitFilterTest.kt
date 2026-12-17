package com.lumi.camera.filter

import com.lumi.camera.camera.LiveTelemetry
import org.junit.Assert.*
import org.junit.Test

class PortraitFilterTest {
    private fun resolve(scene: LiveTelemetry, suggestion: AiFilterSuggestion? = null) =
        FilterAdjuster.resolve(FilterSelectionMode.AI_SMART, FilterPreset.ORIGINAL, 0.72f, true, suggestion, scene)

    @Test fun sameLuxSeparatesPortraitsFromNightAndOvercastScenery() {
        for ((lux, scenic) in listOf(20f to FilterPreset.NIGHT_MOOD, 1000f to FilterPreset.MIST)) {
            val scene = LiveTelemetry(ambientLux = lux, meanLuma = 120)
            assertEquals(scenic, resolve(scene).resolvedPreset)
            val portrait = scene.copy(hasPerson = true, subjectVsBgDiff = 0)
            for (suggestion in listOf(null, AiFilterSuggestion(scenic, FilterDelta(temperature = -0.15f)))) {
                val state = resolve(portrait, suggestion)
                assertEquals(FilterPreset.SOFT_PORTRAIT, state.resolvedPreset)
                assertTrue(state.resolvedGrade.temperature >= 0f)
                assertTrue(state.resolvedGrade.saturation >= -0.05f)
                assertEquals(0.72f, state.resolvedGrade.intensity, 0f)
            }
        }
    }

    @Test fun autoPortraitLimitsColdLutAndSplitToneWhileManualFilmRetainsBoth() {
        val scene = LiveTelemetry(ambientLux = 40f, hasPerson = true)
        val classic = FilterPreset.CLASSIC_FILM
        val automatic = resolve(scene, AiFilterSuggestion(classic)).resolvedGrade
        val manual = FilterAdjuster.resolve(FilterSelectionMode.MANUAL, classic, 0.72f, true, null, scene).resolvedGrade
        assertEquals(classic.baseGrade.shadowTint, manual.shadowTint)
        assertEquals(RgbTint(), automatic.shadowTint)
        assertTrue(automatic.lutStrength < manual.lutStrength)
        for (preset in listOf(FilterPreset.CLASSIC_FILM, FilterPreset.NIGHT_MOOD, FilterPreset.COOL_FILM)) {
            val state = FilterAdjuster.resolve(FilterSelectionMode.MANUAL, preset, 0.72f, true, null, scene)
            assertEquals(preset, state.resolvedPreset)
            assertEquals(0.72f, state.resolvedGrade.intensity, 0f)
            assertEquals(preset.baseGrade.temperature, state.resolvedGrade.temperature, 0f)
        }
    }

    @Test fun switchingPresetClearsAdviceAndRejectsLateMismatchedDeltas() {
        val controller = FilterSessionController(initialMode = FilterSelectionMode.AI_SMART, initialIntensity = 0.72f) {}
        val scene = LiveTelemetry(ambientLux = 20f, hasPerson = true)
        val stale = AiFilterSuggestion(FilterPreset.NIGHT_MOOD, FilterDelta(temperature = -0.16f, shadows = 0.27f))
        controller.applyAiSuggestion(stale, scene, null)
        val requestedAt = controller.adviceRequest(scene)
        controller.selectPreset(FilterPreset.CLASSIC_FILM, scene, null)
        assertTrue(controller.adviceRequest(scene) != requestedAt)
        assertNull(controller.aiSuggestion)
        val base = controller.activeGrade
        controller.applyAiSuggestion(stale.copy(preset = FilterPreset.CLASSIC_FILM), scene, null, requestedAt)
        controller.applyAiSuggestion(stale, scene, null)
        assertEquals(base, controller.activeGrade)
        assertNull(controller.state.aiSuggestion)
        controller.applyAiSuggestion(stale.copy(preset = FilterPreset.CLASSIC_FILM), scene, null)
        assertEquals(base.shadows + 0.15f, controller.activeGrade.shadows, 0.001f)
        assertEquals(0.72f, controller.activeGrade.intensity, 0f)
        controller.setIntensity(0.03f, scene, null)
        controller.selectPreset(FilterPreset.COOL_FILM, scene, null)
        assertEquals(0.03f, controller.activeGrade.intensity, 0f)
    }

    @Test fun changingLightSubjectOrInvalidatingSceneDropsAdvice() {
        val controller = FilterSessionController(initialMode = FilterSelectionMode.AI_SMART) {}
        val dim = LiveTelemetry(ambientLux = 20f, hasPerson = true)
        val suggestion = AiFilterSuggestion(FilterPreset.CLASSIC_FILM)
        for (changed in listOf(dim.copy(ambientLux = 1200f), dim.copy(hasPerson = false))) {
            controller.applyAiSuggestion(suggestion, dim, null)
            controller.refresh(changed, null)
            assertNull(controller.aiSuggestion)
            assertNull(controller.state.aiSuggestion)
        }
        controller.applyAiSuggestion(suggestion, dim, null)
        val oldRequest = controller.adviceRequest(dim)
        controller.invalidateScene(dim, null)
        controller.applyAiSuggestion(suggestion, dim, null, oldRequest)
        assertNull(controller.state.aiSuggestion)
        controller.applyAiSuggestion(suggestion, dim.copy(ambientLux = 1200f), null, controller.adviceRequest(dim))
        assertNull(controller.state.aiSuggestion)
    }

    @Test fun coolSkinKeepsChromaticProtectionAndNeutralSandAndSkyStayOutsideMask() {
        for ((r, g, b) in listOf(Triple(0.52f, 0.50f, 0.52f), Triple(0.44f, 0.42f, 0.46f))) {
            assertTrue(ColorLut3D.skinWeightYCbCr(r, g, b) > 0.04f)
        }
        for (gray in listOf(0.25f, 0.5f, 0.75f)) assertEquals(0f, ColorLut3D.skinWeightYCbCr(gray, gray, gray), 0f)
        assertEquals(0f, ColorLut3D.skinWeightYCbCr(0.32f, 0.60f, 0.92f), 0f)
        assertEquals(0f, ColorLut3D.skinWeightYCbCr(0.66f, 0.73f, 0.79f), 0f)
    }
}
