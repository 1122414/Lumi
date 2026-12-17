package com.lumi.camera.camera

import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.params.ColorSpaceTransform
import android.hardware.camera2.params.RggbChannelVector
import android.util.Log
import java.util.concurrent.Executor
import com.google.common.util.concurrent.ListenableFuture
import androidx.camera.camera2.interop.Camera2CameraControl
import androidx.camera.camera2.interop.CaptureRequestOptions
import androidx.camera.camera2.interop.ExperimentalCamera2Interop
import androidx.camera.core.Camera
import com.lumi.camera.shotplan.AiExposureSuggestion
import com.lumi.camera.shotplan.ProactivityMode
import com.lumi.camera.ui.ExposureUiState
import com.lumi.camera.vision.SceneFrame

/**
 * Owns Camera2 exposure, white-balance, quick-EV, AI-exposure, and native ISP/extension state.
 */
internal class ExposureHardwareController(
    initialExposureMode: ExposureControlMode = ExposureControlMode.AUTO,
    initialNativeProcessing: NativeProcessingMode = NativeProcessingMode.NATIVE_AI,
    private val onExposureState: (ExposureUiState) -> Unit,
    private val onNativeProcessingState: (NativeProcessingUiState) -> Unit,
    private val onMessage: (String) -> Unit,
) {
    var exposureMode: ExposureControlMode = initialExposureMode
        private set
    var nativeProcessingMode: NativeProcessingMode = initialNativeProcessing
        private set
    var capabilities: CameraCapabilities = CameraCapabilities()
    var actualExtensionMode: Int? = null
    var nativeCapability: NativeProcessingCapability = NativeProcessingCapability()
    var manualExposure: ManualExposureSettings = ManualExposureSettings()
        private set
    var latestAiExposure: AiExposureSuggestion? = null
        private set
    var pendingAiExposure: AiExposureSuggestion? = null
        private set
    var appliedAiExposure: AiExposureSuggestion? = null
        private set
    var quickEvSteps: Float = 0f
        private set

    private data class AppliedSettings(
        val mode: ExposureControlMode = ExposureControlMode.AUTO,
        val manual: ManualExposureSettings = ManualExposureSettings(),
        val ev: Float = 0f,
        val ai: AiExposureSuggestion? = null,
    )
    private var confirmed = AppliedSettings()
    private val operations = HardwareRequests()
    private var meterBaseline: ExposureBaseline? = null
    var waitingForMeter = false
        private set

    private var whiteBalanceLens: Long? = null
    private var waitingForWhiteBalance = false

    fun needsMeterUpdate(readings: FocalReadings): Boolean {
        val wb = readings.meteredWhiteBalance
        return (waitingForMeter && readings.lastAutoExposure().iso != null) ||
            (whiteBalanceLens != null && whiteBalanceLens != wb.lensGeneration) ||
            (waitingForWhiteBalance && wb.forCamera(capabilities) != null)
    }

    fun resolveProcessingPlan(): ResolvedProcessingPlan =
        NativeProcessingPolicy.resolve(nativeProcessingMode, exposureMode, nativeCapability)

    fun publishNativeProcessing() {
        onNativeProcessingState(
            NativeProcessingPolicy.uiState(nativeProcessingMode, exposureMode, nativeCapability, actualExtensionMode),
        )
    }

    fun buildTelemetry(
        readings: FocalReadings,
        ambientLux: Float?,
        frame: SceneFrame?,
    ): LiveTelemetry {
        val base = readings.latestExposure()
        val evStep = capabilities.evStep.takeIf { it > 0f } ?: (1f / 6f)
        val stats = frame?.lumaStats
        return LiveTelemetry(
            iso = base.iso,
            shutterNs = base.shutterNs,
            aperture = base.aperture ?: capabilities.primaryAperture,
            evSteps = base.evIndex * evStep,
            ambientLux = ambientLux,
            meanLuma = stats?.meanLuma ?: frame?.meanLuma,
            highlightClipPct = stats?.highlightClipPct,
            shadowClipPct = stats?.shadowClipPct,
            subjectVsBgDiff = stats?.subjectVsBgDiff,
            lightGuidance = stats?.lightGuidance,
        )
    }

    fun publishExposure(telemetry: LiveTelemetry) {
        onExposureState(
            ExposureUiState(
                mode = exposureMode,
                capabilities = capabilities,
                telemetry = telemetry,
                manual = manualExposure,
                meterBaseline = meterBaseline,
                pendingAiSuggestion = pendingAiExposure,
                appliedAiSuggestion = appliedAiExposure,
                latestAiSuggestion = latestAiExposure,
            ),
        )
    }

    /** Returns true if CameraX use-cases need rebinding due to extension or latency policy change. */
    fun setNativeProcessingMode(mode: NativeProcessingMode): Boolean {
        if (nativeProcessingMode == mode) return false
        val previousPlan = resolveProcessingPlan()
        nativeProcessingMode = mode
        val nextPlan = resolveProcessingPlan()
        publishNativeProcessing()
        onMessage(
            if (mode == NativeProcessingMode.PURE) "已切换至纯净原片（关闭本机 AI 优化）"
            else "已开启本机 AI 成像优化",
        )
        return previousPlan.extensionMode != nextPlan.extensionMode ||
            previousPlan.minimizeCaptureLatency != nextPlan.minimizeCaptureLatency
    }

    /** Returns true if CameraX needs rebinding (e.g. Manual mode bypassing vendor extension). */
    fun setExposureMode(mode: ExposureControlMode): Boolean {
        if (exposureMode == mode) return false
        val prevProc = resolveProcessingPlan()
        exposureMode = mode
        if (mode == ExposureControlMode.AUTO || mode == ExposureControlMode.MANUAL) {
            pendingAiExposure = null
            appliedAiExposure = null
        }
        val nextProc = resolveProcessingPlan()
        publishNativeProcessing()
        if (prevProc.extensionMode != nextProc.extensionMode) {
            if (nextProc.bypassedForManual) {
                onMessage("M 手动挡已临时避让本机厂商扩展，确保手动参数生效")
            }
            return true
        }
        return false
    }

    /** Returns true if CameraX needs rebinding. */
    fun updateManualExposure(settings: ManualExposureSettings): Boolean {
        manualExposure = settings
        val prevProc = resolveProcessingPlan()
        if (exposureMode != ExposureControlMode.MANUAL) {
            exposureMode = ExposureControlMode.MANUAL
        }
        appliedAiExposure = null
        pendingAiExposure = null
        val nextProc = resolveProcessingPlan()
        publishNativeProcessing()
        return prevProc.extensionMode != nextProc.extensionMode
    }

    fun resetManualExposure() {
        manualExposure = ManualExposureSettings()
        appliedAiExposure = null
        pendingAiExposure = null
    }

    fun setQuickEv(evSteps: Float): Boolean {
        if (exposureMode == ExposureControlMode.MANUAL) return false
        val minEv = capabilities.minEv.coerceAtLeast(-2.5f)
        val maxEv = capabilities.maxEv.coerceAtMost(2.5f)
        val clamped = evSteps.coerceIn(minEv, maxEv)
        if (kotlin.math.abs(clamped - quickEvSteps) < 0.01f) return false
        quickEvSteps = clamped
        return true
    }

    fun onAiExposureReceived(suggestion: AiExposureSuggestion?, proactivityMode: ProactivityMode): Boolean {
        if (suggestion != null) {
            latestAiExposure = suggestion
            if (exposureMode == ExposureControlMode.AI_AUTO) {
                if (proactivityMode == ProactivityMode.PROACTIVE) {
                    appliedAiExposure = suggestion
                    pendingAiExposure = null
                    return true
                } else if (proactivityMode == ProactivityMode.MANUAL) {
                    pendingAiExposure = suggestion
                }
            }
        } else if (pendingAiExposure != null) {
            pendingAiExposure = null
        }
        return false
    }

    fun onReferenceExposureReceived(suggestion: AiExposureSuggestion, proactivityMode: ProactivityMode) {
        latestAiExposure = suggestion
        if (exposureMode == ExposureControlMode.AI_AUTO && proactivityMode == ProactivityMode.MANUAL) {
            pendingAiExposure = suggestion
        }
    }

    fun applyPendingAiExposure(): AiExposureSuggestion? {
        val suggestion = pendingAiExposure ?: return null
        pendingAiExposure = null
        appliedAiExposure = suggestion
        onMessage("正在应用 AI 光影参数：${suggestion.summaryLabel()}")
        return suggestion
    }

    fun revertAiExposure() {
        appliedAiExposure = null
        pendingAiExposure = null
        onMessage("已还原为自动测光")
    }

    /** Returns Pair(applied, needsRebind). */
    fun applyLatestAiToManual(): Pair<Boolean, Boolean> {
        val suggestion = latestAiExposure ?: return (false to false)
        val prevProc = resolveProcessingPlan()
        manualExposure = ExposureSolver.fromAiSuggestion(suggestion, capabilities)
        exposureMode = ExposureControlMode.MANUAL
        pendingAiExposure = null
        appliedAiExposure = null
        val nextProc = resolveProcessingPlan()
        publishNativeProcessing()
        onMessage("已将 AI 建议填入 M 手动挡，可继续微调")
        return true to (prevProc.extensionMode != nextProc.extensionMode)
    }

    fun clearPendingAiExposure() {
        pendingAiExposure = null
    }

    fun releaseHardware(preserveExposure: Boolean) {
        actualExtensionMode = null
        publishNativeProcessing()
        operations.invalidate()
        whiteBalanceLens = null
        waitingForWhiteBalance = false
        meterBaseline = null
        waitingForMeter = false
        if (!preserveExposure) {
            pendingAiExposure = null
            appliedAiExposure = null
            quickEvSteps = 0f
            confirmed = AppliedSettings()
        }
    }

    @androidx.annotation.OptIn(ExperimentalCamera2Interop::class)
    fun applyToHardware(camera: Camera?, readings: FocalReadings, main: Executor,
        onRollback: (needsRebind: Boolean) -> Unit, recovering: Boolean = false) {
        val cam = camera ?: return
        val effectiveSettings = when (exposureMode) {
            ExposureControlMode.AUTO -> ManualExposureSettings(evSteps = quickEvSteps)
            ExposureControlMode.MANUAL -> manualExposure
            ExposureControlMode.AI_AUTO -> appliedAiExposure?.let { ExposureSolver.fromAiSuggestion(it, capabilities) }
                ?: ManualExposureSettings(evSteps = quickEvSteps)
        }
        val baseline = readings.lastAutoExposure()
        val singleLock = capabilities.supportsManualSensor && effectiveSettings.oneSensorValueLocked
        meterBaseline = baseline.takeIf { singleLock && it.iso != null && it.shutterNs != null }
        // On a fresh lens leave AE running until this binding supplies an actual metering result.
        waitingForMeter = singleLock && meterBaseline == null
        val settings = if (waitingForMeter) effectiveSettings.copy(iso = null, shutterNs = null) else effectiveSettings
        val resolved = ExposureSolver.resolve(settings, capabilities, meterBaseline ?: baseline)
        val requested = AppliedSettings(exposureMode, manualExposure, quickEvSteps, appliedAiExposure)
        val options = CaptureRequestOptions.Builder()
        if (resolved.aeAuto) {
            // Clear AE_MODE override so CameraX ImageCapture owns ON / ON_AUTO_FLASH / ON_ALWAYS_FLASH.
            options.clearCaptureRequestOption(CaptureRequest.CONTROL_AE_MODE)
            options.clearCaptureRequestOption(CaptureRequest.SENSOR_SENSITIVITY)
            options.clearCaptureRequestOption(CaptureRequest.SENSOR_EXPOSURE_TIME)
        } else {
            options.setCaptureRequestOption(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_OFF)
            resolved.manualIso?.let { options.setCaptureRequestOption(CaptureRequest.SENSOR_SENSITIVITY, it) }
            resolved.manualShutterNs?.let { options.setCaptureRequestOption(CaptureRequest.SENSOR_EXPOSURE_TIME, it) }
        }

        val meteredWb = readings.meteredWhiteBalance
        whiteBalanceLens = resolved.wbKelvin?.let { meteredWb.lensGeneration }
        val calibration = meteredWb.forCamera(capabilities)
        val wb = ExposureSolver.manualWhiteBalance(resolved.wbKelvin, calibration)
        waitingForWhiteBalance = resolved.wbKelvin != null && calibration == null
        if (wb != null) {
            options.setCaptureRequestOption(CaptureRequest.CONTROL_AWB_MODE, CaptureRequest.CONTROL_AWB_MODE_OFF)
            options.setCaptureRequestOption(
                CaptureRequest.COLOR_CORRECTION_MODE,
                CaptureRequest.COLOR_CORRECTION_MODE_TRANSFORM_MATRIX,
            )
            options.setCaptureRequestOption(
                CaptureRequest.COLOR_CORRECTION_TRANSFORM,
                ColorSpaceTransform(wb.transform.toIntArray()),
            )
            options.setCaptureRequestOption(
                CaptureRequest.COLOR_CORRECTION_GAINS,
                RggbChannelVector(wb.red, wb.greenEven, wb.greenOdd, wb.blue),
            )
        } else {
            options.clearCaptureRequestOption(CaptureRequest.CONTROL_AWB_MODE)
            options.clearCaptureRequestOption(CaptureRequest.COLOR_CORRECTION_MODE)
            options.clearCaptureRequestOption(CaptureRequest.COLOR_CORRECTION_TRANSFORM)
            options.clearCaptureRequestOption(CaptureRequest.COLOR_CORRECTION_GAINS)
        }

        if (resolved.aperture != null) {
            options.setCaptureRequestOption(CaptureRequest.LENS_APERTURE, resolved.aperture)
        } else {
            options.clearCaptureRequestOption(CaptureRequest.LENS_APERTURE)
        }

        val processing = resolveProcessingPlan()
        if (processing.sceneMode != null) {
            options.setCaptureRequestOption(CaptureRequest.CONTROL_SCENE_MODE, processing.sceneMode)
        } else {
            options.clearCaptureRequestOption(CaptureRequest.CONTROL_SCENE_MODE)
        }
        if (processing.edgeMode != null) {
            options.setCaptureRequestOption(CaptureRequest.EDGE_MODE, processing.edgeMode)
        } else {
            options.clearCaptureRequestOption(CaptureRequest.EDGE_MODE)
        }
        if (processing.noiseReductionMode != null) {
            options.setCaptureRequestOption(CaptureRequest.NOISE_REDUCTION_MODE, processing.noiseReductionMode)
        } else {
            options.clearCaptureRequestOption(CaptureRequest.NOISE_REDUCTION_MODE)
        }

        operations.apply(main, submit = {
            buildList<ListenableFuture<*>> {
                add(Camera2CameraControl.from(cam.cameraControl).setCaptureRequestOptions(options.build()))
                if (resolved.aeAuto && cam.cameraInfo.exposureState.isExposureCompensationSupported) {
                    add(cam.cameraControl.setExposureCompensationIndex(resolved.evIndex))
                }
            }
        }, confirmed = {
            if (!waitingForMeter) confirmed = requested
        }, rejected = { error ->
            val revision = operations.generation
            Log.w("LumiCamera", "Exposure change rejected", error)
            val previousPlan = resolveProcessingPlan()
            exposureMode = confirmed.mode
            manualExposure = confirmed.manual
            quickEvSteps = confirmed.ev
            if (requested.ai != null && requested.ai != confirmed.ai) pendingAiExposure = requested.ai
            appliedAiExposure = confirmed.ai
            waitingForMeter = false
            onMessage(if (recovering) "相机未能确认曝光参数，请重试。" else "曝光设置失败，已恢复上次确认的设置。")
            publishNativeProcessing()
            onRollback(previousPlan.extensionMode != resolveProcessingPlan().extensionMode)
            if (!recovering && operations.generation == revision) {
                applyToHardware(cam, readings, main, onRollback, recovering = true)
            }
        })
    }

}
