package com.lumi.camera.camera

import android.content.ContentValues
import android.content.Context
import android.hardware.camera2.CaptureRequest
import android.hardware.display.DisplayManager
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.MediaStore
import android.util.Log
import android.view.Surface
import android.view.View
import androidx.camera.camera2.interop.Camera2CameraControl
import androidx.camera.camera2.interop.Camera2Interop
import androidx.camera.camera2.interop.CaptureRequestOptions
import androidx.camera.camera2.interop.ExperimentalCamera2Interop
import androidx.camera.core.CameraSelector
import androidx.camera.core.Camera
import androidx.camera.core.FocusMeteringAction
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageCapture
import androidx.camera.core.ImageCaptureException
import androidx.camera.core.ImageProxy
import androidx.camera.core.Preview
import androidx.camera.core.UseCase
import androidx.camera.core.UseCaseGroup
import androidx.camera.core.ZoomState
import androidx.camera.extensions.ExtensionMode
import androidx.camera.extensions.ExtensionsManager
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.core.content.ContextCompat
import androidx.core.content.edit
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.Observer
import com.lumi.camera.BuildConfig
import com.lumi.camera.filter.AiFilterSuggestion
import com.lumi.camera.filter.FilterAdjuster
import com.lumi.camera.filter.FilterPreset
import com.lumi.camera.filter.FilterSelectionMode
import com.lumi.camera.filter.FilterSessionController
import com.lumi.camera.filter.FilterThumbnailRenderer
import com.lumi.camera.filter.FilterUiState
import com.lumi.camera.filter.PhotoFilterRenderer
import com.lumi.camera.filter.PreviewFilterEffect
import com.lumi.camera.guidance.GuideEvidence
import com.lumi.camera.guidance.Lens
import com.lumi.camera.guidance.Observation
import com.lumi.camera.guidance.ParallaxStepTracker
import com.lumi.camera.guidance.PoseGuide
import com.lumi.camera.guidance.PoseGuidance
import com.lumi.camera.guidance.RotationGuidance
import com.lumi.camera.guidance.RotationProjection
import com.lumi.camera.guidance.StepProgress
import com.lumi.camera.guidance.Uv
import com.lumi.camera.observability.LumiTelemetry
import com.lumi.camera.shotplan.AestheticPreferenceStore
import com.lumi.camera.shotplan.AiExposureSuggestion
import com.lumi.camera.shotplan.CompositionChoice
import com.lumi.camera.shotplan.CompositionDiagnostic
import com.lumi.camera.shotplan.CompositionPreset
import com.lumi.camera.shotplan.ConnectionResult
import com.lumi.camera.shotplan.DiagnosticInput
import com.lumi.camera.shotplan.DirectorCue
import com.lumi.camera.shotplan.ModelConfig
import com.lumi.camera.shotplan.ModelFailure
import com.lumi.camera.shotplan.ModelReply
import com.lumi.camera.shotplan.OnDeviceCompositionAdvisor
import com.lumi.camera.shotplan.PhotoCritique
import com.lumi.camera.shotplan.PhotoCritiqueProtocol
import com.lumi.camera.shotplan.PlanProblem
import com.lumi.camera.shotplan.PlanResult
import com.lumi.camera.shotplan.PoseScene
import com.lumi.camera.shotplan.PoseSilhouette
import com.lumi.camera.shotplan.PoseSubjectGroup
import com.lumi.camera.shotplan.PresetSelection
import com.lumi.camera.shotplan.ProactiveTrigger
import com.lumi.camera.shotplan.SessionShotMemory
import com.lumi.camera.shotplan.SessionShotRecord
import com.lumi.camera.shotplan.ProactivityMode
import com.lumi.camera.shotplan.RecommendationRequests
import com.lumi.camera.shotplan.ReferenceGuidance
import com.lumi.camera.shotplan.ReferenceImageLoader
import com.lumi.camera.shotplan.RememberedComposition
import com.lumi.camera.shotplan.RequestToken
import com.lumi.camera.shotplan.SubjectCandidate
import com.lumi.camera.shotplan.VisionChat
import com.lumi.camera.ui.ExposureUiState
import com.lumi.camera.ui.ReferenceUiState
import com.lumi.camera.vision.CloseupFraming
import com.lumi.camera.vision.CloseupProposal
import com.lumi.camera.vision.CompositionAnalyzer
import com.lumi.camera.vision.FaceBox
import com.lumi.camera.vision.LightGuidance
import com.lumi.camera.vision.LightGuidanceStabilizer
import com.lumi.camera.vision.OutlineAttempt
import com.lumi.camera.vision.PostShotRecrop
import com.lumi.camera.vision.PostShotReview
import com.lumi.camera.vision.RecommendationFrame
import com.lumi.camera.vision.SubjectOutline
import com.lumi.camera.vision.SubjectTracker
import com.lumi.camera.vision.SceneFrame
import com.lumi.camera.vision.TrackedShift
import java.net.SocketTimeoutException
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.math.abs
import kotlin.math.roundToInt

internal data class CandidateOverlay(
    val id: Int,
    val left: Float,
    val top: Float,
    val right: Float,
    val bottom: Float,
    val userPicked: Boolean = false,
)

internal data class CloseupOverlay(
    val id: String,
    val label: String,
    val targetZoom: Float,
    val left: Float,
    val top: Float,
    val right: Float,
    val bottom: Float,
)

internal data class SubjectChoiceChip(
    val id: Int,
    val label: String,
    val selected: Boolean,
)

internal fun buildSubjectChoiceChips(
    candidates: List<SubjectCandidate>,
    activeCandidateId: Int?,
): List<SubjectChoiceChip> {
    if (candidates.size < 2) return emptyList()
    val counts = candidates.groupingBy { it.label }.eachCount()
    return candidates.map { c ->
        val display = if ((counts[c.label] ?: 0) > 1) {
            val side = when {
                c.seed.x < 0.38 -> "左"
                c.seed.x > 0.62 -> "右"
                else -> "中"
            }
            "$side·${c.label}"
        } else {
            c.label
        }
        SubjectChoiceChip(
            id = c.id,
            label = display,
            selected = c.id == activeCandidateId,
        )
    }
}

// A nearby face can bridge a turn while the lock is continuous. Only the original
// identity may resume a lost face lock; a bystander must not revive it.
internal fun TrackedShift.supportsPortrait(
    capturedNs: Long,
    hadFaceLock: Boolean,
    lost: Boolean,
    faces: List<FaceBox>,
    bounds: FaceBox?,
): Boolean {
    if (!matched || capturedNs - timeNs !in 0..RotationGuidance.FRESH_NS) return false
    // A large portrait box can contain more static background than clothing.
    if (!hadFaceLock) return templateConsistent
    return !lost && bounds != null && faces.any {
        (it.left + it.right) / 2 in bounds.left..bounds.right &&
            (it.top + it.bottom) / 2 in bounds.top..bounds.bottom
    }
}

// Hide the box after two stale-frame windows. Identity recovery and the
// lost-subject notice keep their own, longer timeout.
internal fun outlineExpired(missingSinceNs: Long?, nowNs: Long): Boolean =
    missingSinceNs != null && nowNs - missingSinceNs >= 2 * RotationGuidance.FRESH_NS

// A reused shift has already been confirmed. A newly projected outline has not.
internal fun waitingForOutlineMatch(expectedInView: Boolean, confirmedNs: Long?, retained: TrackedShift?) =
    expectedInView && confirmedNs == null && retained?.matched != true

// A fresh camera pose alone cannot confirm that a tracked subject is still in view.
internal fun outlineMatchExpired(expectedInView: Boolean, lastMatchNs: Long, nowNs: Long) =
    expectedInView && nowNs - lastMatchNs !in 0L..(2 * RotationGuidance.FRESH_NS)

// A person can walk past the tracking margin without the camera turning away.
// The original location projected by camera motion alone can still be in view.
internal fun subjectExpectedInView(tracked: Uv?, portraitAnchor: Uv?): Boolean =
    (tracked != null && tracked.x in 0.05..0.95 && tracked.y in 0.05..0.95) ||
        (portraitAnchor != null && portraitAnchor.x in 0.0..1.0 && portraitAnchor.y in 0.0..1.0)

// Once lost, a face near the old position is insufficient. Anonymous faces require reselection.
internal fun canResumeFaceLock(anchorId: Int?, visibleIds: List<Int?>, groupIds: Set<Int> = emptySet()): Boolean =
    if (anchorId == RememberedComposition.GROUP_FACE_ID) groupIds.size >= 2 && visibleIds.containsAll(groupIds)
    else anchorId != null && anchorId >= 0 && anchorId in visibleIds

internal data class Viewfinder(
    val canRemember: Boolean = false,
    val hasTarget: Boolean = false,
    val portraitGuideId: Long? = null,
    val subjectLost: Boolean = false,
    val ring: Point? = null,
    val ready: Boolean = false,
    val merged: Boolean = false,
    val reason: String? = null,
    val outline: List<Point?> = emptyList(),
    val evidence: GuideEvidence = GuideEvidence.NO_OBSERVATION,
    val rollDeg: Double? = null,
    val pitchDeg: Double? = null,
    val suggestedZoom: Float? = null,
    val candidates: List<CandidateOverlay> = emptyList(),
    val subjectChoices: List<SubjectChoiceChip> = emptyList(),
    val closeups: List<CloseupOverlay> = emptyList(),
    val tapPoint: Point? = null,
    val viewpointDrifted: Boolean = false,
    val directorCue: DirectorCue? = null,
    val stepProgress: StepProgress? = null,
    val referenceGuidance: ReferenceGuidance? = null,
    val lightGuidance: LightGuidance? = null,
    val poseSilhouette: PoseSilhouette? = null,
    val isOfflineBaseline: Boolean = false,
    val meanLuma: Int? = null,
    val liveFaceCount: Int = 0,
    val livePrimaryFaceBox: FaceBox? = null,
    val poseScene: PoseScene? = null,
    val poseGender: PoseSubjectGroup? = null,
)

internal data class ViewfinderZoom(val ratio: Float = 1f, val min: Float = 1f, val max: Float = 1f,
    val changing: Boolean = false, val keyRatios: List<Float> = listOf(1f))

internal data class ViewfinderLens(val front: Boolean = false, val canSwitch: Boolean = false)

