package com.lumi.camera.filter

import com.lumi.camera.camera.LiveTelemetry

/**
 * Owns live 3D LUT filter selection, intensity, AI adaptive color tweaks, and preview-effect sync.
 */
internal class FilterSessionController(
    initialMode: FilterSelectionMode = FilterSelectionMode.MANUAL,
    initialPreset: FilterPreset = FilterPreset.ORIGINAL,
    initialIntensity: Float = FilterAdjuster.DEFAULT_INTENSITY,
    initialAiAdaptive: Boolean = true,
    private val onStateChanged: (FilterUiState) -> Unit,
) {
    var mode: FilterSelectionMode = initialMode
        private set
    var preset: FilterPreset = initialPreset
        private set
    var intensity: Float = initialIntensity.coerceIn(0f, 1f)
        private set
    var aiAdaptive: Boolean = initialAiAdaptive
        private set
    var aiSuggestion: AiFilterSuggestion? = null
        private set
    data class AdviceRequest(val revision: Long, val scene: LiveTelemetry)

    private var adviceRevision = 0L
    fun adviceRequest(scene: LiveTelemetry) = AdviceRequest(adviceRevision, scene)

    private var suggestionScene: LiveTelemetry? = null
    var previewRequested: Boolean = false
        private set

    var state: FilterUiState = FilterUiState(
        mode = mode,
        selectedPreset = preset,
        intensity = intensity,
        aiAdaptiveEnabled = aiAdaptive,
    )
        private set

    val activeGrade: FilterGrade
        get() = state.resolvedGrade

    val shouldRequestAiFilterAdvice: Boolean
        get() = mode == FilterSelectionMode.AI_SMART || (preset != FilterPreset.ORIGINAL && aiAdaptive)

    val manualPresetForPrompt: FilterPreset?
        get() = if (mode == FilterSelectionMode.MANUAL) preset else null

    fun refresh(telemetry: LiveTelemetry, previewEffect: PreviewFilterEffect?): FilterUiState {
        if (suggestionScene?.let { !sameScene(it, telemetry) } == true) discardAdvice()
        val next = FilterAdjuster.resolve(
            mode = mode,
            selectedPreset = preset,
            intensity = intensity,
            aiAdaptiveEnabled = aiAdaptive,
            aiSuggestion = aiSuggestion,
            telemetry = telemetry,
        )
        state = next
        previewEffect?.updateGrade(next.resolvedGrade)
        onStateChanged(next)
        return next
    }

    fun selectAiSmart(telemetry: LiveTelemetry, previewEffect: PreviewFilterEffect?) {
        if (mode != FilterSelectionMode.AI_SMART) discardAdvice()
        mode = FilterSelectionMode.AI_SMART
        refresh(telemetry, previewEffect)
    }

    fun selectPreset(nextPreset: FilterPreset, telemetry: LiveTelemetry, previewEffect: PreviewFilterEffect?) {
        if (mode != FilterSelectionMode.MANUAL || preset != nextPreset) discardAdvice()
        mode = FilterSelectionMode.MANUAL
        preset = nextPreset
        refresh(telemetry, previewEffect)
    }

    fun setIntensity(value: Float, telemetry: LiveTelemetry, previewEffect: PreviewFilterEffect?) {
        intensity = value.coerceIn(0f, 1f)
        refresh(telemetry, previewEffect)
    }

    fun setAiAdaptive(enabled: Boolean, telemetry: LiveTelemetry, previewEffect: PreviewFilterEffect?) {
        if (aiAdaptive == enabled) return
        discardAdvice()
        aiAdaptive = enabled
        refresh(telemetry, previewEffect)
    }

    fun applyAiSuggestion(
        suggestion: AiFilterSuggestion,
        telemetry: LiveTelemetry,
        previewEffect: PreviewFilterEffect?,
        request: AdviceRequest = adviceRequest(telemetry),
    ) {
        if (request.revision != adviceRevision || !sameScene(request.scene, telemetry)) return
        if (!shouldRequestAiFilterAdvice || (mode == FilterSelectionMode.MANUAL && suggestion.preset != preset)) return
        suggestionScene = telemetry
        aiSuggestion = suggestion
        refresh(telemetry, previewEffect)
    }

    fun invalidateScene(telemetry: LiveTelemetry, previewEffect: PreviewFilterEffect?) {
        discardAdvice()
        refresh(telemetry, previewEffect)
    }

    private fun discardAdvice() {
        adviceRevision++
        aiSuggestion = null
        suggestionScene = null
    }

    private fun sameScene(source: LiveTelemetry, current: LiveTelemetry): Boolean {
        if (source.hasPerson != current.hasPerson) return false
        val a = source.ambientLux ?: return true
        val b = current.ambientLux ?: return true
        // Crossing from dim indoor light to daylight invalidates the previous white balance.
        return !(minOf(a, b) < 100f && maxOf(a, b) > 500f)
    }

    fun setPreviewRequested(enabled: Boolean) {
        previewRequested = enabled
    }
}