internal class CameraSession(
    private val view: PreviewView,
    private val owner: LifecycleOwner,
    private val onFrame: (Viewfinder) -> Unit,
    private val onBound: (Boolean) -> Unit,
    private val onMessage: (String) -> Unit,
    private val onRecommendationStatus: (String?) -> Unit,
    initialConfig: ModelConfig,
    private val onConnection: (ConnectionResult) -> Unit,
    private val onZoom: (ViewfinderZoom) -> Unit,
    private val onLens: (ViewfinderLens) -> Unit = {},
    private val onPreset: (PresetSelection) -> Unit = {},
    private val onCaptured: (PostShotReview) -> Unit = {},
    private val onExposure: (ExposureUiState) -> Unit = {},
    private val onReference: (ReferenceUiState) -> Unit = {},
    private val onNativeProcessing: (NativeProcessingUiState) -> Unit = {},
    private val onFilter: (FilterUiState) -> Unit = {},
    private val onControls: (CameraControlsUiState) -> Unit = {},
    private val onCaptureQueue: (CaptureQueueState) -> Unit = {},
    initialProactivity: ProactivityMode = ProactivityMode.MANUAL,
    initialExposureMode: ExposureControlMode = ExposureControlMode.AUTO,
    initialNativeProcessing: NativeProcessingMode = NativeProcessingMode.NATIVE_AI,
    initialFilterMode: FilterSelectionMode = FilterSelectionMode.MANUAL,
    initialFilterPreset: FilterPreset = FilterPreset.ORIGINAL,
    initialFilterIntensity: Float = FilterAdjuster.DEFAULT_INTENSITY,
    initialFilterAiAdaptive: Boolean = true,
    initialFlash: FlashOption = FlashOption.OFF,
    initialAspectRatio: CaptureAspectRatio = CaptureAspectRatio.FULL,
) : DefaultLifecycleObserver, DisplayManager.DisplayListener {
    private data class Binding(
        val size: Extent,
        val rotation: Int,
        val lensFacing: Int,
        val extensionMode: Int?,
        val minimizeLatency: Boolean,
        val useFilterEffect: Boolean,
        val compatPreviewMode: Boolean,
    )
    private val context = view.context
    private val main = ContextCompat.getMainExecutor(context)
    private val handler = Handler(Looper.getMainLooper())
    private val worker = Executors.newSingleThreadExecutor()
    private val network = Executors.newFixedThreadPool(4)
    private val capturePipeline = CapturePipeline(
        maxPending = 4,
        callbackExecutor = main,
        onStateChanged = { state -> if (!disposed) onCaptureQueue(state) },
        onError = { err -> Log.e("LumiCamera", "Capture pipeline processing failed", err) },
    )
    private var inFlightFilteredCaptures = 0
    private val requests = RecommendationRequests(initialConfig)
    private var call: VisionChat? = null
    private var requestGeometry: FrameGeometry? = null
    private val timeout = Runnable {
        if (requests.active != null) {
            val hadOfflineBaseline = run?.target?.isOfflineBaseline == true
            val missingFrame = requestGeometry == null
            if (call != null) onConnection(ConnectionResult.UNREACHABLE)
            cancelRecommendation()
            showCompositionTimeout(hadOfflineBaseline, missingFrame)
        }
    }
    private val future = ProcessCameraProvider.getInstance(context)
    private val displays = context.getSystemService(Context.DISPLAY_SERVICE) as DisplayManager
    private class Run(var target: RememberedComposition, val originalReason: String?, val subjectName: String? = null) {
        var reason: String? = originalReason
        var onFirstRing: (() -> Unit)? = null
        var latestCaptureNs = -1L
        var explainedRejection = false
        val guidance = PoseGuidance(target.observation)
        val portrait = if (target.outline?.person == true) PortraitStillness() else null
        var lastOutlineMatchNs: Long? = null
        var hadFaceLock = target.backgroundSource.subject?.let {
            it.id >= 0 || it.id == RememberedComposition.SINGLE_FACE_NO_ID
        } == true
        private var lastReady = false
        private var lastOffscreen = false
        private var lastOutline = false
        private var lastLogNs = 0L

        fun trace(guide: PoseGuide, outlined: Boolean, nowNs: Long) {
            if (!BuildConfig.DEBUG || (guide.offscreen == lastOffscreen && guide.ready == lastReady && outlined == lastOutline) ||
                nowNs - lastLogNs < 500_000_000L) return
            lastOffscreen = guide.offscreen
            lastOutline = outlined
            lastReady = guide.ready
            lastLogNs = nowNs
            Log.d("LumiGuidance", "ring=${guide.ring != null} offscreen=${guide.offscreen} ready=${guide.ready} angle=${"%.1f".format(guide.angleDeg)} outline=$outlined")
        }
    }
    private data class Selection(val name: String, val geometry: FrameGeometry, val source: Observation?, val outline: SubjectOutline?)
    private var presetSelection = PresetSelection()
    private var proactivityMode = initialProactivity
    private val proactiveTrigger = ProactiveTrigger()
    private val aestheticPrefs = AestheticPreferenceStore(context)
    private val sessionMemory = SessionShotMemory()
    private var lastReadyState = false
    private var selection: Selection? = null
    private var run: Run? = null
    private var guideSerial = 0L
    private var pendingCandidates: List<SubjectCandidate> = emptyList()
    private var pendingCandidateGeometry: FrameGeometry? = null
    private var lastCandidateFrame: SceneFrame? = null
    private var lastCandidates: List<SubjectCandidate> = emptyList()
    private var activeCandidateId: Int? = null
    private var pendingTapPreview: Point? = null
    private var latestCloseups: List<CloseupProposal> = emptyList()
    private var latestCloseupFrame: SceneFrame? = null
    private var latest: SceneFrame? = null
    private var latestLens: Lens? = null
    private var latestLensZoom = 1f
    private var latestShift: TrackedShift? = null
    private var lastFaceTrackedNs: Long = 0L
    private var latestStepProgress: StepProgress? = null
    private var stepSatisfiedSinceNs: Long? = null
    private val lightStabilizer = LightGuidanceStabilizer()
    private var trackerLostSinceNs: Long? = null
    private var subjectLostNotified = false
    private var poses: CameraPose? = null
    private var lightSensor: AmbientLightSensor? = null
    private var extensionsManager: ExtensionsManager? = null
    private val exposureController = ExposureHardwareController(
        initialExposureMode = initialExposureMode,
        initialNativeProcessing = initialNativeProcessing,
        onExposureState = onExposure,
        onNativeProcessingState = onNativeProcessing,
        onMessage = onMessage,
    )
    private val filterController = FilterSessionController(
        initialMode = initialFilterMode,
        initialPreset = initialFilterPreset,
        initialIntensity = initialFilterIntensity,
        initialAiAdaptive = initialFilterAiAdaptive,
        onStateChanged = onFilter,
    )
    private val referenceController = ReferenceSessionController(
        context = context,
        mainExecutor = main,
        workerExecutor = worker,
        networkExecutor = network,
        currentConfig = { requests.config },
        isDisposed = { disposed },
        onStateChanged = onReference,
        onMessage = onMessage,
        onRecipeExposure = { exp ->
            exposureController.onReferenceExposureReceived(exp, proactivityMode)
            publishExposureState()
        },
    )
    private var previewFilterEffect: PreviewFilterEffect? = null
    private var extensionsDisabledForSession = false
    private var filterEffectDisabledForSession = false
    private var compatFallbackNotified = false
    private var receivedFrameSinceBind = false
    private val previewWatchdog = Runnable {
        if (disposed || binding == null) return@Runnable
        val streaming = view.previewStreamState.value == PreviewView.StreamState.STREAMING
        if (receivedFrameSinceBind && streaming) return@Runnable
        val current = binding ?: return@Runnable
        when {
            current.extensionMode != null && !extensionsDisabledForSession -> {
                Log.w("LumiCamera", "Preview stalled with extension mode=${current.extensionMode}; falling back to standard pipeline")
                extensionsDisabledForSession = true
                bind()
            }
            current.useFilterEffect && !filterEffectDisabledForSession -> {
                Log.w("LumiCamera", "Preview stalled with GL filter effect; falling back to direct preview")
                filterEffectDisabledForSession = true
                notifyCompatFallback()
                bind()
            }
            view.implementationMode == PreviewView.ImplementationMode.COMPATIBLE -> {
                Log.w("LumiCamera", "Preview stalled in COMPATIBLE TextureView mode; switching to PERFORMANCE SurfaceView")
                view.implementationMode = PreviewView.ImplementationMode.PERFORMANCE
                notifyCompatFallback()
                bind()
            }
        }
    }
    private fun notifyCompatFallback() {
        if (!compatFallbackNotified) {
            compatFallbackNotified = true
            onMessage("已自动切换兼容取景模式")
        }
    }
    private fun shouldUseFilterEffect(): Boolean {
        if (filterEffectDisabledForSession || !DeviceQuirks.current().allowFilterPreviewEffect) return false
        val state = filterController.state
        if (state.isActive) return true
        // Keep an already-bound GL effect alive while the user drags intensity across 0%
        // on a non-ORIGINAL preset or AI_SMART, avoiding black-flash camera rebinds.
        return binding?.useFilterEffect == true &&
            (state.mode == FilterSelectionMode.AI_SMART || state.selectedPreset != FilterPreset.ORIGINAL)
    }
    private var flashOption = initialFlash
    private var hasFlashUnit = false
    private var torchEnabled = false
    private var aspectRatio = initialAspectRatio
    private var deviceSurfaceRotation = Surface.ROTATION_0
    private var lastTelemetryPushNs = 0L
    @Volatile private var observer: CompositionAnalyzer? = null
    private var provider: ProcessCameraProvider? = null
    private var binding: Binding? = null
    private val frames = FrameGate()
    private var uses = emptyArray<UseCase>()
    private var capture: ImageCapture? = null
    private var camera: Camera? = null
    private var lensFacing = CameraSelector.LENS_FACING_BACK
    private var canSwitchLens = false
    private var zoomObserver: Observer<ZoomState>? = null
    private val readings = FocalReadings()
    private var zoom = ViewfinderZoom()
    private var appliedZoom = 1f
    private var desiredZoom = 1f
    private var zoomGeneration = 0L
    private var zoomSinceNs = 0L
    private var zoomSettleUntilNs = 0L
    private var logZoomFrame = true
    private var disposed = false
    private val drawDirection = object : Runnable {
        override fun run() {
            if ((this@CameraSession.run == null && selection?.outline == null) || binding == null) return
            render()
            view.postOnAnimation(this)
        }
    }
    private val expire = Runnable {
        latest = null
        render()
    }
    private val clearPendingTap = Runnable {
        if (requests.active == null) {
            pendingTapPreview = null
            render()
        }
    }
    private val layout = View.OnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> bind() }

    fun attach() {
        view.addOnLayoutChangeListener(layout)
        displays.registerDisplayListener(this, handler)
        owner.lifecycle.addObserver(this)
        future.addListener({
            if (!disposed) {
                try {
                    val cameraProvider = future.get()
                    val hasBack = runCatching { cameraProvider.hasCamera(CameraSelector.DEFAULT_BACK_CAMERA) }.getOrDefault(false)
                    val hasFront = runCatching { cameraProvider.hasCamera(CameraSelector.DEFAULT_FRONT_CAMERA) }.getOrDefault(false)
                    if (!hasBack && hasFront) lensFacing = CameraSelector.LENS_FACING_FRONT
                    canSwitchLens = hasBack && hasFront
                    onLens(ViewfinderLens(lensFacing == CameraSelector.LENS_FACING_FRONT, canSwitchLens))
                    val extFuture = ExtensionsManager.getInstanceAsync(context, cameraProvider)
                    extFuture.addListener({
                        if (!disposed) {
                            extensionsManager = runCatching { extFuture.get() }.getOrNull()
                            provider = cameraProvider
                            bind()
                        }
                    }, main)
                } catch (e: Exception) {
                    Log.e("LumiCamera", "Camera provider unavailable", e)
                    onMessage("相机不可用，请检查权限和摄像头。")
                }
            }
        }, main)
    }
    override fun onStart(owner: LifecycleOwner) = bind()
    override fun onStop(owner: LifecycleOwner) = releaseBinding()
    override fun onDisplayChanged(displayId: Int) { if (view.display?.displayId == displayId) bind() }
    override fun onDisplayAdded(displayId: Int) = Unit
    override fun onDisplayRemoved(displayId: Int) = Unit

    private fun probeSupportedExtensions(baseSelector: CameraSelector): Set<Int> {
        val mgr = extensionsManager ?: return emptySet()
        return buildSet {
            for (mode in listOf(ExtensionMode.AUTO, ExtensionMode.HDR, ExtensionMode.NIGHT)) {
                val ok = runCatching { mgr.isExtensionAvailable(baseSelector, mode) }.getOrDefault(false)
                if (ok) add(mode)
            }
        }
    }

    private fun publishNativeProcessingState() = exposureController.publishNativeProcessing()

    fun setNativeProcessingMode(mode: NativeProcessingMode) {
        val needsRebind = exposureController.setNativeProcessingMode(mode)
        if (needsRebind) bind() else applyExposureToHardware()
    }

    private fun refreshFilterState() {
        filterController.refresh(currentTelemetry(), previewFilterEffect)
    }

    private fun syncFilterPreviewBinding() {
        val current = binding ?: return
        if (current.useFilterEffect != shouldUseFilterEffect()) {
            bind()
        }
    }

    fun selectAiSmartFilter() {
        filterController.selectAiSmart(currentTelemetry(), previewFilterEffect)
        syncFilterPreviewBinding()
    }

    fun selectFilterPreset(preset: FilterPreset) {
        filterController.selectPreset(preset, currentTelemetry(), previewFilterEffect)
        syncFilterPreviewBinding()
    }

    fun setFilterIntensity(intensity: Float) {
        filterController.setIntensity(intensity, currentTelemetry(), previewFilterEffect)
        syncFilterPreviewBinding()
    }

    fun setFilterAiAdaptive(enabled: Boolean) {
        filterController.setAiAdaptive(enabled, currentTelemetry(), previewFilterEffect)
        syncFilterPreviewBinding()
    }

    fun setFilterPreviewEnabled(enabled: Boolean) {
        filterController.setPreviewRequested(enabled)
        observer?.filterPreviewEnabled = enabled
        if (!enabled) observer?.latestFilterPreview = null
    }

    fun captureFilterPreviewBitmap(): android.graphics.Bitmap? =
        observer?.latestFilterPreview?.let(FilterThumbnailRenderer::sampleSquareFromPixels)

    @androidx.annotation.OptIn(ExperimentalCamera2Interop::class)
    private fun bind() {
        val p = provider ?: return
        val rotation = view.display?.rotation ?: return
        if (disposed || !owner.lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED) ||
            view.width <= 0 || view.height <= 0) return
        val front = lensFacing == CameraSelector.LENS_FACING_FRONT
        val baseSelector = if (front) CameraSelector.DEFAULT_FRONT_CAMERA else CameraSelector.DEFAULT_BACK_CAMERA
        val supportedExts = if (extensionsDisabledForSession) emptySet() else probeSupportedExtensions(baseSelector)
        val tentativeCap = exposureController.nativeCapability.copy(supportedExtensions = supportedExts)
        val initialPlan = NativeProcessingPolicy.resolve(
            exposureController.nativeProcessingMode,
            exposureController.exposureMode,
            tentativeCap,
        )
        // Resolve persisted filter state before deciding whether to attach PreviewFilterEffect on cold start.
        filterController.refresh(currentTelemetry(), null)
        val useFilterEffect = shouldUseFilterEffect()
        val compatPreviewMode = view.implementationMode == PreviewView.ImplementationMode.COMPATIBLE
        val next = Binding(
            size = Extent(view.width, view.height),
            rotation = rotation,
            lensFacing = lensFacing,
            extensionMode = initialPlan.extensionMode,
            minimizeLatency = initialPlan.minimizeCaptureLatency,
            useFilterEffect = useFilterEffect,
            compatPreviewMode = compatPreviewMode,
        )
        if (next == binding) return
        val viewport = view.getViewPort(rotation) ?: return
        releaseBinding()
        val generation = frames.session
        val effectiveSelector = initialPlan.extensionMode?.let { extMode ->
            runCatching { extensionsManager?.getExtensionEnabledCameraSelector(baseSelector, extMode) }
                .getOrNull()
        } ?: baseSelector
        val preview = Preview.Builder().setTargetRotation(rotation).build()
        val analysisBuilder = ImageAnalysis.Builder().setTargetRotation(rotation)
            .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
        Camera2Interop.Extender(analysisBuilder).setSessionCaptureCallback(readings)
        val analysis = analysisBuilder.build()
        val captureMode = if (initialPlan.minimizeCaptureLatency) {
            ImageCapture.CAPTURE_MODE_MINIMIZE_LATENCY
        } else {
            ImageCapture.CAPTURE_MODE_MAXIMIZE_QUALITY
        }
        val photo = ImageCapture.Builder()
            .setTargetRotation(rotation)
            .setCaptureMode(captureMode)
            .setFlashMode(flashOption.toImageCaptureFlashMode())
            .build()
        preview.setSurfaceProvider(view.surfaceProvider)
        var actualFilterEffect: PreviewFilterEffect? = if (useFilterEffect) {
            lateinit var createdEffect: PreviewFilterEffect
            createdEffect = PreviewFilterEffect(
                onFatalError = {
                    main.execute {
                        if (!disposed && !filterEffectDisabledForSession && previewFilterEffect === createdEffect) {
                            Log.w("LumiCamera", "GL filter preview failed; disabling preview filter effect")
                            filterEffectDisabledForSession = true
                            notifyCompatFallback()
                            bind()
                        }
                    }
                },
            ).also { it.updateGrade(filterController.activeGrade) }
            createdEffect
        } else {
            null
        }
        previewFilterEffect = actualFilterEffect
        fun buildUseCaseGroup(effect: PreviewFilterEffect?): UseCaseGroup {
            val builder = UseCaseGroup.Builder().setViewPort(viewport)
                .addUseCase(preview).addUseCase(analysis).addUseCase(photo)
            if (effect != null) builder.addEffect(effect.cameraEffect)
            return builder.build()
        }
        val group = buildUseCaseGroup(actualFilterEffect)
        uses = arrayOf(preview, analysis, photo)
        try {
            var actualExtensionMode = initialPlan.extensionMode
            var extensionBindFailed = false
            val camera = try {
                p.bindToLifecycle(owner, effectiveSelector, group)
            } catch (e: RuntimeException) {
                var boundCamera: Camera? = null
                if (effectiveSelector !== baseSelector) {
                    Log.w("LumiCamera", "Extension bind failed (mode=$actualExtensionMode), falling back to standard pipeline", e)
                    actualExtensionMode = null
                    extensionBindFailed = true
                    extensionsDisabledForSession = true
                    boundCamera = runCatching { p.bindToLifecycle(owner, baseSelector, group) }.getOrNull()
                }
                if (boundCamera == null && actualFilterEffect != null) {
                    Log.w("LumiCamera", "Bind with GL filter effect failed; retrying direct preview", e)
                    actualFilterEffect.release()
                    actualFilterEffect = null
                    previewFilterEffect = null
                    filterEffectDisabledForSession = true
                    notifyCompatFallback()
                    p.bindToLifecycle(owner, baseSelector, buildUseCaseGroup(null))
                } else {
                    boundCamera ?: throw e
                }
            }
            this.camera = camera
            appliedZoom = 1f
            receivedFrameSinceBind = false
            handler.removeCallbacks(previewWatchdog)
            handler.postDelayed(previewWatchdog, PREVIEW_WATCHDOG_MS)
            val sensors = CameraPose(context, rotation)
            poses = sensors
            if (!sensors.start()) onMessage("此设备的旋转矢量传感器不可用。")
            val luxSensor = AmbientLightSensor(context)
            lightSensor = luxSensor
            luxSensor.start()
            val optics = CameraOptics(camera.cameraInfo, readings)
            exposureController.capabilities = optics.capabilities()
            exposureController.nativeCapability = NativeProcessingCapability(
                supportedExtensions = if (extensionBindFailed) emptySet() else supportedExts,
                isp = optics.processingModes(),
            )
            val analyzer = CompositionAnalyzer(context, optics, sensors,
                mirrored = front,
                modelFrameReady = { token, sample -> main.execute { sendRecommendation(token, sample) } }) { result ->
                main.execute {
                    if (frames.accept(generation, 0, result.sequence)) receive(result)
                }
            }
            observer = analyzer
            analyzer.proactiveMonitor = proactivityMode == ProactivityMode.PROACTIVE
            analyzer.filterPreviewEnabled = filterController.previewRequested
            analysis.setAnalyzer(worker, analyzer)
            binding = next.copy(
                extensionMode = actualExtensionMode,
                useFilterEffect = actualFilterEffect != null,
            )
            capture = photo
            photo.targetRotation = deviceSurfaceRotation
            hasFlashUnit = camera.cameraInfo.hasFlashUnit()
            if (!hasFlashUnit && flashOption == FlashOption.TORCH) {
                flashOption = FlashOption.OFF
            }
            applyFlashToHardware()
            applyExposureToHardware()
            publishExposureState()
            publishNativeProcessingState()
            publishControlsState()
            refreshFilterState()
            val lensStops = rearZoomStops(context, camera.cameraInfo)
            val ranges = Observer<ZoomState> { range ->
                val resolvedStops = resolveZoomStops(lensStops, range.minZoomRatio, range.maxZoomRatio, rear = !front)
                if (this.camera === camera && (zoom.min != range.minZoomRatio || zoom.max != range.maxZoomRatio || zoom.keyRatios != resolvedStops)) {
                    zoom = zoom.copy(
                        min = range.minZoomRatio,
                        max = range.maxZoomRatio,
                        keyRatios = resolvedStops,
                    )
                    onZoom(zoom)
                    setZoom(desiredZoom)
                }
            }
            zoomObserver = ranges
            camera.cameraInfo.zoomState.observe(owner, ranges)
            onLens(ViewfinderLens(front, canSwitchLens))
            onBound(true)
        } catch (e: RuntimeException) {
            Log.e("LumiCamera", "Unable to bind ${if (front) "front" else "rear"} camera", e)
            releaseBinding()
            onMessage(if (front) "未能打开前置相机，请检查相机是否可用。" else "未能打开后置相机，请检查相机是否可用。")
        }
    }

    fun switchCamera() {
        val p = provider ?: return
        if (!canSwitchLens || zoom.changing) return
        val nextFacing = if (lensFacing == CameraSelector.LENS_FACING_BACK)
            CameraSelector.LENS_FACING_FRONT else CameraSelector.LENS_FACING_BACK
        val selector = if (nextFacing == CameraSelector.LENS_FACING_FRONT)
            CameraSelector.DEFAULT_FRONT_CAMERA else CameraSelector.DEFAULT_BACK_CAMERA
        if (!runCatching { p.hasCamera(selector) }.getOrDefault(false)) return
        lensFacing = nextFacing
        desiredZoom = 1f
        sessionMemory.clear()
        onLens(ViewfinderLens(lensFacing == CameraSelector.LENS_FACING_FRONT, canSwitchLens))
        bind()
    }

    private fun liveLens(fallback: Lens?): Lens? {
        val base = latestLens ?: fallback ?: return null
        val scale = (zoom.ratio / latestLensZoom).toDouble()
        if (!scale.isFinite() || scale <= 0.0 || abs(scale - 1.0) < 0.005) return base
        return base.copy(fx = base.fx * scale, fy = base.fy * scale)
    }

    private fun receive(frame: SceneFrame) {
        if (!receivedFrameSinceBind) {
            receivedFrameSinceBind = true
            if (view.previewStreamState.value == PreviewView.StreamState.STREAMING) {
                handler.removeCallbacks(previewWatchdog)
            }
        }
        LumiTelemetry.markFirstViewfinderFrame()
        if (zoom.changing || frame.capturedNs < zoomSinceNs) return
        if (frame.observation != null) {
            latestLens = frame.observation.lens
            latestLensZoom = appliedZoom
            if (logZoomFrame && BuildConfig.DEBUG) {
                Log.d("LumiZoom", "ratio=${zoom.ratio} min=${zoom.min} max=${zoom.max} fx=${frame.observation.lens.fx}")
                logZoomFrame = false
            }
        }
        handler.removeCallbacks(expire)
        val now = SystemClock.elapsedRealtimeNanos()
        val age = now - frame.capturedNs
        if (requestGeometry?.let { it != frame.geometry } == true) {
            cancelRecommendation()
            onRecommendationStatus("取景尺寸已变化，请重新推荐。")
        }
        if ((run?.target?.geometry ?: selection?.geometry)?.let { it != frame.geometry } == true) {
            run = null
            selection = null
            latestShift = null
            lastFaceTrackedNs = 0L
            latestStepProgress = null
            trackerLostSinceNs = null
            subjectLostNotified = false
            onRecommendationStatus(null)
            observer?.apply { watchPerson = false; tracker = null; stepTracker = null }
        }
        if (age !in 0..RotationGuidance.FRESH_NS) {
            expire.run()
            return
        }
        latest = frame
        val active = run
        val obs = frame.observation
        var faceTracked = false
        val activeOutline = active?.target?.outline
        val canFollowFace = !subjectLostNotified || canResumeFaceLock(
            active?.target?.backgroundSource?.subject?.id, frame.trackedFaces.map { it.id },
        )
        if (activeOutline?.person == true && obs != null && canFollowFace) {
            val anchorFace = active.target.backgroundSource.subject
            if (anchorFace != null) {
                val predicted = RotationProjection(active.target.backgroundSource, obs).project(anchorFace.center)
                val lensScale = obs.lens.fx / active.target.backgroundSource.lens.fx
                val liveCenter = RememberedComposition.matchLiveFace(anchorFace, predicted, frame.trackedFaces, lensScale)
                if (liveCenter != null) {
                    val ob = activeOutline.bounds
                    val bodyC0 = Uv((ob.left + ob.right) / 2.0, (ob.top + ob.bottom) / 2.0)
                    val offsetX = (bodyC0.x - anchorFace.center.x) * lensScale
                    val offsetY = (bodyC0.y - anchorFace.center.y) * (obs.lens.fy / active.target.backgroundSource.lens.fy)
                    val rawBodyCenter = Uv(
                        (liveCenter.x + offsetX).coerceIn(0.02, 0.98),
                        (liveCenter.y + offsetY).coerceIn(0.02, 0.98),
                    )
                    val prev = latestShift
                    val prevBody = prev?.directSubjectCenter
                    val smoothedBody = if (prevBody != null) {
                        Uv(
                            prevBody.x + 0.55 * (rawBodyCenter.x - prevBody.x),
                            prevBody.y + 0.55 * (rawBodyCenter.y - prevBody.y),
                        )
                    } else rawBodyCenter
                    val rawDx = if (predicted != null) liveCenter.x - predicted.x else 0.0
                    val rawDy = if (predicted != null) liveCenter.y - predicted.y else 0.0
                    val dx = if (prev != null && predicted != null) {
                        val initDx = prev.dx * (obs.lens.fx / prev.lens.fx)
                        initDx + 0.55 * (rawDx - initDx)
                    } else rawDx
                    val dy = if (prev != null && predicted != null) {
                        val initDy = prev.dy * (obs.lens.fy / prev.lens.fy)
                        initDy + 0.55 * (rawDy - initDy)
                    } else rawDy
                    latestShift = TrackedShift(
                        dx = dx,
                        dy = dy,
                        lens = obs.lens,
                        timeNs = obs.timeNs,
                        matched = true,
                        faceConfirmed = true,
                        directSubjectCenter = smoothedBody,
                    )
                    lastFaceTrackedNs = now
                    trackerLostSinceNs = null
                    if (subjectLostNotified) {
                        subjectLostNotified = false
                        onRecommendationStatus(null)
                    }
                    faceTracked = true
                }
            }
        }
        if (faceTracked) active?.hadFaceLock = true
        val shift = frame.shift
            ?.let { estimate ->
                if (faceTracked || activeOutline?.person != true || !estimate.matched) return@let estimate
                val bounds = if (active.hadFaceLock && obs != null && frame.faces.isNotEmpty())
                    active.target.liveSubjectBounds(obs.pose, obs.lens, estimate) else null
                if (estimate.supportsPortrait(frame.capturedNs, active.hadFaceLock, subjectLostNotified, frame.faces, bounds))
                    estimate else estimate.copy(matched = false)
            }
        val holdRecentFace = active?.target?.outline?.person == true &&
            latestShift?.faceConfirmed == true &&
            (now - lastFaceTrackedNs) in 0L..450_000_000L
        if (!faceTracked && !holdRecentFace && shift != null && now >= zoomSettleUntilNs) {
            if (shift.matched) {
                latestShift = shift
                trackerLostSinceNs = null
                if (subjectLostNotified) {
                    subjectLostNotified = false
                    onRecommendationStatus(null)
                }
            } else if (trackerLostSinceNs == null) {
                trackerLostSinceNs = now
            }
        }
        if (activeOutline != null && trackerLostSinceNs == null) {
            latestShift?.takeIf { it.matched }?.let {
                active.lastOutlineMatchNs = maxOf(active.lastOutlineMatchNs ?: active.target.backgroundSource.timeNs, it.timeNs)
            }
        }
        active?.portrait?.let { motion ->
            // A template can still measure movement between identity confirmations.
            // Only the confirmed lock below can authorize an automatic exposure.
            val estimate = if (faceTracked) latestShift else frame.shift
            if (obs != null && frame.pixels != null && estimate?.matched == true &&
                frame.capturedNs - estimate.timeNs in 0..RotationGuidance.FRESH_NS) {
                motion.observe(estimate.timeNs,
                    active.target.liveSubjectBounds(obs.pose, obs.lens, estimate))
            } else if (subjectLostNotified) {
                motion.observe(frame.capturedNs, null)
            }
        }
        if (active?.target?.stepDirection != null && frame.stepProgress != null) {
            latestStepProgress = frame.stepProgress
        }
        if (now - lastTelemetryPushNs >= 250_000_000L) {
            lastTelemetryPushNs = now
            publishExposureState()
            refreshFilterState()
        }
        render()
        if (proactivityMode == ProactivityMode.PROACTIVE &&
            requests.config.validationError(BuildConfig.DEBUG) == null) {
            val trigger = proactiveTrigger.evaluate(
                nowNs = now,
                pose = poses?.latestAt(now) ?: frame.observation?.pose,
                rollDeg = (poses?.latestAt(now) ?: frame.observation?.pose)?.horizonRollDeg(),
                faces = frame.faces,
                meanLuma = frame.meanLuma,
                hasActiveGuidance = run != null,
                isRequestBusy = requests.active != null,
            )
            if (trigger != null) {
                recommend(null, null, trigger.statusHint)
            }
        }
        handler.postDelayed(expire, (RotationGuidance.FRESH_NS - age) / 1_000_000L + 1)
    }

    private fun render() {
        val size = binding?.size ?: return
        val now = SystemClock.elapsedRealtimeNanos()
        val fresh = latest?.takeIf { now - it.capturedNs in 0..RotationGuidance.FRESH_NS }
        val current = fresh?.observation
        val active = run
        val identified = selection
        val pose = poses?.latestAt(now) ?: current?.pose
        val rollDeg = pose?.horizonRollDeg()
        val pitchDeg = pose?.elevationDeg(front = lensFacing == CameraSelector.LENS_FACING_FRONT)
        val candidateOverlays = pendingCandidateGeometry?.let { candGeom ->
            if (pendingCandidates.isEmpty()) emptyList() else {
                val candRef = candGeom.referenceSize
                val candMap = FrameMapping(candGeom, size)
                pendingCandidates.map { c ->
                    val tl = candMap.referenceToPreview(Point((c.box.left * candRef.width).toFloat(), (c.box.top * candRef.height).toFloat()))
                    val br = candMap.referenceToPreview(Point((c.box.right * candRef.width).toFloat(), (c.box.bottom * candRef.height).toFloat()))
                    CandidateOverlay(c.id, minOf(tl.x, br.x), minOf(tl.y, br.y), maxOf(tl.x, br.x), maxOf(tl.y, br.y), c.userPicked)
                }
            }
        }.orEmpty()
        val stabilizedLight = lightStabilizer.update(fresh?.lumaStats?.lightGuidance, now)
        val geometry = active?.target?.geometry ?: identified?.geometry
        if (geometry == null) {
            latestCloseups = emptyList()
            latestCloseupFrame = null
            onFrame(Viewfinder(
                canRemember = current != null,
                rollDeg = rollDeg,
                pitchDeg = pitchDeg,
                candidates = candidateOverlays,
                closeups = emptyList(),
                tapPoint = pendingTapPreview,
                lightGuidance = null,
                meanLuma = fresh?.meanLuma,
                liveFaceCount = fresh?.faces?.size ?: 0,
                livePrimaryFaceBox = fresh?.faces?.maxByOrNull { (it.right - it.left) * (it.bottom - it.top) },
            ))
            return
        }
        val lens = liveLens(active?.target?.observation?.lens ?: identified?.source?.lens)
        val expectedCenter = if (active != null && pose != null && lens != null) {
            active.target.predictedSubjectCenter(pose, lens, latestShift)
        } else null
        val portraitAnchor = if (trackerLostSinceNs != null && active?.target?.outline?.person == true &&
            pose != null && lens != null) active.target.predictedSubjectCenter(pose, lens, null) else null
        val expectedInView = subjectExpectedInView(expectedCenter, portraitAnchor)
        val lostInView = active?.target?.outline != null && expectedInView &&
            trackerLostSinceNs?.let { now - it >= SUBJECT_LOST_NS } == true
        if (lostInView) {
            active?.guidance?.resetHold()
            if (!subjectLostNotified) {
                subjectLostNotified = true
                onRecommendationStatus("未检测到主体，移回画面或长按重选")
            }
        } else if (subjectLostNotified && !expectedInView) {
            subjectLostNotified = false
            onRecommendationStatus(null)
        }
        val trackedOutline = active?.target?.outline?.let { it.person || observer?.tracker != null } == true
        val staleMatch = active != null && trackedOutline && outlineMatchExpired(
            expectedInView, active.lastOutlineMatchNs ?: active.target.backgroundSource.timeNs, now,
        )
        if (staleMatch) active?.guidance?.resetHold()
        val subjectLost = lostInView || staleMatch
        val guide = if (active != null && pose != null && lens != null && !subjectLost) {
            val liveTarget = active.target.targetFor(pose, lens, latestShift)
            active.guidance.update(pose, lens, now, liveTarget)
        } else PoseGuide(null, rollDeg = rollDeg)
        if (guide.ring != null && active != null) {
            active.onFirstRing?.invoke()
            active.onFirstRing = null
        }
        val ref = geometry.referenceSize
        val mapping = FrameMapping(geometry, size)
        fun preview(p: Uv) = mapping.referenceToPreview(Point((p.x * ref.width).toFloat(), (p.y * ref.height).toFloat()))
        val outlineSource = active?.target?.outline ?: identified?.outline
        val hideOutline = subjectLost || outlineExpired(trackerLostSinceNs, now) ||
            (trackedOutline && waitingForOutlineMatch(expectedInView, active?.lastOutlineMatchNs, latestShift))
        val outline = if (outlineSource == null || pose == null || lens == null || hideOutline) emptyList() else {
            val shift = latestShift
            val ob = outlineSource.bounds
            val directCenter = if (shift?.faceConfirmed == true) shift.directSubjectCenter else null
            if (directCenter != null) {
                val scaleX = lens.fx / outlineSource.sourceObservation.lens.fx
                val scaleY = lens.fy / outlineSource.sourceObservation.lens.fy
                val c0x = (ob.left + ob.right) / 2.0
                val c0y = (ob.top + ob.bottom) / 2.0
                outlineSource.capturePoints.map { point ->
                    point?.let { p ->
                        preview(
                            Uv(
                                (directCenter.x + (p.x - c0x) * scaleX).coerceIn(-0.2, 1.2),
                                (directCenter.y + (p.y - c0y) * scaleY).coerceIn(-0.2, 1.2),
                            ),
                        )
                    }
                }
            } else {
                val liveObs = outlineSource.sourceObservation.copy(timeNs = now, pose = pose, lens = lens)
                val projection = RotationProjection(outlineSource.sourceObservation, liveObs)
                val shiftDx = if (shift != null) shift.dx * (lens.fx / shift.lens.fx) else 0.0
                val shiftDy = if (shift != null) shift.dy * (lens.fy / shift.lens.fy) else 0.0
                val apparentScale = (shift?.scale ?: 1.0).coerceIn(0.55, 1.55)
                val anchorCenter = projection.project(Uv((ob.left + ob.right) / 2.0, (ob.top + ob.bottom) / 2.0))
                outlineSource.capturePoints.map { point ->
                    point?.let(projection::project)?.let { p ->
                        val scaled = if (anchorCenter != null && abs(apparentScale - 1.0) > 0.01) {
                            Uv(
                                anchorCenter.x + (p.x - anchorCenter.x) * apparentScale,
                                anchorCenter.y + (p.y - anchorCenter.y) * apparentScale,
                            )
                        } else p
                        preview(Uv(scaled.x + shiftDx, scaled.y + shiftDy))
                    }
                }
            }
        }
        val activePersonOutline = active?.target?.outline?.takeIf { it.person }
        val closeupOverlays = if (fresh != null &&
            active != null &&
            activePersonOutline != null &&
            !subjectLost &&
            requests.active == null &&
            proactivityMode != ProactivityMode.QUIET &&
            lensFacing == CameraSelector.LENS_FACING_BACK &&
            !zoom.changing &&
            zoom.max > zoom.ratio + 0.45f) {
            val livePersonBounds = if (pose != null && lens != null) {
                active.target.liveSubjectBounds(pose, lens, latestShift)
            } else activePersonOutline.bounds
            val proposals = CloseupFraming.generateForSelectedPerson(
                selectedPersonBounds = livePersonBounds,
                faces = fresh.faces,
                currentZoom = zoom.ratio,
                zoomStops = zoom.keyRatios,
                maxZoom = zoom.max,
            )
            latestCloseups = proposals
            latestCloseupFrame = if (proposals.isNotEmpty()) fresh else null
            if (proposals.isEmpty()) emptyList() else {
                val refSize = fresh.geometry.referenceSize
                val map = FrameMapping(fresh.geometry, size)
                proposals.map { p ->
                    val tl = map.referenceToPreview(Point((p.box.left * refSize.width).toFloat(), (p.box.top * refSize.height).toFloat()))
                    val br = map.referenceToPreview(Point((p.box.right * refSize.width).toFloat(), (p.box.bottom * refSize.height).toFloat()))
                    CloseupOverlay(
                        id = p.id,
                        label = p.chipLabel,
                        targetZoom = p.targetZoom,
                        left = minOf(tl.x, br.x),
                        top = minOf(tl.y, br.y),
                        right = maxOf(tl.x, br.x),
                        bottom = maxOf(tl.y, br.y),
                    )
                }
            }
        } else {
            latestCloseups = emptyList()
            latestCloseupFrame = null
            emptyList()
        }
        active?.trace(guide, outline.any { it != null }, now)
        val evidence = when {
            active == null -> GuideEvidence.NO_OBSERVATION
            guide.ring == null -> GuideEvidence.STALE
            guide.ready -> GuideEvidence.CONFIRMED
            guide.offscreen -> GuideEvidence.RETURN_DIRECTION
            else -> GuideEvidence.VERIFYING_COMPOSITION
        }
        val activeSuggestedZoom = active?.target?.suggestedZoom?.takeIf { targetZoom ->
            abs(zoom.ratio - targetZoom) > 0.15f && targetZoom in zoom.min..zoom.max
        }
        val viewpointDrifted = active != null && pose != null && lens != null &&
            latestShift?.faceConfirmed != true &&
            active.target.isViewpointDrifted(pose, lens)
        val rawStep = if (active?.target?.stepDirection != null) latestStepProgress else null
        val visibleStep = when {
            rawStep == null || viewpointDrifted -> {
                stepSatisfiedSinceNs = null
                null
            }
            rawStep.satisfied -> {
                val since = stepSatisfiedSinceNs ?: now.also { stepSatisfiedSinceNs = it }
                if (now - since < STEP_SATISFIED_DISPLAY_NS) rawStep else null
            }
            else -> {
                stepSatisfiedSinceNs = null
                rawStep
            }
        }
        if (guide.ready && !lastReadyState) {
            LumiTelemetry.recordGuidanceReady()
        }
        lastReadyState = guide.ready
        val subjectChoices = if (active != null && !subjectLost && lastCandidates.size >= 2) {
            buildSubjectChoiceChips(lastCandidates, activeCandidateId)
        } else {
            emptyList()
        }
        onFrame(Viewfinder(
            canRemember = current != null,
            hasTarget = active != null,
            portraitGuideId = if (active?.portrait != null) guideSerial else null,
            subjectLost = subjectLost,
            ring = guide.ring?.let(::preview),
            ready = guide.ready,
            merged = guide.ready,
            reason = active?.reason ?: identified?.name,
            outline = outline,
            evidence = evidence,
            rollDeg = guide.rollDeg ?: rollDeg,
            pitchDeg = pitchDeg,
            suggestedZoom = activeSuggestedZoom,
            candidates = candidateOverlays,
            subjectChoices = subjectChoices,
            closeups = closeupOverlays,
            tapPoint = pendingTapPreview,
            viewpointDrifted = viewpointDrifted,
            directorCue = active?.target?.directorCue,
            stepProgress = visibleStep,
            referenceGuidance = active?.target?.referenceGuidance,
            lightGuidance = if (active != null) stabilizedLight else null,
            poseSilhouette = active?.target?.poseSilhouette,
            isOfflineBaseline = active?.target?.isOfflineBaseline == true,
            meanLuma = fresh?.meanLuma,
            liveFaceCount = fresh?.faces?.size ?: 0,
            livePrimaryFaceBox = fresh?.faces?.maxByOrNull { (it.right - it.left) * (it.bottom - it.top) },
            poseScene = active?.target?.poseScene,
            poseGender = active?.target?.poseGender,
        ))
    }

    private fun startGuide(target: RememberedComposition, reason: String? = null, subjectName: String? = null,
        refining: Boolean = false, firstRing: (() -> Unit)? = null) {
        if (!refining) guideSerial++
        observer?.watchPerson = target.outline?.person == true
        run = Run(target, reason, subjectName).also { it.onFirstRing = firstRing }
        view.removeCallbacks(drawDirection)
        view.postOnAnimation(drawDirection)
        render()
    }

    fun selectPreset(preset: CompositionPreset) {
        val active = run
        val nextThird = when {
            preset != CompositionPreset.RULE_OF_THIRDS -> presetSelection.thirdChoice
            presetSelection.preset == CompositionPreset.RULE_OF_THIRDS ->
                if (presetSelection.thirdChoice == CompositionChoice.LEFT_THIRD) CompositionChoice.RIGHT_THIRD else CompositionChoice.LEFT_THIRD
            active?.target?.originalChoice == CompositionChoice.LEFT_THIRD -> CompositionChoice.LEFT_THIRD
            active?.target?.originalChoice == CompositionChoice.RIGHT_THIRD -> CompositionChoice.RIGHT_THIRD
            else -> presetSelection.thirdChoice
        }
        presetSelection = PresetSelection(preset, nextThird)
        onPreset(presetSelection)
        if (active != null && active.target.outline != null) {
            val now = SystemClock.elapsedRealtimeNanos()
            val pose = poses?.latestAt(now) ?: latest?.observation?.pose ?: active.target.backgroundSource.pose
            val lens = liveLens(active.target.observation.lens) ?: active.target.observation.lens
            val updated = active.target.withPreset(presetSelection, pose, lens, latestShift)
            active.target = updated
            active.reason = if (preset == CompositionPreset.AUTO) {
                active.originalReason
            } else {
                val label = updated.choice?.label ?: preset.label
                active.subjectName?.let { "$it·$label" } ?: label
            }
            active.guidance.resetHold()
            if (preset != CompositionPreset.AUTO) {
                val isPortrait = latest?.faces?.isNotEmpty() == true || active.target.outline?.person == true
                aestheticPrefs.recordComposition(
                    choice = updated.choice,
                    zoomRatio = zoom.ratio,
                    isPortrait = isPortrait,
                    filterId = filterController.state.resolvedPreset.id,
                )
            }
            render()
        }
    }

    fun recordRecropPreference(proposalId: String, isPortrait: Boolean = false) {
        aestheticPrefs.recordRecrop(proposalId, isPortrait = isPortrait)
    }

    fun recordPhotoShared(uri: Uri) {
        aestheticPrefs.recordPhotoShared(uri.toString())
    }

    fun recordPhotoDeleted(uri: Uri) {
        aestheticPrefs.recordPhotoDeleted(uri.toString())
    }

    fun critiquePhoto(bitmap: android.graphics.Bitmap): Result<PhotoCritique> {
        val cfg = requests.config
        cfg.validationError(BuildConfig.DEBUG)?.let {
            return Result.failure(IllegalStateException(it))
        }
        return runCatching {
            val jpeg = PhotoCritiqueProtocol.encodeForCritique(bitmap)
            val deadlineNs = SystemClock.elapsedRealtimeNanos() + TimeUnit.SECONDS.toNanos(20)
            VisionChat(cfg, deadlineNs).critiquePhoto(jpeg)
        }
    }

    fun preferenceSummary(): String = aestheticPrefs.read().summaryLabel()

    fun resetPreferences() {
        aestheticPrefs.clear()
        onMessage("已重置本地构图偏好记忆")
    }

    fun rememberComposition() {
        val frame = latest ?: return
        val now = SystemClock.elapsedRealtimeNanos()
        if (now - frame.capturedNs !in 0..RotationGuidance.FRESH_NS) {
            expire.run()
            return
        }
        val capturePose = frame.observation?.pose ?: return
        if (poses?.at(now)?.degreesTo(capturePose)?.let { it <= 1.5 } != true) {
            onMessage("取景时的姿态已变化，本次未记录。")
            return
        }
        val target = RememberedComposition.remembered(frame) ?: return
        cancelRecommendation()
        onRecommendationStatus(null)
        selection = null
        latestShift = null
        latestStepProgress = null
        trackerLostSinceNs = null
        subjectLostNotified = false
        observer?.apply { tracker = null; stepTracker = null }
        startGuide(target)
    }

    fun useModelConfig(config: ModelConfig) {
        cancelRecommendation()
        requests.useConfig(config)
        view.removeCallbacks(drawDirection)
        run = null
        selection = null
        latestShift = null
        latestStepProgress = null
        trackerLostSinceNs = null
        subjectLostNotified = false
        observer?.apply { watchPerson = false; tracker = null; stepTracker = null }
        onRecommendationStatus(null)
        onFrame(Viewfinder(canRemember = latest?.observation != null))
    }

    private fun focusOnPreviewPoint(x: Float, y: Float) {
        val cam = camera ?: return
        if (view.width <= 0 || view.height <= 0) return
        val point = view.meteringPointFactory.createPoint(x, y)
        val action = FocusMeteringAction.Builder(point, FocusMeteringAction.FLAG_AF or FocusMeteringAction.FLAG_AE)
            .setAutoCancelDuration(5, TimeUnit.SECONDS)
            .build()
        runCatching { cam.cameraControl.startFocusAndMetering(action) }
    }

    fun setProactivityMode(mode: ProactivityMode) {
        if (proactivityMode == mode) return
        proactivityMode = mode
        observer?.proactiveMonitor = mode == ProactivityMode.PROACTIVE
        proactiveTrigger.reset()
        if (mode == ProactivityMode.QUIET) {
            cancelRecommendation()
            view.removeCallbacks(drawDirection)
            run = null
            selection = null
            latestShift = null
            lastFaceTrackedNs = 0L
            latestStepProgress = null
            trackerLostSinceNs = null
            subjectLostNotified = false
            lastReadyState = false
            exposureController.clearPendingAiExposure()
            observer?.apply { watchPerson = false; tracker = null; stepTracker = null }
            onRecommendationStatus(null)
            publishExposureState()
            render()
        }
    }

    private fun currentTelemetry(frame: SceneFrame? = latest): LiveTelemetry =
        exposureController.buildTelemetry(readings, lightSensor?.latestLux, frame)

    private fun publishExposureState() = exposureController.publishExposure(currentTelemetry())

    fun setExposureMode(mode: ExposureControlMode) {
        val needsRebind = exposureController.setExposureMode(mode)
        if (needsRebind) {
            bind()
        } else {
            applyExposureToHardware()
            publishExposureState()
            publishControlsState()
        }
    }

    fun updateManualExposure(settings: ManualExposureSettings) {
        val needsRebind = exposureController.updateManualExposure(settings)
        if (needsRebind) {
            bind()
        } else {
            applyExposureToHardware()
            publishExposureState()
        }
    }

    fun resetManualExposure() {
        exposureController.resetManualExposure()
        applyExposureToHardware()
        publishExposureState()
    }

    fun applyPendingAiExposure() {
        exposureController.applyPendingAiExposure() ?: return
        applyExposureToHardware()
        publishExposureState()
    }

    fun revertAiExposure() {
        exposureController.revertAiExposure()
        applyExposureToHardware()
        publishExposureState()
    }

    fun applyLatestAiToManual() {
        val (applied, needsRebind) = exposureController.applyLatestAiToManual()
        if (!applied) return
        if (needsRebind) {
            bind()
        } else {
            applyExposureToHardware()
            publishExposureState()
        }
    }

    fun loadReferenceImage(uri: Uri) = referenceController.loadImage(uri)

    fun retryReferenceAnalysis() = referenceController.retryAnalysis()

    fun toggleReferenceOverlay() = referenceController.toggleOverlay()

    fun setReferenceOverlayAlpha(alpha: Float) = referenceController.setOverlayAlpha(alpha)

    fun clearReferenceImage() = referenceController.clear()

    private fun applyExposureToHardware() = exposureController.applyToHardware(camera, readings)

    private fun applyFlashToHardware() {
        val cam = camera ?: return
        val photo = capture
        if (!hasFlashUnit) {
            photo?.flashMode = ImageCapture.FLASH_MODE_OFF
            torchEnabled = false
            return
        }
        val wantTorch = flashOption.usesTorch
        if (wantTorch != torchEnabled) {
            torchEnabled = wantTorch
            runCatching { cam.cameraControl.enableTorch(wantTorch) }
        }
        photo?.flashMode = flashOption.toImageCaptureFlashMode()
    }

    private fun publishControlsState() {
        val caps = exposureController.capabilities
        onControls(
            CameraControlsUiState(
                flash = if (hasFlashUnit) flashOption else FlashOption.OFF,
                hasFlash = hasFlashUnit,
                aspectRatio = aspectRatio,
                quickEvSteps = exposureController.quickEvSteps,
                minEvSteps = caps.minEv.coerceAtLeast(-2.5f),
                maxEvSteps = caps.maxEv.coerceAtMost(2.5f),
                canQuickEv = exposureController.exposureMode != ExposureControlMode.MANUAL,
            ),
        )
    }

    fun cycleFlash(): FlashOption {
        if (!hasFlashUnit) {
            onMessage("当前镜头不支持闪光灯")
            return FlashOption.OFF
        }
        flashOption = flashOption.next()
        applyFlashToHardware()
        publishControlsState()
        if (exposureController.exposureMode == ExposureControlMode.MANUAL &&
            (flashOption == FlashOption.AUTO || flashOption == FlashOption.ON)) {
            onMessage("M 手动挡下请用「常亮补光」或切回自动曝光以触发闪光")
        }
        return flashOption
    }

    fun setAspectRatio(next: CaptureAspectRatio) {
        if (aspectRatio == next) return
        aspectRatio = next
        publishControlsState()
    }

    fun setDeviceOrientationDegrees(bucketDegrees: Int) {
        val nextRotation = DeviceOrientationHelper.toSurfaceRotation(bucketDegrees)
        if (deviceSurfaceRotation == nextRotation) return
        deviceSurfaceRotation = nextRotation
        capture?.targetRotation = nextRotation
    }

    fun focusAt(x: Float, y: Float): Boolean {
        val cam = camera ?: return false
        if (zoom.changing || view.width <= 0 || view.height <= 0) return false
        focusOnPreviewPoint(x, y)
        if (exposureController.exposureMode != ExposureControlMode.MANUAL && exposureController.quickEvSteps != 0f) {
            exposureController.resetQuickEv()
            runCatching { cam.cameraControl.setExposureCompensationIndex(0) }
            publishControlsState()
        }
        return true
    }

    fun setQuickEv(evSteps: Float) {
        val cam = camera ?: return
        if (!exposureController.setQuickEv(evSteps)) return
        val caps = exposureController.capabilities
        val step = caps.evStep.takeIf { it > 0f } ?: (1f / 6f)
        val idx = (exposureController.quickEvSteps / step).roundToInt().coerceIn(caps.evIndexRange.first, caps.evIndexRange.last)
        runCatching { cam.cameraControl.setExposureCompensationIndex(idx) }
        publishControlsState()
    }

    fun tapSubject(x: Float, y: Float) {
        val size = binding?.size ?: return
        if (zoom.changing) return
        focusOnPreviewPoint(x, y)
        val geometry = latest?.geometry
        val tapUv = if (geometry != null) {
            val ref = FrameMapping(geometry, size).previewToReference(Point(x, y))
            val refSize = geometry.referenceSize
            ref?.let { Uv((it.x / refSize.width).toDouble().coerceIn(0.01, 0.99), (it.y / refSize.height).toDouble().coerceIn(0.01, 0.99)) }
        } else {
            Uv((x / size.width).toDouble().coerceIn(0.01, 0.99), (y / size.height).toDouble().coerceIn(0.01, 0.99))
        }
        if (proactivityMode == ProactivityMode.QUIET) {
            pendingTapPreview = Point(x, y)
            render()
            handler.removeCallbacks(clearPendingTap)
            handler.postDelayed(clearPendingTap, 900L)
            return
        }
        recommend(tapUv, Point(x, y))
    }

    fun selectSubjectCandidate(candidateId: Int) {
        val picked = lastCandidates.firstOrNull { it.id == candidateId } ?: return
        val source = lastCandidateFrame ?: return
        if (binding == null || zoom.changing) return
        val reordered = lastCandidates.map { c ->
            c.copy(userPicked = c.id == candidateId)
        }
        activeCandidateId = candidateId
        cancelRecommendation()
        val now = SystemClock.elapsedRealtimeNanos()
        val sourceLens = source.observation?.lens
        val currentLens = liveLens(sourceLens)
        val lensMatches = sourceLens != null && currentLens != null &&
            abs(sourceLens.fx - currentLens.fx) / sourceLens.fx.coerceAtLeast(1e-3) < 0.12
        val frameFresh = (now - source.capturedNs) in 0L..4_000_000_000L
        val ok = if (lensMatches && frameFresh) {
            try {
                applyOfflineBaseline(
                    source = source,
                    candidates = reordered,
                    tapUv = picked.seed,
                    capturedZoom = appliedZoom,
                )
            } catch (t: Throwable) {
                Log.w("LumiCamera", "Subject candidate switch failed", t)
                false
            }
        } else {
            false
        }
        if (ok) {
            lastCandidates = reordered
            val size = binding?.size
            if (size != null) {
                val ref = source.geometry.referenceSize
                val centerPreview = FrameMapping(source.geometry, size).referenceToPreview(
                    Point((picked.seed.x * ref.width).toFloat(), (picked.seed.y * ref.height).toFloat()),
                )
                focusOnPreviewPoint(centerPreview.x, centerPreview.y)
            }
            val cloudConfigured = requests.config.validationError(BuildConfig.DEBUG) == null
            if (cloudConfigured) {
                // Keep the newly switched instant guide active while refining in background if desired.
                onRecommendationStatus(null)
                onMessage("已切换主角：${picked.id}·${picked.label}")
            } else {
                onRecommendationStatus(null)
                onMessage("已切换主角：${picked.id}·${picked.label}")
            }
            render()
        } else {
            // Fallback to a fresh capture centered on the chosen subject.
            recommend(picked.seed, null, "正在切换至 ${picked.id}·${picked.label}…")
        }
    }

    fun applySuggestedZoom() {
        val targetZoom = run?.target?.suggestedZoom ?: return
        if (targetZoom in zoom.min..zoom.max) setZoom(targetZoom)
    }

    fun selectCloseupProposal(proposalId: String) {
        val proposal = latestCloseups.firstOrNull { it.id == proposalId } ?: return
        val sourceFrame = latestCloseupFrame ?: latest ?: return
        val target = RememberedComposition.closeup(sourceFrame, proposal.aimUv, proposal.targetZoom) ?: return
        cancelRecommendation()
        selection = null
        latestShift = null
        latestStepProgress = null
        trackerLostSinceNs = null
        subjectLostNotified = false
        observer?.apply { watchPerson = false; tracker = null; stepTracker = null }
        val targetZoom = proposal.targetZoom.coerceIn(zoom.min, zoom.max)
        onRecommendationStatus(null)
        startGuide(target, "${proposal.kind.label} · 对准框中心")
        if (abs(zoom.ratio - targetZoom) > 0.1f) {
            setZoom(targetZoom)
        }
        onMessage("已切至 ${proposal.chipLabel}，将白点对准绿环拍摄")
    }

    fun recommend() = recommend(null, null, null)

    private fun recommend(tapUv: Uv?, tapPreview: Point?, statusOverride: String? = null) {
        if (proactivityMode == ProactivityMode.QUIET) return
        if (binding == null || zoom.changing) return
        val now = SystemClock.elapsedRealtimeNanos()
        if (statusOverride == null) {
            proactiveTrigger.onManualOrCaptured(now, poses?.latestAt(now) ?: latest?.observation?.pose)
        }
        cancelRecommendation()
        run = null
        selection = null
        latestShift = null
        latestStepProgress = null
        stepSatisfiedSinceNs = null
        trackerLostSinceNs = null
        subjectLostNotified = false
        lastReadyState = false
        pendingTapPreview = tapPreview
        observer?.apply { watchPerson = false; tracker = null; stepTracker = null }
        render()
        val token = requests.begin(now, tapUv)
        observer?.pendingFrame?.await(token)
        onRecommendationStatus(statusOverride ?: if (tapUv != null) "已锁定点选区域，正在构图…" else "正在取景…")
        handler.postDelayed(timeout, (token.deadlineNs - now) / 1_000_000L)
    }

    /**
     * Launches an instant (< 15ms) on-device composition baseline so the user receives immediate
     * alignment-ring guidance even before the cloud VLM responds or while completely offline.
     */
    private fun applyOfflineBaseline(
        source: SceneFrame,
        candidates: List<SubjectCandidate>,
        tapUv: Uv?,
        capturedZoom: Float,
    ): Boolean {
        val obs = source.observation ?: return false
        val pixels = source.pixels ?: return false
        val zoomStops = if (lensFacing == CameraSelector.LENS_FACING_FRONT) emptyList() else zoom.keyRatios
        val advice = OnDeviceCompositionAdvisor.advise(
            frame = source,
            candidates = candidates,
            preset = presetSelection.preset,
            currentZoom = capturedZoom,
            zoomStops = zoomStops,
            tapUv = tapUv,
        ) ?: return false
        activeCandidateId = advice.candidateId ?: candidates.firstOrNull { it.userPicked }?.id ?: candidates.firstOrNull()?.id
        val instantOutline = SubjectOutline.instantBox(obs, advice.subject, pixels)
        val baseTarget = when (val decision = RememberedComposition.recommended(source, advice, instantOutline, capturedZoom)) {
            is PlanResult.Accepted -> decision.value
            is PlanResult.Rejected -> return false
        }
        val activePreset = presetSelection.preset
        val effectiveTarget = if (activePreset == CompositionPreset.AUTO) {
            baseTarget
        } else {
            baseTarget.withPreset(presetSelection, obs.pose, obs.lens, null)
        }
        observer?.tracker = instantOutline?.let { SubjectTracker.from(it, pixels) }
        latestShift = null
        trackerLostSinceNs = null
        subjectLostNotified = false
        val subjectName = advice.subject.name
        selection = Selection(subjectName, source.geometry, obs, instantOutline)
        val caption = if (effectiveTarget === baseTarget) {
            advice.caption
        } else {
            effectiveTarget.choice?.let { "$subjectName·${it.label}" } ?: advice.caption
        }
        startGuide(effectiveTarget, caption, subjectName)
        return true
    }

    private fun sendRecommendation(token: RequestToken, sample: RecommendationFrame) {
        val source = sample.scene
        val now = SystemClock.elapsedRealtimeNanos()
        if (requests.active != token || now >= token.deadlineNs) {
            sample.close()
            return
        }
        if (now - source.capturedNs !in 0..RotationGuidance.FRESH_NS) {
            sample.close()
            observer?.pendingFrame?.await(token)
            return
        }
        lastCandidateFrame = source
        lastCandidates = sample.candidates
        val capturedZoom = appliedZoom
        val hasBaseline = try {
            applyOfflineBaseline(source, sample.candidates, sample.tapUv, capturedZoom)
        } catch (t: Throwable) {
            Log.w("LumiCamera", "Offline baseline failed; continuing safely", t)
            false
        }
        LumiTelemetry.recordAiTriggered(hasBaseline)
        val cloudConfigured = token.config.validationError(BuildConfig.DEBUG) == null
        if (!cloudConfigured) {
            sample.close()
            requests.finish(token, SystemClock.elapsedRealtimeNanos())
            handler.removeCallbacks(timeout)
            call = null
            requestGeometry = null
            pendingCandidates = emptyList()
            pendingCandidateGeometry = null
            pendingTapPreview = null
            if (hasBaseline) {
                onRecommendationStatus(null)
                onMessage("端侧离线构图已就绪（配置云端模型可开启高级导演）")
            } else {
                onRecommendationStatus("当前画面未识别到明确主体，请调整角度后重试。")
            }
            render()
            return
        }
        val task = VisionChat(token.config, token.deadlineNs)
        call = task
        requestGeometry = source.geometry
        pendingCandidates = sample.candidates
        pendingCandidateGeometry = source.geometry
        render()
        val capturedZoomStops = if (lensFacing == CameraSelector.LENS_FACING_FRONT) emptyList() else zoom.keyRatios
        val capturedFront = lensFacing == CameraSelector.LENS_FACING_FRONT
        val capturedPreset = presetSelection.preset
        val candidates = sample.candidates
        val userTapped = sample.tapUv != null
        val isPortraitContext = candidates.any { it.person } || source.faces.isNotEmpty()
        val preferencePrior = aestheticPrefs.read().promptPrior(isPortrait = isPortraitContext)
        val sessionMemoryHint = sessionMemory.promptSummary(System.currentTimeMillis())
        val telemetrySummary = currentTelemetry(source).promptSummary(exposureController.capabilities)
        val requestExposureAdvice = exposureController.exposureMode != ExposureControlMode.AUTO
        val requestFilterAdvice = filterController.shouldRequestAiFilterAdvice
        val capturedFilterPreset = filterController.manualPresetForPrompt
        val capturedRefRecipe = referenceController.currentRecipe
        val capturedRefJpeg = referenceController.compareJpeg
        onRecommendationStatus(
            when {
                hasBaseline && capturedRefJpeg != null -> "端侧已就绪 · 云端对照参考图精修中…"
                hasBaseline -> "端侧已就绪 · 云端精修中…"
                capturedRefJpeg != null && userTapped -> "正在对照参考图分析所选人物与超越方案…"
                capturedRefJpeg != null -> "正在对照参考图生成复刻与超越建议…"
                userTapped -> "正在围绕所选主体构图…"
                candidates.isNotEmpty() -> "已识别 ${candidates.size} 个候选主体，正在构图…"
                else -> "正在推荐构图…"
            }
        )
        observer?.let { analyzer ->
            runCatching {
                worker.execute {
                    try {
                        analyzer.prepareSelection()
                    } catch (t: Throwable) {
                        Log.w("LumiCamera", "Subject model warmup unavailable", t)
                    }
                }
            }
        }
        val dispatched = runCatching {
            network.execute {
                var sentNs: Long? = null
                var sentJpeg: ByteArray? = null
                val result = try {
                    val jpeg = sample.use { task.remainingMs(); it.jpeg() }
                    if (BuildConfig.DEBUG) sentJpeg = jpeg
                    sentNs = SystemClock.elapsedRealtimeNanos()
                    Result.success(
                        task.send(
                            jpeg, capturedPreset, candidates, capturedZoomStops, capturedZoom,
                            preferencePrior, telemetrySummary, requestExposureAdvice,
                            capturedRefRecipe, capturedRefJpeg,
                            requestFilterAdvice, capturedFilterPreset,
                            sessionMemoryHint,
                        )
                    )
                } catch (t: Throwable) {
                    Log.w("LumiCamera", "Cloud composition request failed", t)
                    Result.failure(if (t is Exception) t else RuntimeException(t))
                }
                val times = RequestTimes(token.config, token.startedNs, sentNs ?: now, SystemClock.elapsedRealtimeNanos())
                main.execute select@{
                    if (requests.active != token) return@select
                    call = null
                    if (sentNs != null) {
                        onConnection(result.fold(ConnectionResult::fromReply) {
                            (it as? ModelFailure)?.kind ?: ConnectionResult.UNREACHABLE
                        })
                    }
                    val analyzer = observer
                    val reply = result.getOrNull()
                    val subject = reply?.subject
                    if (analyzer == null || subject == null) {
                        finishRecommendation(token, source, result, times, null, sentJpeg, capturedFront, capturedZoom, candidates.size, userTapped)
                    } else {
                        val queued = runCatching {
                            worker.execute {
                                val attempt = try {
                                    analyzer.selectDiagnosed(source, subject, allowBoxFallback = reply.candidateId != null)
                                } catch (t: Throwable) {
                                    Log.w("LumiCamera", "Subject segmentation unavailable", t)
                                    OutlineAttempt(null, "SEGMENTER_ERROR")
                                }
                                main.execute {
                                    finishRecommendation(token, source, result, times, attempt, sentJpeg, capturedFront, capturedZoom, candidates.size, userTapped)
                                }
                            }
                        }.isSuccess
                        if (!queued) {
                            finishRecommendation(token, source, result, times, OutlineAttempt(null, "SEGMENTER_EXECUTOR_CLOSED"), sentJpeg, capturedFront, capturedZoom, candidates.size, userTapped)
                        }
                    }
                }
            }
        }.isSuccess
        if (!dispatched) {
            sample.close()
        }
    }

    private fun finishRecommendation(token: RequestToken, source: SceneFrame,
        result: Result<ModelReply>, times: RequestTimes, attempt: OutlineAttempt?,
        sentJpeg: ByteArray?, capturedFront: Boolean, capturedZoom: Float,
        candidateCount: Int, userTapped: Boolean) {
        val completion = requests.finish(token, SystemClock.elapsedRealtimeNanos())
        if (completion == RecommendationRequests.Completion.OBSOLETE) return
        handler.removeCallbacks(timeout)
        call = null
        requestGeometry = null
        pendingCandidates = emptyList()
        pendingCandidateGeometry = null
        pendingTapPreview = null
        val hadOfflineBaseline = run?.target?.isOfflineBaseline == true
        if (completion == RecommendationRequests.Completion.EXPIRED) {
            LumiTelemetry.recordCloudOutcome(succeeded = false)
            saveDiagnostic("EXPIRED", times, SystemClock.elapsedRealtimeNanos(), sentJpeg, capturedFront, capturedZoom, source.observation, result.getOrNull(), result.exceptionOrNull(), attempt, candidateCount, userTapped)
            showCompositionTimeout(hadOfflineBaseline)
            return
        }
        val reply = result.getOrElse {
            val decided = SystemClock.elapsedRealtimeNanos()
            LumiTelemetry.recordCloudOutcome(succeeded = false)
            recordDecision("REQUEST_FAILED", times, decided)
            saveDiagnostic("REQUEST_FAILED", times, decided, sentJpeg, capturedFront, capturedZoom, source.observation, null, it, attempt, candidateCount, userTapped)
            if (hadOfflineBaseline) {
                onRecommendationStatus(null)
                val message = when {
                    it is ModelFailure && it.kind != ConnectionResult.UNREACHABLE -> it.notice
                    else -> "网络不可用，已保持端侧离线构图引导"
                }
                onMessage(message)
            } else {
                onRecommendationStatus(when (it) {
                    is ModelFailure -> it.notice
                    is SocketTimeoutException -> VisionChat.TIMEOUT_NOTICE
                    else -> "推荐请求失败，请检查连接后重试。"
                })
            }
            render()
            return
        }
        fun reject(problem: PlanProblem) {
            val decided = SystemClock.elapsedRealtimeNanos()
            recordDecision(problem.name, times, decided)
            saveDiagnostic(problem.name, times, decided, sentJpeg, capturedFront, capturedZoom, source.observation, reply, null, attempt, candidateCount, userTapped)
            if (hadOfflineBaseline) {
                onRecommendationStatus(null)
            } else {
                observer?.watchPerson = false
                view.removeCallbacks(drawDirection)
                if (attempt?.outline != null) view.postOnAnimation(drawDirection)
                onRecommendationStatus(problem.notice)
            }
            render()
        }
        val outline = attempt?.outline
        val plan = when (val decision = reply.decision) {
            is PlanResult.Accepted -> decision.value
            is PlanResult.Rejected -> return reject(decision.problem)
        }
        if (plan.candidateId != null) {
            activeCandidateId = plan.candidateId
        }
        val baseTarget = when (val decision = RememberedComposition.recommended(source, plan, outline, capturedZoom)) {
            is PlanResult.Accepted -> decision.value
            is PlanResult.Rejected -> return reject(decision.problem)
        }
        // Apply AI filter suggestion before installing tracker/selection/exposure so any needed
        // PreviewFilterEffect bind runs before we populate the new guidance session.
        plan.filterSuggestion?.let { aiFilter ->
            filterController.applyAiSuggestion(aiFilter, currentTelemetry(), previewFilterEffect)
            syncFilterPreviewBinding()
        }
        val subjectTracker = if (outline != null && source.pixels != null) SubjectTracker.from(outline, source.pixels) else null
        latestShift = null
        trackerLostSinceNs = null
        subjectLostNotified = false
        observer?.tracker = subjectTracker
        selection = Selection(token.config.safeText(reply.name), source.geometry, source.observation, outline)
        val stepDir = plan.stepDirection
        if (stepDir != null && outline != null && source.pixels != null) {
            observer?.stepTracker = ParallaxStepTracker.from(stepDir, outline, source.pixels)
            latestStepProgress = StepProgress(stepDir, 0f, satisfied = false)
        } else {
            observer?.stepTracker = null
            latestStepProgress = null
        }
        if (exposureController.onAiExposureReceived(plan.exposureSuggestion, proactivityMode)) {
            applyExposureToHardware()
        }
        publishExposureState()
        // Automatically lock AF/AE focus and metering onto the chosen subject.
        val size = binding?.size
        if (outline != null && size != null) {
            val b = outline.bounds
            val ref = source.geometry.referenceSize
            val centerPreview = FrameMapping(source.geometry, size).referenceToPreview(
                Point(((b.left + b.right) * 0.5 * ref.width).toFloat(), ((b.top + b.bottom) * 0.5 * ref.height).toFloat())
            )
            focusOnPreviewPoint(centerPreview.x, centerPreview.y)
        }
        val activePreset = presetSelection.preset
        if (activePreset == CompositionPreset.RULE_OF_THIRDS &&
            (plan.choice == CompositionChoice.LEFT_THIRD || plan.choice == CompositionChoice.RIGHT_THIRD)) {
            presetSelection = presetSelection.copy(thirdChoice = plan.choice)
            onPreset(presetSelection)
        }
        val effectiveTarget = if (activePreset == CompositionPreset.AUTO) {
            baseTarget
        } else {
            val matchesPreset = when (activePreset) {
                CompositionPreset.AUTO -> true
                CompositionPreset.RULE_OF_THIRDS -> plan.choice == CompositionChoice.LEFT_THIRD || plan.choice == CompositionChoice.RIGHT_THIRD
                CompositionPreset.SYMMETRY -> plan.choice == CompositionChoice.CENTER || plan.choice == CompositionChoice.LEADING_FRAME || plan.choice == CompositionChoice.KEEP
                CompositionPreset.SCENIC_SPACE -> plan.choice == CompositionChoice.SCENIC_PORTRAIT || plan.choice == CompositionChoice.LOWER_THIRD || plan.choice == CompositionChoice.KEEP
                CompositionPreset.LOW_ANGLE -> plan.choice == CompositionChoice.LOW_ANGLE_TALL || plan.choice == CompositionChoice.KEEP
                CompositionPreset.DIAGONAL -> plan.choice == CompositionChoice.DIAGONAL || plan.choice == CompositionChoice.KEEP
                CompositionPreset.CLOSEUP -> plan.choice == CompositionChoice.TIGHT_TOP || plan.choice == CompositionChoice.KEEP
            }
            if (matchesPreset) baseTarget else {
                val poseNow = poses?.latestAt(SystemClock.elapsedRealtimeNanos()) ?: baseTarget.backgroundSource.pose
                val lensNow = liveLens(baseTarget.observation.lens) ?: baseTarget.observation.lens
                baseTarget.withPreset(presetSelection, poseNow, lensNow, null)
            }
        }
        val decided = SystemClock.elapsedRealtimeNanos()
        LumiTelemetry.recordCloudOutcome(
            succeeded = true,
            latencyMs = (times.replied - times.sent).coerceAtLeast(0L) / 1_000_000L,
        )
        recordDecision("ACCEPTED", times, decided)
        saveDiagnostic("ACCEPTED", times, decided, sentJpeg, capturedFront, capturedZoom, source.observation, reply, null, attempt, candidateCount, userTapped)
        if (BuildConfig.DEBUG) Log.i("LumiRecommendation", token.config.safeText("aimPoint=(${plan.aimPoint.x},${plan.aimPoint.y}) " +
            "confidence=${plan.confidence} alreadyGood=${plan.alreadyGood} zoom=${plan.suggestedZoom} candidate=${plan.candidateId} reason=" + plan.reason))
        onRecommendationStatus(null)
        val safeName = token.config.safeText(reply.name)
        val caption = if (effectiveTarget === baseTarget) token.config.safeText(plan.caption)
            else effectiveTarget.choice?.let { "$safeName·${it.label}" } ?: token.config.safeText(plan.caption)
        startGuide(effectiveTarget, caption, safeName, refining = hadOfflineBaseline) {
            recordDecision("ACCEPTED", times, decided, SystemClock.elapsedRealtimeNanos())
        }
    }

    private fun saveDiagnostic(outcome: String, times: RequestTimes, decided: Long, jpeg: ByteArray?,
        front: Boolean, zoomRatio: Float, sourceObservation: Observation?, reply: ModelReply?,
        failure: Throwable?, attempt: OutlineAttempt?, candidateCount: Int = 0, userTapped: Boolean = false) {
        if (!BuildConfig.DEBUG) return
        val input = DiagnosticInput(
            config = times.config,
            jpeg = jpeg,
            outcome = outcome,
            frontCamera = front,
            zoomRatio = zoomRatio,
            prepareMs = (times.sent - times.tap) / 1_000_000,
            modelMs = (times.replied - times.sent) / 1_000_000,
            verifyMs = (decided - times.replied) / 1_000_000,
            sourceObservation = sourceObservation,
            reply = reply,
            failure = failure,
            outlineAttempt = attempt,
            candidateCount = candidateCount,
            userTapped = userTapped,
        )
        network.execute { CompositionDiagnostic.save(context, input) }
    }

    private data class RequestTimes(val config: ModelConfig, val tap: Long, val sent: Long, val replied: Long)

    private fun recordDecision(outcome: String, times: RequestTimes, decided: Long, firstRing: Long? = null) {
        if (!BuildConfig.DEBUG) return
        fun ms(ns: Long) = ns / 1_000_000
        val details = "${System.currentTimeMillis()} outcome=$outcome prepareMs=${ms(times.sent-times.tap)} " +
            "modelMs=${ms(times.replied-times.sent)} verifyMs=${ms(decided-times.replied)}" +
            (firstRing?.let { " firstRingMs=${ms(it-times.tap)}" } ?: "")
        val summary = times.config.recordText(details, BuildConfig.DEBUG)
        Log.i("LumiRecommendation", summary)
        val history = context.getSharedPreferences("recommendation_outcomes", Context.MODE_PRIVATE)
        history.edit {
            if (firstRing == null) putString("previous", history.getString("latest", null))
            putString("latest", summary)
        }
    }

    // The same deadline covers frame preparation, remote advice and local outline verification.
    private fun showCompositionTimeout(keepingGuide: Boolean, missingFrame: Boolean = false) {
        if (keepingGuide) {
            onRecommendationStatus(null)
            onMessage("AI 构图超时，继续使用端侧引导")
        } else {
            onRecommendationStatus(if (missingFrame) "取景超时，未取得同步的画面和手机姿态。" else "AI 构图超时，请重试。")
        }
        render()
    }

    private fun cancelRecommendation() {
        requests.cancel()
        observer?.pendingFrame?.await(null)
        handler.removeCallbacks(timeout)
        call?.cancel(network)
        call = null
        requestGeometry = null
        pendingCandidates = emptyList()
        pendingCandidateGeometry = null
        pendingTapPreview = null
    }

    fun scaleZoom(factor: Float) = setZoom(zoom.ratio * factor)

    fun setZoom(requested: Float) {
        val camera = camera ?: return
        if (!requested.isFinite()) return
        val ratio = requested.coerceIn(zoom.min, zoom.max)
        if (ratio == zoom.ratio) return
        val generation = ++zoomGeneration
        desiredZoom = ratio
        zoom = zoom.copy(ratio = ratio, changing = true)
        onZoom(zoom)
        if (requests.active != null) {
            cancelRecommendation()
            onRecommendationStatus(null)
        }
        observer?.expectedZoom = ratio
        render()
        val operation = camera.cameraControl.setZoomRatio(ratio)
        operation.addListener({
            if (generation != zoomGeneration) return@addListener
            try {
                operation.get()
                appliedZoom = ratio
            } catch (_: java.util.concurrent.CancellationException) {
                desiredZoom = appliedZoom
                observer?.expectedZoom = appliedZoom
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                desiredZoom = appliedZoom
                observer?.expectedZoom = appliedZoom
            } catch (_: java.util.concurrent.ExecutionException) {
                desiredZoom = appliedZoom
                observer?.expectedZoom = appliedZoom
                onMessage("相机未能切换倍率")
            }
            zoomSinceNs = SystemClock.elapsedRealtimeNanos()
            zoomSettleUntilNs = zoomSinceNs + ZOOM_SETTLE_NS
            trackerLostSinceNs = null
            logZoomFrame = true
            zoom = zoom.copy(ratio = appliedZoom, changing = false)
            onZoom(zoom)
            render()
        }, main)
    }

    fun automaticShot(portraitGuideId: Long?, feedback: () -> Unit, submitted: () -> Unit): (() -> Unit)? {
        val guide = run ?: return null
        if (portraitGuideId != (if (guide.portrait != null) guideSerial else null)) return null
        fun ready() = !disposed && guide === run && lastReadyState &&
            (guide.portrait == null || (trackerLostSinceNs == null && guide.portrait.ready(SystemClock.elapsedRealtimeNanos())))
        if (!ready()) return null
        return {
            render()
            if (ready()) save(feedback, submitted)
        }
    }

    fun save() = save(null)

    private fun save(autoFeedback: (() -> Unit)?, submitted: (() -> Unit)? = null) {
        if (zoom.changing) return
        val photo = capture ?: return
        val now = SystemClock.elapsedRealtimeNanos()
        val capturePose = poses?.latestAt(now) ?: latest?.observation?.pose
        val captureLens = liveLens(run?.target?.observation?.lens ?: latest?.observation?.lens)
        val captureBounds = (if (run != null && capturePose != null && captureLens != null) {
            run?.target?.liveSubjectBounds(capturePose, captureLens, latestShift)
        } else null)
            ?: selection?.outline?.bounds
            ?: latest?.box
        val captureRoll = capturePose?.horizonRollDeg()
        val captureReady = lastReadyState
        val captureReason = run?.reason ?: selection?.name
        val captureCue = run?.target?.directorCue
        val captureChoice = run?.target?.choice
        val captureSubjectName = run?.subjectName ?: selection?.name
        val captureZoom = zoom.ratio
        val captureLuma = latest?.meanLuma
        val captureClutter = latest?.backgroundClutter
        val captureFaceBox = latest?.faces?.maxByOrNull { (it.right - it.left) * (it.bottom - it.top) }
        val captureLightTag = latest?.lumaStats?.lightGuidance?.position?.name
        val captureSubjectVsBgDiff = latest?.lumaStats?.subjectVsBgDiff
        val captureHighlightClip = latest?.lumaStats?.highlightClipPct
        val captureShadowClip = latest?.lumaStats?.shadowClipPct
        val captureIsPortrait = captureFaceBox != null || run?.target?.outline?.person == true
        val captureFilterId = filterController.state.resolvedPreset.id
        val capturePoseCue = run?.target?.referenceGuidance?.poseCue
        val captureUnresolvedStep = run?.target?.stepDirection != null && latestStepProgress?.satisfied != true
        val activeGrade = filterController.activeGrade
        val activeAspect = aspectRatio
        val frontMirror = lensFacing == CameraSelector.LENS_FACING_FRONT
        val captureRotation = deviceSurfaceRotation
        val captureGuide = run
        val portrait = captureGuide?.portrait?.takeIf { autoFeedback != null }?.let {
            val relativeRotation = (captureRotation - (binding?.rotation ?: 0) + 4) % 4
            val group = captureGuide.target.backgroundSource.subject?.id == RememberedComposition.GROUP_FACE_ID
            it.reference(now, latest?.pixels, relativeRotation, group) ?: return
        }
        val autoCheck = if (autoFeedback != null) {
            val objectReference = if (portrait == null && captureGuide?.target?.outline?.person == false &&
                captureBounds != null) {
                latest?.takeIf { now - it.capturedNs in 0..RotationGuidance.FRESH_NS }?.pixels?.let {
                    PortraitReference.sample(captureBounds, it, (captureRotation - (binding?.rotation ?: 0) + 4) % 4)
                }
            } else null
            AutoCaptureCheck(portrait, objectReference)
        } else null
        captureGuide?.latestCaptureNs = now
        fun explainRejection() {
            // A later manual shot or a new composition supersedes this automatic attempt.
            if (disposed || captureGuide == null || run !== captureGuide ||
                captureGuide.latestCaptureNs != now || captureGuide.explainedRejection) return
            captureGuide.explainedRejection = true
            onMessage("画面变化较大，这次自动拍摄未保存")
        }
        photo.targetRotation = captureRotation
        photo.flashMode = if (hasFlashUnit) flashOption.toImageCaptureFlashMode() else ImageCapture.FLASH_MODE_OFF

        val shutterStartedMs = SystemClock.elapsedRealtime()
        fun finishSaved(uri: Uri?, filterSaveMs: Long? = null) {
            if (disposed) return
            autoFeedback?.invoke()
            val shutterElapsedMs = (SystemClock.elapsedRealtime() - shutterStartedMs).coerceAtLeast(0L)
            LumiTelemetry.recordCapture(
                wasReady = captureReady,
                shutterLatencyMs = shutterElapsedMs,
                filterSaveMs = filterSaveMs,
            )
            proactiveTrigger.onManualOrCaptured(SystemClock.elapsedRealtimeNanos(), capturePose)
            aestheticPrefs.recordComposition(
                choice = captureChoice,
                zoomRatio = captureZoom,
                isPortrait = captureIsPortrait,
                filterId = captureFilterId,
                photoKey = uri?.toString(),
            )
            if (uri != null) {
                val review = PostShotRecrop.buildReview(
                    photoUri = uri,
                    subjectBounds = captureBounds,
                    rollDeg = captureRoll,
                    wasReady = captureReady,
                    reason = captureReason,
                    directorCue = captureCue,
                    meanLuma = captureLuma,
                    zoomRatio = captureZoom,
                    backgroundClutter = captureClutter,
                    unresolvedStep = captureUnresolvedStep,
                    faceBox = captureFaceBox,
                    surfaceRotation = captureRotation,
                    aspectRatio = activeAspect,
                    subjectVsBgDiff = captureSubjectVsBgDiff,
                    highlightClipPct = captureHighlightClip,
                    shadowClipPct = captureShadowClip,
                )
                sessionMemory.record(
                    SessionShotRecord(
                        capturedAtMs = System.currentTimeMillis(),
                        subjectName = captureSubjectName,
                        choice = captureChoice,
                        zoomRatio = captureZoom,
                        wasReady = captureReady,
                        rollDeg = captureRoll,
                        lightTag = captureLightTag,
                        tipGiven = captureCue?.tip,
                        poseCue = capturePoseCue,
                    ),
                )
                onCaptured(review)
            } else {
                onMessage("照片已保存到系统相册。")
            }
        }

        if (!activeGrade.isIdentity || activeAspect == CaptureAspectRatio.RATIO_1_1) {
            if (inFlightFilteredCaptures + capturePipeline.pendingCount >= 4) {
                onMessage("正在处理前几张照片，请稍候…")
                return
            }
            inFlightFilteredCaptures++
            submitted?.invoke()
            photo.takePicture(main, object : ImageCapture.OnImageCapturedCallback() {
                override fun onCaptureSuccess(image: ImageProxy) {
                    inFlightFilteredCaptures = (inFlightFilteredCaptures - 1).coerceAtLeast(0)
                    val rotationDeg = image.imageInfo.rotationDegrees
                    val bytes = try {
                        val buffer = image.planes[0].buffer
                        ByteArray(buffer.remaining()).also { buffer.get(it) }
                    } finally {
                        image.close()
                    }
                    var rejected = false
                    val accepted = capturePipeline.submit(
                        work = {
                            val filterStartMs = SystemClock.elapsedRealtime()
                            val saved = PhotoFilterRenderer.saveFilteredJpeg(
                                context = context,
                                jpegBytes = bytes,
                                grade = activeGrade,
                                mirrorHorizontal = frontMirror,
                                fallbackRotationDegrees = rotationDeg,
                                aspectRatio = activeAspect,
                                acceptFrame = autoCheck?.let { check ->
                                    { bitmap -> check.accepts(bitmap).also { rejected = !it } }
                                },
                            )
                            saved to (SystemClock.elapsedRealtime() - filterStartMs).coerceAtLeast(0L)
                        },
                        onComplete = { outcome ->
                            val savedUri = outcome?.first
                            val filterMs = outcome?.second
                            if (savedUri != null) {
                                finishSaved(savedUri, filterSaveMs = filterMs)
                            } else if (rejected) {
                                explainRejection()
                            } else if (!disposed) {
                                onMessage("保存失败，请检查相册权限和存储空间。")
                            }
                        },
                    )
                    if (!accepted && !disposed) {
                        onMessage("正在处理前几张照片，请稍候…")
                    }
                }

                override fun onError(exception: ImageCaptureException) {
                    inFlightFilteredCaptures = (inFlightFilteredCaptures - 1).coerceAtLeast(0)
                    Log.w("LumiCamera", "Filtered capture failed", exception)
                    if (!disposed) onMessage("保存失败，请检查相册权限和存储空间。")
                }
            })
            return
        }

        val displayName = "Lumi_${System.currentTimeMillis()}.jpg"
        val values = ContentValues().apply {
            put(MediaStore.Images.Media.DISPLAY_NAME, displayName)
            put(MediaStore.Images.Media.MIME_TYPE, "image/jpeg")
            if (Build.VERSION.SDK_INT >= 29) {
                put(MediaStore.Images.Media.RELATIVE_PATH, Environment.DIRECTORY_PICTURES + "/Lumi")
            } else {
                @Suppress("DEPRECATION")
                val dir = java.io.File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_PICTURES), "Lumi")
                runCatching { dir.mkdirs() }
                @Suppress("DEPRECATION")
                put(MediaStore.Images.Media.DATA, java.io.File(dir, displayName).absolutePath)
            }
        }
        val metadata = ImageCapture.Metadata().apply {
            isReversedHorizontal = frontMirror
        }
        submitted?.invoke()
        if (autoCheck != null) {
            autoCheck.captureJpeg(context.applicationContext, photo, metadata, values, main, capturePipeline) { outcome ->
                val uri = outcome.getOrNull()
                if (uri != null) finishSaved(uri)
                else if (outcome.isSuccess) explainRejection()
                outcome.exceptionOrNull()?.let {
                    Log.w("LumiCamera", "Automatic capture failed", it)
                    if (!disposed) onMessage("保存失败，请检查相册权限和存储空间。")
                }
            }
            return
        }
        val output = ImageCapture.OutputFileOptions.Builder(context.contentResolver,
            MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values)
            .setMetadata(metadata)
            .build()
        photo.takePicture(output, main, object : ImageCapture.OnImageSavedCallback {
            override fun onImageSaved(result: ImageCapture.OutputFileResults) {
                finishSaved(result.savedUri)
            }
            override fun onError(exception: ImageCaptureException) {
                Log.w("LumiCamera", "Save failed", exception)
                if (!disposed) onMessage("保存失败，请检查相册权限和存储空间。")
            }
        })
    }

    private fun releaseBinding() {
        zoomObserver?.let { camera?.cameraInfo?.zoomState?.removeObserver(it) }
        zoomObserver = null
        if (torchEnabled) {
            runCatching { camera?.cameraControl?.enableTorch(false) }
            torchEnabled = false
        }
        zoomGeneration++
        zoomSinceNs = 0L
        logZoomFrame = true
        camera = null
        hasFlashUnit = false
        exposureController.clearTransientAiState()
        zoom = ViewfinderZoom()
        onZoom(zoom)
        view.removeCallbacks(drawDirection)
        frames.reset()
        cancelRecommendation()
        onRecommendationStatus(null)
        latest = null
        latestLens = null
        latestLensZoom = 1f
        latestShift = null
        latestStepProgress = null
        stepSatisfiedSinceNs = null
        lightStabilizer.reset()
        trackerLostSinceNs = null
        subjectLostNotified = false
        lastReadyState = false
        proactiveTrigger.reset()
        run = null
        selection = null
        lastCandidateFrame = null
        lastCandidates = emptyList()
        activeCandidateId = null
        poses?.close()
        poses = null
        lightSensor?.close()
        lightSensor = null
        handler.removeCallbacks(expire)
        handler.removeCallbacks(clearPendingTap)
        handler.removeCallbacks(previewWatchdog)
        receivedFrameSinceBind = false
        uses.filterIsInstance<ImageAnalysis>().forEach { it.clearAnalyzer() }
        if (uses.isNotEmpty()) provider?.unbind(*uses)
        readings.reset()
        previewFilterEffect?.release()
        previewFilterEffect = null
        observer?.let { activeObserver ->
            runCatching { worker.execute(activeObserver::close) }
                .onFailure { runCatching { activeObserver.close() } }
        }
        observer = null
        uses = emptyArray()
        binding = null
        capture = null
        onBound(false)
        onFrame(Viewfinder())
    }

    fun dispose() {
        disposed = true
        referenceController.dispose()
        owner.lifecycle.removeObserver(this)
        view.removeOnLayoutChangeListener(layout)
        displays.unregisterDisplayListener(this)
        releaseBinding()
        capturePipeline.close()
        worker.shutdown()
        network.shutdown()
    }

    companion object {
        private const val SUBJECT_LOST_NS = 450_000_000L
        private const val ZOOM_SETTLE_NS = 260_000_000L
        private const val STEP_SATISFIED_DISPLAY_NS = 1_200_000_000L
        private const val PREVIEW_WATCHDOG_MS = 2_500L
    }
}
