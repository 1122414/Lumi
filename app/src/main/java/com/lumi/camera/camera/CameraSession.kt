package com.lumi.camera.camera

import com.lumi.camera.shotplan.previewPoseAnchors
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
import com.lumi.camera.filter.PresentedFilterFrame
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
import com.lumi.camera.guidance.Pose
import com.lumi.camera.guidance.ParallaxStepTracker
import com.lumi.camera.guidance.PoseGuide
import com.lumi.camera.guidance.PoseGuidance
import com.lumi.camera.guidance.RotationGuidance
import com.lumi.camera.guidance.RotationProjection
import com.lumi.camera.guidance.StepProgress
import com.lumi.camera.vision.TrackingSubject
import com.lumi.camera.vision.reanchorShift
import com.lumi.camera.vision.CaptureAxes
import com.lumi.camera.guidance.Uv
import com.lumi.camera.observability.DebugSampleStore
import com.lumi.camera.observability.LumiTelemetry
import com.lumi.camera.shotplan.AestheticPreferenceStore
import com.lumi.camera.shotplan.AiExposureSuggestion
import com.lumi.camera.shotplan.AiPoseOption
import com.lumi.camera.shotplan.AiPosePlan
import com.lumi.camera.shotplan.CompositionChoice
import com.lumi.camera.shotplan.CompositionDiagnostic
import com.lumi.camera.shotplan.CompositionPreset
import com.lumi.camera.shotplan.ConnectionResult
import com.lumi.camera.shotplan.DiagnosticInput
import com.lumi.camera.shotplan.DirectorCategory
import com.lumi.camera.shotplan.DirectorCue
import com.lumi.camera.shotplan.ModelConfig
import com.lumi.camera.shotplan.ModelFailure
import com.lumi.camera.shotplan.PhotoSceneKind
import com.lumi.camera.shotplan.ShotScale
import com.lumi.camera.shotplan.PortraitViewpoint
import com.lumi.camera.shotplan.PortraitReview
import com.lumi.camera.shotplan.FramingGeometry
import com.lumi.camera.shotplan.closeupFallback
import com.lumi.camera.shotplan.ModelReply
import com.lumi.camera.shotplan.OnDeviceCompositionAdvisor
import com.lumi.camera.shotplan.PhotoCritique
import com.lumi.camera.shotplan.PhotoCritiqueProtocol
import com.lumi.camera.shotplan.PlanProblem
import com.lumi.camera.shotplan.PlanResult
import com.lumi.camera.shotplan.PoseScene
import com.lumi.camera.filter.FaceLightKey
import com.lumi.camera.filter.FaceContrastMemory
import com.lumi.camera.shotplan.PoseSelection
import com.lumi.camera.shotplan.PoseSceneRequest
import com.lumi.camera.shotplan.PoseSilhouette
import com.lumi.camera.shotplan.PoseFaceAnchor
import com.lumi.camera.shotplan.lockedPoseAnchors
import com.lumi.camera.shotplan.PoseSubjectGroup
import com.lumi.camera.shotplan.PresetSelection
import com.lumi.camera.shotplan.ProactiveTrigger
import com.lumi.camera.shotplan.ShotOrder
import com.lumi.camera.LumiApplication
import com.lumi.camera.shotplan.SessionShotMemory
import com.lumi.camera.shotplan.SessionShotRecord
import com.lumi.camera.shotplan.ProactivityMode
import com.lumi.camera.shotplan.RecommendationRequests
import com.lumi.camera.shotplan.ReferenceGuidance
import com.lumi.camera.shotplan.ReferenceImageLoader
import com.lumi.camera.shotplan.RememberedComposition
import com.lumi.camera.shotplan.RequestToken
import com.lumi.camera.shotplan.SubjectCandidate
import com.lumi.camera.shotplan.CandidateSelection
import com.lumi.camera.shotplan.SubjectCandidates
import com.lumi.camera.shotplan.VisionChat
import com.lumi.camera.ui.ExposureUiState
import com.lumi.camera.ui.ReferenceUiState
import com.lumi.camera.vision.CloseupFraming
import com.lumi.camera.vision.CloseupProposal
import com.lumi.camera.vision.CompositionAnalyzer
import com.lumi.camera.vision.FaceBox
import com.lumi.camera.vision.HeadLine
import com.lumi.camera.vision.LightGuidance
import com.lumi.camera.vision.LightGuidanceStabilizer
import com.lumi.camera.vision.OutlineAttempt
import com.lumi.camera.vision.PostShotRecrop
import com.lumi.camera.vision.PostShotReview
import com.lumi.camera.vision.RecommendationFrame
import com.lumi.camera.vision.SubjectOutline
import com.lumi.camera.vision.SubjectTracker
import com.lumi.camera.vision.PressMotion
import com.lumi.camera.vision.SceneFrame
import com.lumi.camera.vision.ShotViewport
import com.lumi.camera.vision.TrackedFace
import com.lumi.camera.vision.TapMetering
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
    val counts = candidates.groupingBy { it.displayLabel }.eachCount()
    // The picker reads like the preview. Candidate IDs still refer to the original detection.
    val ordered = candidates.sortedWith(compareBy({ it.isGroup }, { it.seed.x }, { it.seed.y }))
    val chips = ordered.map { c ->
        val display = if (c.isGroup && (counts[c.displayLabel] ?: 0) > 1) {
            "${c.members.size}人合照"
        } else if ((counts[c.displayLabel] ?: 0) > 1) {
            val side = when {
                c.seed.x < 0.38 -> "左"
                c.seed.x > 0.62 -> "右"
                else -> "中"
            }
            "$side·${c.displayLabel}"
        } else {
            c.displayLabel
        }
        SubjectChoiceChip(
            id = c.id,
            label = display,
            selected = c.id == activeCandidateId,
        )
    }
    return chips.mapIndexed { index, chip ->
        if (chips.count { it.label == chip.label } == 1) chip else {
            val ordinal = (0..index).count { chips[it].label == chip.label }
            chip.copy(label = "${chip.label} $ordinal")
        }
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
    val visible = if (displayOnly && displayFace != null) listOf(displayFace) else faces
    return !lost && bounds != null && visible.any {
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

// A missing analysis result can briefly keep the projection steady. A new
// observation without the locked face invalidates it immediately.
internal fun TrackedShift.bridgeMissingObservation(observation: Observation?, nowNs: Long) =
    observation == null && confirmed && faceConfirmed && nowNs - timeNs in 0..RotationGuidance.FRESH_NS

// Only the exact face sample that confirmed the current lock may bridge a missing
// observation. A new measurement, including an empty face list, ends that bridge.
internal fun SceneFrame.confirmedFaceBeforeGap(
    previous: SceneFrame?, shift: TrackedShift?, generation: Long?, nowNs: Long,
): SceneFrame? {
    if (sampledFaces || shift == null || !shift.bridgeMissingObservation(observation, nowNs)) return null
    return previous?.takeIf {
        it.sampledFaces && it.observation?.timeNs == shift.timeNs && it.capturedNs == shift.timeNs &&
            it.capturedNs <= capturedNs &&
            it.subjectGeneration == generation && subjectGeneration == generation &&
            it.geometry == geometry && it.axes == axes
    }
}

internal fun SceneFrame.poseFrameForDisplay(
    previous: SceneFrame?, shift: TrackedShift?, generation: Long?, nowNs: Long,
): SceneFrame? = if (observation != null) this else confirmedFaceBeforeGap(previous, shift, generation, nowNs)

// Once lost, a face near the old position is insufficient. Anonymous faces require reselection.
internal fun canResumeFaceLock(anchorId: Int?, visibleIds: List<Int?>, groupIds: Set<Int> = emptySet()): Boolean =
    if (anchorId == RememberedComposition.GROUP_FACE_ID) groupIds.size >= 2 && visibleIds.containsAll(groupIds)
    else anchorId != null && anchorId >= 0 && anchorId in visibleIds

internal data class Viewfinder(
    val axes: CaptureAxes = CaptureAxes(),
    val canRemember: Boolean = false,
    val hasTarget: Boolean = false,
    val subjectLost: Boolean = false,
    val subjectTentative: Boolean = false,
    val measuredContour: Boolean = false,
    val ring: Point? = null,
    val ready: Boolean = false,
    val merged: Boolean = false,
    val guideId: Long = 0L,
    val compositionChoice: CompositionChoice? = null,
    val autoShotFired: Boolean = false,
    val autoShotPending: Boolean = false,
    val incompleteGroup: Boolean = false,
    val settling: Boolean = false,
    val portraitCount: Int? = null,
    val confirmBackground: Boolean = false,
    val headLine: HeadLine? = null,
    val alignedHint: String? = null,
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
    val portraitViewpoint: PortraitViewpoint? = null,
    val poseSilhouette: PoseSilhouette? = null,
    val isOfflineBaseline: Boolean = false,
    val meanLuma: Int? = null,
    val liveFaceCount: Int = 0,
    val lockedPoseFaces: List<PoseFaceAnchor> = emptyList(),
    val livePrimaryFaceBox: FaceBox? = null,
    val poseScene: PoseScene? = null,
    val poseSelection: PoseSelection = PoseSelection(),
    val poseGender: PoseSubjectGroup? = null,
    val poseOptions: List<AiPoseOption> = emptyList(),
    val subjectLabel: String? = null,
)

internal class ReadyDisplay {
    private var lastReadyNs: Long? = null

    fun displayReady(ready: Boolean, ageGap: Boolean, now: Long): Boolean {
        if (ready) lastReadyNs = now else if (!ageGap) lastReadyNs = null
        return ready || lastReadyNs?.let { now - it in 0..150_000_000L } == true
    }
}

internal typealias PermittedShot = (granted: Boolean, onStarted: () -> Unit) -> Unit

// CameraX callbacks are serialized on main before resolving admission.
internal class CaptureAdmission(private val notify: (Boolean) -> Unit) {
    private var resolved = false

    fun finish(started: Boolean) {
        if (resolved) return
        resolved = true
        notify(started)
    }
}

internal class GuideShutter(val id: Long) {
    var countingDown = false
    val framingCommitted get() = countingDown || reserved || fired
    var fired = false
        private set
    var reserved = false
        private set

    fun claim(ready: Boolean): Boolean {
        if (fired || reserved || !ready) return false
        reserved = true
        return true
    }

    fun reserve(ready: Boolean, stillReady: () -> Boolean, start: ((Boolean) -> Unit) -> Unit): PermittedShot? {
        if (!claim(ready)) return null
        var answered = false
        return finish@{ granted, feedback ->
            if (answered) return@finish
            answered = true
            if (!granted || !stillReady()) {
                reserved = false
                return@finish
            }
            start { accepted ->
                reserved = false
                if (accepted) {
                    fired = true
                    feedback()
                }
            }
        }
    }
}

internal fun subjectLostInView(expectedInView: Boolean, missingSinceNs: Long?, nowNs: Long) =
    expectedInView && missingSinceNs != null && nowNs - missingSinceNs >= 1_200_000_000L

internal data class CaptureReadiness(val ready: Boolean = false, val alignedHint: String? = null)

internal fun captureReadiness(
    guide: PoseGuide,
    nowNs: Long,
    subjectEvidenceNs: Long?,
    stepProgress: StepProgress?,
    suggestedZoom: Float?,
    cue: DirectorCue?,
    offlineBaseline: Boolean,
    faceIdentityConfirmed: Boolean = true,
    backgroundConfirmed: Boolean = false,
    headLine: HeadLine? = null,
): CaptureReadiness = when {
    !guide.ready -> CaptureReadiness()
    !faceIdentityConfirmed || subjectEvidenceNs == null || nowNs - subjectEvidenceNs !in 0..RotationGuidance.FRESH_NS ->
        CaptureReadiness(alignedHint = "已对齐 · 正在确认主体")
    headLine != null -> CaptureReadiness(alignedHint = headLine.tip)
    stepProgress?.satisfied == false -> CaptureReadiness(alignedHint = "已对齐 · ${stepProgress.direction.label}")
    suggestedZoom != null -> CaptureReadiness(alignedHint = "已对齐 · 请切至 ${SubjectCandidates.formatZoomLabel(suggestedZoom)}")
    cue?.category == DirectorCategory.BACKGROUND && stepProgress == null && !backgroundConfirmed -> {
        // A standalone director instruction has no completion signal. The offline
        // clutter heuristic is advisory; it cannot identify an actual obstruction.
        if (offlineBaseline) CaptureReadiness(ready = true, alignedHint = "已对齐 · 检查背景")
        else CaptureReadiness(alignedHint = "已对齐 · ${cue.tip}")
    }
    else -> CaptureReadiness(ready = true)
}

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
    initialAspectRatio: CaptureAspectRatio = CaptureAspectRatio.DEFAULT,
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
    private val app = context.applicationContext as LumiApplication
    private val queueObserver = Observer<CaptureQueueState> { onCaptureQueue(it) }
    private val shotOrder = ShotOrder()
    private val requests = RecommendationRequests(initialConfig)
    private var call: VisionChat? = null
    private var requestGeometry: FrameGeometry? = null
    private var pendingReview: Runnable? = null
    private val timeout = Runnable {
        if (requests.active != null) {
            val hadOfflineBaseline = run?.target?.isOfflineBaseline == true
            val missingFrame = requestGeometry == null
            val reviewing = requests.active?.portraitReview != null
            if (call != null) onConnection(ConnectionResult.UNREACHABLE)
            cancelRecommendation()
            if (!reviewing) showCompositionTimeout(hadOfflineBaseline, missingFrame)
        }
    }
    private val future = ProcessCameraProvider.getInstance(context)
    private val displays = context.getSystemService(Context.DISPLAY_SERVICE) as DisplayManager
    private var guideSerial = 0L
    private class Run(val shutter: GuideShutter, var target: RememberedComposition, val originalReason: String?, val subjectName: String? = null) {
        val display = ReadyDisplay()
        var backgroundConfirmed = false
        var reason: String? = originalReason
        var onFirstRing: (() -> Unit)? = null
        var latestCaptureNs = -1L
        var explainedRejection = false
        val guidance = PoseGuidance(target.observation)
        var lastObservationNs = target.backgroundSource.timeNs
        val portrait = if (target.outline?.person ?: (target.backgroundSource.subject != null)) PortraitStillness() else null
        var lastOutlineMatchNs: Long? = null
        var hadFaceLock = target.backgroundSource.subject?.let {
            it.id >= 0 || it.id == RememberedComposition.SINGLE_FACE_NO_ID
        } == true
        private var lastReady = false
        private var lastOffscreen = false
        private var lastOutline = false
        private var lastLogNs = 0L

        fun trace(guide: PoseGuide, captureReady: Boolean, outlined: Boolean, nowNs: Long) {
            if (!BuildConfig.DEBUG || (guide.offscreen == lastOffscreen && captureReady == lastReady && outlined == lastOutline) ||
                nowNs - lastLogNs < 500_000_000L) return
            lastOffscreen = guide.offscreen
            lastOutline = outlined
            lastReady = captureReady
            lastLogNs = nowNs
            Log.d("LumiGuidance", "ring=${guide.ring != null} offscreen=${guide.offscreen} ready=$captureReady angle=${"%.1f".format(guide.angleDeg)} outline=$outlined")
        }
    }
    private data class Selection(val name: String, val geometry: FrameGeometry, val source: Observation?, val outline: SubjectOutline?)
    private val thirdSideMemory = OnDeviceCompositionAdvisor.ThirdSideMemory()
    private var presetSelection = PresetSelection()
    private var proactivityMode = initialProactivity
    private val proactiveTrigger = ProactiveTrigger()
    private val aestheticPrefs = AestheticPreferenceStore(context)
    private val sessionMemory = SessionShotMemory()
    private var lastReadyState = false
    private var selection: Selection? = null
    private var run: Run? = null
    private var installRefinement: ((TrackedShift) -> Unit)? = null
    private var pendingCandidates: List<SubjectCandidate> = emptyList()
    private var pendingCandidateGeometry: FrameGeometry? = null
    private var lastCandidateFrame: SceneFrame? = null
    private var lastCandidates: List<SubjectCandidate> = emptyList()
    private var activeCandidateId: Int? = null
    private var pendingTapPreview: Point? = null
    private var latestCloseups: List<CloseupProposal> = emptyList()
    private var latestCloseupFrame: SceneFrame? = null
    var poseSelection = PoseSelection()
        private set

    private var loggedVisible: Boolean? = null
    private var visibleSequence = 0

    private fun publishViewfinder(frame: Viewfinder, hiddenReason: String = "idle") {
        if (BuildConfig.DEBUG) {
            // Run.trace throttles readiness chatter. Preserve every outline transition,
            // including gaps shorter than 500 ms and frames published with no active run.
            val visible = !frame.subjectLost && frame.outline.any { it != null }
            if (visible != loggedVisible) {
                loggedVisible = visible
                val reason = if (visible) "visible" else hiddenReason
                Log.d("LumiGuidance", "visible=$visible seq=${++visibleSequence} reason=$reason")
            }
        }
        val ids = poseMemberIds()
        val trackedGeneration = observer?.subject?.takeIf { ids.isEmpty() &&
            run?.target?.outline?.person == true }?.generation
        if (poseSelection.memberIds != ids || poseSelection.trackedGeneration != trackedGeneration) {
            poseSelection = PoseSelection(poseSelection.generation + 1, ids, trackedGeneration)
            cancelAiPoses()
            refreshFilterState()
        }
        onFrame(frame.copy(poseSelection = poseSelection))
    }

    private var poseCoachOpen = false
    private var poseFaceId: Int? = null
    private var lastFaceSample: SceneFrame? = null
    private var lastMeterRegions = emptyList<MeterRegion>()
    private var latest: SceneFrame? = null
    private var latestLens: Lens? = null
    private var latestLensZoom = 1f
    private var latestShift: TrackedShift? = null
    private val faceContrast = FaceContrastMemory()
    private fun faceLightKey(generation: Long, tapNs: Long?) =
        FaceLightKey(generation, tapNs, poseMemberIds())

    private var lastPortraitEvidenceNs = -1L
    private var pendingFilterRequest: FilterSessionController.AdviceRequest? = null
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
        networkExecutor = network,
        initialConfig = initialConfig,
        onReferenceChanged = {
            if (requests.active != null) {
                cancelRecommendation()
                onRecommendationStatus(null)
                render()
            }
            requests.referenceChanged()
        },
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
    private var confirmedFlash = FlashOption.OFF
    private var torchObserver: Observer<Int>? = null
    private val torchRequests = HardwareRequests()
    private var torchPending = false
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
    private val lensChoice = LensBindingChoice(CameraSelector.LENS_FACING_BACK)
    private val lensFacing get() = lensChoice.active
    internal fun shutterSession() = binding?.let { ShutterSession(it.lensFacing, frames.session) }
    private var canSwitchLens = false
    private var zoomObserver: Observer<ZoomState>? = null
    private var readings = FocalReadings()
    private var zoom = ViewfinderZoom()
    private var appliedZoom = 1f
    private var desiredZoom = 1f
    private var zoomGeneration = 0L
    private var zoomSinceNs = 0L
    private var zoomSettleUntilNs = 0L
    private var logZoomFrame = true
    private var modelNetworkEnabled = false

    fun enableModelNetwork() {
        if (disposed || modelNetworkEnabled) return
        modelNetworkEnabled = true
        if (binding != null) VisionChat.warmup(requests.config, network)
    }

    private var disposed = false
    private val drawDirection = object : Runnable {
        override fun run() {
            if ((this@CameraSession.run == null && selection?.outline == null) || binding == null) return
            render()
            view.postOnAnimation(this)
        }
    }
    private val expire = Runnable {
        if (latest?.observation == null && run != null) clearSubjectMetering()
        latest = null
        invalidateFilterScene()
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
        app.saveQueueState.observe(owner, queueObserver)
        view.addOnLayoutChangeListener(layout)
        displays.registerDisplayListener(this, handler)
        owner.lifecycle.addObserver(this)
        future.addListener({
            if (!disposed) {
                try {
                    val cameraProvider = future.get()
                    val hasBack = runCatching { cameraProvider.hasCamera(CameraSelector.DEFAULT_BACK_CAMERA) }.getOrDefault(false)
                    val hasFront = runCatching { cameraProvider.hasCamera(CameraSelector.DEFAULT_FRONT_CAMERA) }.getOrDefault(false)
                    if (!hasBack && hasFront) lensChoice.bound(CameraSelector.LENS_FACING_FRONT)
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
        updateFaceSampling()
        syncFilterPreviewBinding()
    }

    fun selectFilterPreset(preset: FilterPreset) {
        filterController.selectPreset(preset, currentTelemetry(), previewFilterEffect)
        updateFaceSampling()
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
        val expectedRatio = aspectRatio.portraitRatio
        if (expectedRatio != null && abs(view.width - view.height * expectedRatio) > 2f) return
        referenceController.setViewport(view.width.toFloat() / view.height, captureAxes(rotation))
        val targetFacing = lensChoice.target
        val front = targetFacing == CameraSelector.LENS_FACING_FRONT
        val baseSelector = if (front) CameraSelector.DEFAULT_FRONT_CAMERA else CameraSelector.DEFAULT_BACK_CAMERA
        val supportedExts = probeSupportedExtensions(baseSelector)
        val tentativeCap = exposureController.nativeCapability.copy(supportedExtensions = if (extensionsDisabledForSession) emptySet() else supportedExts)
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
            lensFacing = targetFacing,
            extensionMode = initialPlan.extensionMode,
            minimizeLatency = initialPlan.minimizeCaptureLatency,
            useFilterEffect = useFilterEffect,
            compatPreviewMode = compatPreviewMode,
        )
        if (next == binding) return
        val viewport = view.getViewPort(rotation) ?: return
        val sameLens = binding?.lensFacing == targetFacing
        val filterOnlyRebind = binding?.copy(useFilterEffect = useFilterEffect) == next
        // Detector IDs belong to the old detector instance. Restore static targets only.
        val retainedGuide = run?.takeIf { filterOnlyRebind &&
            it.target.stepDirection == null && (it.target.poseOnly || it.target.outline?.person == false) }
        val retainedTracking = retainedGuide?.let { observer?.subject }
        val retainedSelection = selection.takeIf { retainedGuide != null }
        val retainedShift = latestShift.takeIf { retainedGuide?.target?.outline != null }
        val candidateFrame = lastCandidateFrame
        val candidates = lastCandidates
        val candidateId = activeCandidateId
        releaseBinding(preserveExposure = sameLens)
        if (modelNetworkEnabled) VisionChat.warmup(requests.config, network)
        val generation = frames.session
        val (effectiveSelector, selectedMode) = NativeProcessingPolicy.selectExtension(baseSelector, initialPlan.extensionMode) {
            extensionsManager?.getExtensionEnabledCameraSelector(baseSelector, it)
        }
        if (initialPlan.extensionMode != null && selectedMode == null) extensionsDisabledForSession = true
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
            var actualExtensionMode = selectedMode
            val camera = try {
                p.bindToLifecycle(owner, effectiveSelector, group)
            } catch (e: RuntimeException) {
                var boundCamera: Camera? = null
                if (effectiveSelector !== baseSelector) {
                    Log.w("LumiCamera", "Extension bind failed (mode=$actualExtensionMode), falling back to standard pipeline", e)
                    actualExtensionMode = null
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
            exposureController.actualExtensionMode = actualExtensionMode
            exposureController.nativeCapability = NativeProcessingCapability(
                supportedExtensions = supportedExts,
                isp = optics.processingModes(),
            )
            val analyzer = CompositionAnalyzer(context, optics, sensors,
                mirrored = front,
                modelFrameReady = { token, sample -> main.execute { sendRecommendation(token, sample) } }) { result ->
                main.execute {
                    if (frames.accept(generation, 0, result.sequence) && result.subjectGeneration == observer?.subject?.generation) receive(result)
                }
            }
            analyzer.poseCoachActive = poseCoachOpen
            analyzer.captureQuarterTurns = captureAxes(rotation).turns
            observer = analyzer
            updateFaceSampling()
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
            val torchStateObserver = Observer<Int> { state ->
                if (this.camera === camera && !torchPending) {
                    val on = state == androidx.camera.core.TorchState.ON
                    if (on != confirmedFlash.usesTorch) {
                        confirmedFlash = if (on) FlashOption.TORCH else FlashOption.OFF
                        flashOption = confirmedFlash
                        publishControlsState()
                    }
                }
            }
            torchObserver = torchStateObserver
            camera.cameraInfo.torchState.observe(owner, torchStateObserver)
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
            if (targetFacing != lensFacing) {
                shotOrder.switchLens()
                sessionMemory.clear()
            }
            lensChoice.bound(targetFacing)
            if (retainedGuide != null) {
                analyzer.replaceSubject(retainedTracking?.tracker, retainedTracking?.step, retainedGuide.target)
                selection = retainedSelection
                latestShift = retainedShift
                if (retainedShift != null) trackerLostSinceNs = SystemClock.elapsedRealtimeNanos()
                lastCandidateFrame = candidateFrame
                lastCandidates = candidates
                activeCandidateId = candidateId
                startGuide(retainedGuide.target, retainedGuide.reason, retainedGuide.subjectName, retainedGuide.shutter)
            }
            onLens(ViewfinderLens(front, canSwitchLens))
            onBound(true)
        } catch (e: RuntimeException) {
            Log.e("LumiCamera", "Unable to bind ${if (front) "front" else "rear"} camera", e)
            releaseBinding()
            if (lensChoice.fallback()) {
                onMessage("目标镜头不可用，正在恢复上一镜头。")
                bind()
                return
            }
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
        cancelAiPoses()
        lensChoice.request(nextFacing)
        desiredZoom = 1f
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
        if (requestGeometry?.let { it != frame.geometry || lastCandidateFrame?.axes != frame.axes } == true) {
            cancelRecommendation()
            onRecommendationStatus("取景方向或尺寸已变化，请重新推荐。")
        }
        if ((run?.target?.geometry ?: selection?.geometry)?.let { it != frame.geometry } == true ||
            run?.target?.let { it.choice != null && it.framing.axes != frame.axes } == true) {
            run = null
            selection = null
            latestShift = null
            latestStepProgress = null
            trackerLostSinceNs = null
            subjectLostNotified = false
            invalidateFilterScene()
            onRecommendationStatus(null)
            observer?.apply { watchPerson = false; replaceSubject() }
        }
        if (age !in 0..RotationGuidance.FRESH_NS) {
            expire.run()
            return
        }
        latest = frame
        val measured = frame.currentRefinement(observer?.refinement)
        if (measured != null && installRefinement != null) {
            installRefinement?.invoke(measured)
            return
        }
        if (exposureController.needsMeterUpdate(readings)) applyExposureToHardware()
        val lightKey = faceLightKey(frame.subjectGeneration, frame.meteringTapNs)
        val sameMembers = lightKey.lockedIds.isEmpty() || lightKey.lockedIds == frame.meteredMemberIds
        faceContrast.observe(lightKey, frame.capturedNs, frame.sampledFaces,
            frame.lumaStats?.subjectVsBgDiff?.takeIf { sameMembers })
        if (frame.sampledFaces) lastFaceSample = frame
        if (frame.faces.isNotEmpty() || frame.detectedObjects.any { it.isPerson && it.score >= SubjectCandidates.MIN_BODY_CONFIDENCE }) {
            lastPortraitEvidenceNs = frame.capturedNs
        }
        val active = run
        val obs = frame.observation
        if (obs != null) active?.lastObservationNs = obs.timeNs
        var faceTracked = false
        var meterRegions = emptyList<MeterRegion>()
        val activeOutline = active?.target?.outline
        val canFollowFace = !subjectLostNotified || canResumeFaceLock(
            active?.target?.backgroundSource?.subject?.id, frame.trackedFaces.map { it.id }, active?.target?.groupFaceIds.orEmpty(),
        )
        if (active != null && activeOutline?.person != false && obs != null && canFollowFace) {
            val direct = active.target.directFaceShift(obs, frame.trackedFaces, latestShift)
            if (direct != null) {
                latestShift = direct
                trackerLostSinceNs = null
                if (subjectLostNotified) {
                    subjectLostNotified = false
                    onRecommendationStatus(null)
                }
                meterRegions = faceRegions(active.target.meteringMembers(obs, frame.trackedFaces))
                faceTracked = true
            }
        }
        if (faceTracked) active?.hadFaceLock = true
        val shift = frame.shift?.takeIf { activeOutline != null && frame.follower === activeOutline }
            ?.let { estimate ->
                if (faceTracked || activeOutline?.person != true || !estimate.matched) return@let estimate
                val bounds = if (active.hadFaceLock && obs != null &&
                    (frame.faces.isNotEmpty() || estimate.displayFace != null))
                    active.target.liveSubjectBounds(obs.pose, obs.lens, estimate) else null
                when {
                    !estimate.supportsPortrait(frame.capturedNs, active.hadFaceLock, subjectLostNotified, frame.faces, bounds) ->
                        estimate.copy(matched = false)
                    active.hadFaceLock -> estimate.copy(displayOnly = true)
                    else -> estimate
                }
            }
        if (!faceTracked && latestShift?.let { it.faceConfirmed && !it.bridgeMissingObservation(obs, now) } == true) {
            // Hold only the last visual location until the normal outline timeout.
            latestShift = latestShift?.copy(faceConfirmed = false, directSubjectCenter = null,
                closeupTargetPose = null, displayOnly = true)
        }
        if (!faceTracked && shift != null && now >= zoomSettleUntilNs) {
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
            // A recovery box alone must not build up the stillness time for the shutter.
            val estimate = if (faceTracked) latestShift else shift
            if (obs != null && frame.pixels != null && estimate?.confirmed == true &&
                frame.capturedNs - estimate.timeNs in 0..RotationGuidance.FRESH_NS) {
                motion.observe(estimate.timeNs,
                    active.target.liveSubjectBounds(obs.pose, obs.lens, estimate)
                        ?: SubjectCandidates.unionOf(frame.meteredFaces))
            } else if (subjectLostNotified || estimate?.displayOnly == true) {
                motion.observe(frame.capturedNs, null)
            }
        }
        if (!faceTracked && shift?.confirmed == true && activeOutline != null &&
            frame.capturedNs - shift.timeNs in 0..RotationGuidance.FRESH_NS && obs != null &&
            (!activeOutline.person || active.target.backgroundSource.subject?.id == RememberedComposition.BODY_OUTLINE_ID)) {
            meterRegions = listOfNotNull(active.target.predictedSubjectCenter(obs.pose, obs.lens, shift)?.let {
                MeterRegion(it, af = true, ae = true)
            })
        }
        val focusTap = observer?.tapMetering?.get()
        if (active == null && focusTap?.id != null && focusTap.started == frame.meteringTapNs) {
            meterRegions = faceRegions(frame.trackedFaces.filter { it.id == focusTap.id })
        }
        if (meterRegions.isNotEmpty()) {
            meterLiveRegions(frame, meterRegions)
        } else if (frame.confirmedFaceBeforeGap(lastFaceSample, latestShift, observer?.subject?.generation, now) == null) {
            // Cancelling and resubmitting AF/AE on every metadata gap can itself
            // interrupt delivery of the next capture results.
            clearSubjectMetering()
        }
        if (active?.target?.stepDirection != null && frame.follower === activeOutline && frame.stepProgress != null) {
            latestStepProgress = frame.stepProgress
        }
        if (now - lastTelemetryPushNs >= 250_000_000L) {
            lastTelemetryPushNs = now
            publishExposureState()
            refreshFilterState()
        }
        render()
        if (pendingReview != null && obs != null && trackerLostSinceNs == null &&
            latestShift?.let { it.confirmed && it.timeNs == frame.capturedNs } == true) {
            pendingReview?.run()
        }
        if (modelNetworkEnabled && proactivityMode == ProactivityMode.PROACTIVE &&
            requests.config.validationError(BuildConfig.DEBUG) == null) {
            val trigger = proactiveTrigger.evaluate(
                nowNs = now,
                pose = poses?.latestAt(now) ?: frame.observation?.pose,
                rollDeg = poses?.effectiveRollDeg(poses?.latestAt(now) ?: frame.observation?.pose, deviceSurfaceRotation),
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
        val poseSample = poses?.latestSample(now)
        val pose = poseSample?.second ?: current?.pose
        val rollDeg = poses?.effectiveRollDeg(pose, deviceSurfaceRotation)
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
        val faceSample = lastFaceSample?.takeIf {
            !zoom.changing && it.capturedNs >= zoomSinceNs && now - it.capturedNs in 0..RotationGuidance.FRESH_NS
        }
        val poseFaces = faceSample?.trackedFaces.orEmpty().filter { poseFaceId == null || it.id == poseFaceId }
        val geometry = active?.target?.geometry ?: identified?.geometry
        if (geometry == null) {
            lastReadyState = false
            latestCloseups = emptyList()
            latestCloseupFrame = null
            publishViewfinder(Viewfinder(
                axes = captureAxes(),
                canRemember = current != null,
                rollDeg = rollDeg,
                pitchDeg = pitchDeg,
                candidates = candidateOverlays,
                closeups = emptyList(),
                tapPoint = pendingTapPreview,
                lightGuidance = null,
                meanLuma = fresh?.meanLuma,
                liveFaceCount = poseFaces.size,
                livePrimaryFaceBox = poseFaces.singleOrNull()?.box,
                lockedPoseFaces = if (poseCoachOpen && faceSample != null)
                    previewPoseAnchors(poseFaces, FrameMapping(faceSample.geometry, size)) else emptyList(),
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
        val lostInView = active?.target?.outline != null && subjectLostInView(expectedInView, trackerLostSinceNs, now)
        if (lostInView) {
            active?.guidance?.resetHold()
            if (!subjectLostNotified) {
                subjectLostNotified = true
                if (requests.active?.portraitReview != null) cancelRecommendation()
                invalidateFilterScene()
                LumiTelemetry.recordTrackingLost()
                onRecommendationStatus("未检测到主体，移回画面或长按重选")
            }
        } else if (subjectLostNotified && pose != null && lens != null && !expectedInView) {
            subjectLostNotified = false
            onRecommendationStatus(null)
        }
        // A sensor pose alone cannot confirm the portrait. Hide stale guidance
        // without treating an analysis gap as proof that the person walked away.
        val stalePortrait = active?.target?.outline?.person == true &&
            now - active.lastObservationNs !in 0..(2 * RotationGuidance.FRESH_NS)
        val trackedOutline = active?.target?.outline?.let { it.person || observer?.subject?.tracker?.outline === it } == true
        val staleMatch = active != null && trackedOutline && outlineMatchExpired(
            expectedInView, active.lastOutlineMatchNs ?: active.target.backgroundSource.timeNs, now,
        )
        val subjectLost = lostInView || stalePortrait || staleMatch
        val closeupFaceMissing = active?.target?.isCloseup == true &&
            (latestShift?.faceConfirmed != true || current == null)
        if (closeupFaceMissing || stalePortrait || staleMatch) active?.guidance?.resetHold()
        val guide = if (active != null && pose != null && lens != null && !subjectLost && !closeupFaceMissing) {
            val liveTarget = active.target.targetFor(pose, lens, latestShift)
            active.guidance.update(pose, lens, now, liveTarget, rollDeg)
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
            if (directCenter != null && shift != null) {
                val scaleX = shift.scale * lens.fx / outlineSource.sourceObservation.lens.fx
                val scaleY = shift.scale * lens.fy / outlineSource.sourceObservation.lens.fy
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
                val apparentScale = (shift?.scale ?: 1.0).coerceIn(0.5, 2.0)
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
        val poseFrame = fresh?.poseFrameForDisplay(faceSample, latestShift, observer?.subject?.generation, now)
        val poseObservation = poseFrame?.observation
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
            val lockedFace = fresh.observation?.let { active.target.meteringFaces(it, fresh.trackedFaces).singleOrNull() }
            val proposals = CloseupFraming.generateForSelectedPerson(
                selectedPersonBounds = livePersonBounds,
                faces = listOfNotNull(lockedFace),
                lockedFace = lockedFace,
                axes = fresh.axes,
                lens = fresh.observation?.lens ?: active.target.observation.lens,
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
        val activeSuggestedZoom = (if (pose != null && lens != null && !subjectLost && latestShift?.displayOnly != true)
            active?.target?.liveSuggestedZoom(pose, lens, zoom.ratio, latestShift) else null)?.takeIf { targetZoom ->
            abs(zoom.ratio - targetZoom) > 0.15f && targetZoom in zoom.min..zoom.max
        }
        val viewpointDrifted = active != null && !subjectLost && pose != null && lens != null &&
            latestShift?.faceConfirmed != true &&
            active.target.isViewpointDrifted(pose, lens)
        val rawStep = active?.target?.stepDirection?.let { direction ->
            latestStepProgress?.takeIf { it.direction == direction } ?: StepProgress(direction, 0f, satisfied = false)
        }
        val visibleStep = when {
            rawStep == null || viewpointDrifted -> null
            rawStep.completedOnce && rawStep.satisfied -> {
                val since = stepSatisfiedSinceNs ?: now.also { stepSatisfiedSinceNs = it }
                if (now - since < STEP_SATISFIED_DISPLAY_NS) rawStep else null
            }
            else -> rawStep
        }
        // The visible step can disappear on viewpoint drift. Its required action still applies.
        val trackedEvidenceNs = if (current != null && !zoom.changing && !subjectLost && trackerLostSinceNs == null &&
            latestShift?.displayOnly != true) {
            val tracked = fresh.shift?.takeIf { it.confirmed && fresh.follower != null && fresh.follower === active?.target?.outline }
            maxOf(latestShift?.timeNs ?: -1L, tracked?.timeNs ?: -1L).takeIf { it >= zoomSinceNs }
        } else null
        val poseEvidenceNs = poseSample?.first?.takeIf { !zoom.changing && it >= zoomSinceNs }
        val evidenceNs = active?.target?.readinessEvidence(poseEvidenceNs, trackedEvidenceNs)
        val anchor = active?.target?.backgroundSource?.subject
        val requiresFace = active?.target?.outline?.person != false && anchor != null && anchor.id != RememberedComposition.BODY_OUTLINE_ID
        val faceIdentityConfirmed = !requiresFace || latestShift?.let { it.faceConfirmed && it.timeNs == current?.timeNs } == true
        // A bridged pose frame retains its original timestamp for display only.
        // Readiness below still requires a new observation and its own identity check.
        val livePortrait = poseFrame?.takeIf {
            activePersonOutline != null && (current == null || faceIdentityConfirmed) &&
                latestShift?.displayOnly != true && !subjectLost && !viewpointDrifted &&
                !zoom.changing && it.capturedNs >= zoomSinceNs && trackerLostSinceNs == null &&
                it.subjectGeneration == observer?.subject?.generation && it.axes == active.target.framing.axes &&
                (anchor?.id != RememberedComposition.GROUP_FACE_ID || active.target.groupFaceIds.size >= 2)
        }
        val stabilizedLight = if (activePersonOutline != null)
            lightStabilizer.forPortrait(livePortrait, now, observer?.subject?.generation, poseMemberIds())
        else lightStabilizer.update(fresh?.lumaStats?.lightGuidance, now).takeIf { fresh != null }
        val viewpoint = if (livePortrait != null && poseObservation != null && active != null &&
            presetSelection.preset == CompositionPreset.AUTO && active.target.referenceGuidance == null &&
            !active.target.poseOnly && active.target.stepDirection == null && activeSuggestedZoom == null &&
            active.target.choice !in setOf(CompositionChoice.LOW_ANGLE_TALL, CompositionChoice.SCENIC_PORTRAIT)) {
            val scale = active.target.framing.anchors?.scale
            val body = if (scale == ShotScale.FULL_BODY) latestShift?.takeIf {
                it.matched && it.timeNs == poseObservation.timeNs
            }?.let { active.target.liveSubjectBounds(poseObservation.pose, poseObservation.lens, it) } else null
            val faces = if (poseMemberIds() == livePortrait.meteredMemberIds && livePortrait.sampledFaces)
                livePortrait.meteredFaces else emptyList()
            PortraitViewpoint.recommend(poseObservation, livePortrait.axes, scale, faces, body)
        } else null
        val headLine = fresh?.takeIf { it.subjectGeneration == observer?.subject?.generation }?.lumaStats?.headLine
        val readiness = captureReadiness(guide, now, evidenceNs, rawStep, activeSuggestedZoom,
            active?.target?.directorCue, active?.target?.isOfflineBaseline == true, faceIdentityConfirmed, active?.backgroundConfirmed == true,
            headLine)
        val captureReady = readiness.ready
        val displayReady = active?.display?.displayReady(captureReady,
            ageGap = !active.target.isCloseup && current == null && guide.ready && !zoom.changing &&
                !subjectLost && trackerLostSinceNs == null && latestShift?.displayOnly != true,
            now = now) == true
        active?.trace(guide, captureReady, outline.any { it != null }, now)
        val evidence = when {
            active == null -> GuideEvidence.NO_OBSERVATION
            guide.ring == null -> GuideEvidence.STALE
            captureReady -> GuideEvidence.CONFIRMED
            guide.offscreen -> GuideEvidence.RETURN_DIRECTION
            else -> GuideEvidence.VERIFYING_COMPOSITION
        }
        if (captureReady && !lastReadyState) {
            LumiTelemetry.recordGuidanceReady()
        }
        lastReadyState = captureReady
        val subjectChoices = if (active != null && !subjectLost && lastCandidates.size >= 2) {
            buildSubjectChoiceChips(lastCandidates, activeCandidateId)
        } else {
            emptyList()
        }
        publishViewfinder(Viewfinder(
            axes = captureAxes(),
            canRemember = current != null,
            hasTarget = active != null,
            subjectLost = subjectLost,
            subjectTentative = !subjectLost && active != null &&
                (trackerLostSinceNs != null || latestShift?.displayOnly == true),
            measuredContour = outlineSource?.hasFullCaptureContour == true,
            ring = guide.ring?.let(::preview),
            ready = displayReady,
            merged = displayReady,
            guideId = active?.shutter?.id ?: 0,
            compositionChoice = active?.target?.choice,
            autoShotFired = active?.shutter?.fired == true,
            autoShotPending = active?.shutter?.reserved == true,
            incompleteGroup = anchor?.id == RememberedComposition.GROUP_FACE_ID &&
                active.target.groupFaceIds.size < 2,
            settling = guide.settling && !zoom.changing && !subjectLost && trackerLostSinceNs == null,
            portraitCount = when {
                anchor?.id == RememberedComposition.GROUP_FACE_ID ->
                    maxOf(2, active.target.groupFaceIds.size, lastCandidates.firstOrNull { it.id == activeCandidateId }?.members?.size ?: 0)
                activePersonOutline != null -> 1
                else -> null
            },
            confirmBackground = active?.target?.directorCue?.category == DirectorCategory.BACKGROUND &&
                active.target.stepDirection == null && !active.target.isOfflineBaseline && !active.backgroundConfirmed,
            alignedHint = readiness.alignedHint.takeUnless { displayReady && !captureReady },
            headLine = headLine?.takeIf { faceIdentityConfirmed && evidenceNs != null &&
                now - evidenceNs in 0..RotationGuidance.FRESH_NS && !zoom.changing && trackerLostSinceNs == null },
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
            directorCue = active?.target?.directorCue?.takeUnless { it == DirectorCue.HEAD_HORIZON },
            stepProgress = visibleStep,
            referenceGuidance = active?.target?.referenceGuidance,
            lightGuidance = if (active != null) stabilizedLight else null,
            portraitViewpoint = viewpoint,
            poseSilhouette = active?.target?.poseSilhouette,
            lockedPoseFaces = if (activePersonOutline != null && poseFrame != null && poseObservation != null &&
                !subjectLost && !zoom.changing && poseFrame.capturedNs >= zoomSinceNs && poseFrame.geometry == geometry) {
                val source = active.target.backgroundSource
                val anchor = source.subject
                lockedPoseAnchors(anchor, active.target.groupFaceIds,
                    anchor?.let { RotationProjection(source, poseObservation).project(it.center) },
                    poseObservation.lens.fx / source.lens.fx, poseFrame.trackedFaces, mapping)
            } else if (poseCoachOpen && !requiresFace && activePersonOutline == null && faceSample != null) {
                previewPoseAnchors(poseFaces, FrameMapping(faceSample.geometry, size))
            } else emptyList(),
            isOfflineBaseline = active?.target?.isOfflineBaseline == true,
            meanLuma = fresh?.meanLuma,
            liveFaceCount = fresh?.faces?.size ?: 0,
            livePrimaryFaceBox = fresh?.meteredFaces?.firstOrNull(),
            poseScene = active?.target?.poseScene,
            poseGender = active?.target?.poseGender,
            poseOptions = active?.target?.poseOptions.orEmpty(),
            subjectLabel = active?.subjectName ?: identified?.name,
        ), hiddenReason = if (!BuildConfig.DEBUG) "" else when {
            outlineSource == null -> "noOutline"
            lostInView -> "lost"
            stalePortrait -> "staleObservation"
            staleMatch -> "staleMatch"
            hideOutline -> "unconfirmed"
            pose == null -> "noPose"
            lens == null -> "noLens"
            else -> "projection"
        })
    }

    private fun startGuide(target: RememberedComposition, reason: String? = null, subjectName: String? = null,
        shutter: GuideShutter = GuideShutter(++guideSerial), firstRing: (() -> Unit)? = null) {
        lightStabilizer.reset()
        clearSubjectMetering()
        observer?.watchPerson = target.outline?.person ?: (target.backgroundSource.subject != null)
        run = Run(shutter, target, reason, subjectName).also { it.onFirstRing = firstRing }
        view.removeCallbacks(drawDirection)
        view.postOnAnimation(drawDirection)
        render()
    }

    fun selectPreset(preset: CompositionPreset) {
        if (requests.active?.portraitReview != null) cancelRecommendation()
        installRefinement = null
        observer?.refinement = null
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

    suspend fun critiquePhoto(bitmap: android.graphics.Bitmap): Result<PhotoCritique> {
        val cfg = requests.config
        cfg.validationError(BuildConfig.DEBUG)?.let {
            return Result.failure(IllegalStateException(it))
        }
        val chat = VisionChat(cfg, SystemClock.elapsedRealtimeNanos() + TimeUnit.SECONDS.toNanos(20))
        return chat.executeCancellable(network) {
            chat.critiquePhoto(PhotoCritiqueProtocol.encodeForCritique(bitmap))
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
        observer?.replaceSubject(target = target)
        startGuide(target)
    }

    fun useModelConfig(config: ModelConfig) {
        cancelRecommendation()
        requests.useConfig(config)
        referenceController.useConfig(config)
        view.removeCallbacks(drawDirection)
        run = null
        lastReadyState = false
        selection = null
        latestShift = null
        latestStepProgress = null
        trackerLostSinceNs = null
        subjectLostNotified = false
        observer?.apply { watchPerson = false; replaceSubject() }
        onRecommendationStatus(null)
        publishViewfinder(Viewfinder(canRemember = latest?.observation != null))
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

    private fun faceRegions(members: List<TrackedFace>) = exposureController.capabilities.let {
        faceMeterRegions(members, it.maxAfRegions, it.maxAeRegions)
    }

    private fun meterLiveRegions(frame: SceneFrame, regions: List<MeterRegion>) {
        if (regions.isEmpty()) return
        val cam = camera ?: return
        val size = binding?.size ?: return
        val ref = frame.geometry.referenceSize
        val mapping = FrameMapping(frame.geometry, size)
        if (regions.size == lastMeterRegions.size && regions.indices.all { i ->
                val old = lastMeterRegions[i]
                val new = regions[i]
                old.af == new.af && old.ae == new.ae && old.center.distance(new.center) < 0.05 &&
                    (new.face?.let { old.center.x in it.left..it.right && old.center.y in it.top..it.bottom } != false)
            }) return
        var action: FocusMeteringAction.Builder? = null
        for (region in regions) {
            val p = mapping.referenceToPreview(Point((region.center.x * ref.width).toFloat(), (region.center.y * ref.height).toFloat()))
            val sizeFraction = region.face?.let { minOf(it.right - it.left, it.bottom - it.top).toFloat() } ?: 0.15f
            val point = view.meteringPointFactory.createPoint(p.x, p.y, sizeFraction.coerceIn(0.001f, 0.15f))
            val flags = (if (region.af) FocusMeteringAction.FLAG_AF else 0) or (if (region.ae) FocusMeteringAction.FLAG_AE else 0)
            action = action?.addPoint(point, flags) ?: FocusMeteringAction.Builder(point, flags)
        }
        runCatching { cam.cameraControl.startFocusAndMetering(checkNotNull(action).disableAutoCancel().build()) }
            .onSuccess { lastMeterRegions = regions }
    }

    private fun clearSubjectMetering() {
        if (lastMeterRegions.isNotEmpty()) runCatching { camera?.cameraControl?.cancelFocusAndMetering() }
        lastMeterRegions = emptyList()
    }

    fun setProactivityMode(mode: ProactivityMode) {
        if (proactivityMode == mode) return
        proactivityMode = mode
        updateFaceSampling()
        proactiveTrigger.reset()
        if (mode == ProactivityMode.QUIET) {
            cancelRecommendation()
            view.removeCallbacks(drawDirection)
            run = null
            selection = null
            latestShift = null
            latestStepProgress = null
            trackerLostSinceNs = null
            subjectLostNotified = false
            lastReadyState = false
            exposureController.clearPendingAiExposure()
            observer?.apply { watchPerson = false; replaceSubject() }
            onRecommendationStatus(null)
            publishExposureState()
            render()
        }
    }

    private fun updateFaceSampling() {
        observer?.proactiveMonitor = proactivityMode == ProactivityMode.PROACTIVE || filterController.mode == FilterSelectionMode.AI_SMART
    }

    private fun currentTelemetry(frame: SceneFrame? = latest): LiveTelemetry {
        // The periodic face detector skips intervening analysis frames. Hold positive evidence for two samples.
        val portrait = frame != null && (frame.faces.isNotEmpty() ||
            frame.detectedObjects.any { it.isPerson && it.score >= SubjectCandidates.MIN_BODY_CONFIDENCE } ||
            (lastPortraitEvidenceNs >= 0 && frame.capturedNs - lastPortraitEvidenceNs in 0..800_000_000L) ||
            (frame.follower?.person == true && frame.shift?.matched == true))
        val measured = exposureController.buildTelemetry(readings, lightSensor?.latestLux, frame)
        val analyzer = observer
        val diff = if (frame === latest && analyzer != null) {
            faceContrast.value(faceLightKey(analyzer.subject.generation, analyzer.tapMetering.get()?.started),
                SystemClock.elapsedRealtimeNanos())
        } else measured.subjectVsBgDiff
        return measured.copy(hasPerson = portrait, subjectVsBgDiff = diff)
    }

    private fun invalidateFilterScene() {
        faceContrast.clear()
        lastPortraitEvidenceNs = -1L
        filterController.invalidateScene(currentTelemetry(), previewFilterEffect)
    }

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

    private fun applyExposureToHardware() {
        exposureController.applyToHardware(camera, readings, main, onRollback = { needsRebind ->
            publishExposureState()
            publishControlsState()
            if (needsRebind) bind()
        })
    }

    private fun applyFlashToHardware() {
        val cam = camera ?: return
        torchRequests.invalidate()
        val pending = torchPending
        val want = flashOption
        val actualTorch = cam.cameraInfo.torchState.value == androidx.camera.core.TorchState.ON
        if (!hasFlashUnit || (!pending && actualTorch == want.usesTorch)) {
            confirmedFlash = if (hasFlashUnit) want else FlashOption.OFF
            torchPending = false
            capture?.flashMode = confirmedFlash.toImageCaptureFlashMode()
            return
        }
        torchPending = true
        fun complete(success: Boolean) {
            torchPending = false
            confirmedFlash = if (success) want
                else if (cam.cameraInfo.torchState.value == androidx.camera.core.TorchState.ON) FlashOption.TORCH
                else confirmedFlash.takeUnless { it.usesTorch } ?: FlashOption.OFF
            flashOption = confirmedFlash
            capture?.flashMode = confirmedFlash.toImageCaptureFlashMode()
            publishControlsState()
            if (!success) onMessage("相机未能切换补光，请重试。")
        }
        torchRequests.apply(main, submit = { listOf(cam.cameraControl.enableTorch(want.usesTorch)) },
            confirmed = { complete(true) }, rejected = { complete(false) })
    }

    private fun publishControlsState() {
        val caps = exposureController.capabilities
        onControls(
            CameraControlsUiState(
                flash = if (hasFlashUnit) confirmedFlash else FlashOption.OFF,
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

    fun setAspectRatio(next: CaptureAspectRatio, availableWidth: Int, availableHeight: Int) {
        if (aspectRatio == next) return
        releaseBinding()
        aspectRatio = next
        publishControlsState()
        // FULL has no fixed ratio for bind() to validate. Let the layout listener
        // bind it at the new size, unless the previous preview already fills it.
        if (next == CaptureAspectRatio.FULL &&
            (view.width != availableWidth || view.height != availableHeight)) return
        view.postOnAnimation { if (!disposed && binding == null) bind() }
    }

    private fun captureAxes(rotation: Int = binding?.rotation ?: 0) =
        CaptureAxes((deviceSurfaceRotation - rotation + 4) % 4)

    fun setDeviceOrientationDegrees(bucketDegrees: Int) {
        val nextRotation = DeviceOrientationHelper.toSurfaceRotation(bucketDegrees)
        if (deviceSurfaceRotation == nextRotation) return
        deviceSurfaceRotation = nextRotation
        val axes = captureAxes()
        observer?.captureQuarterTurns = axes.turns
        if (view.width > 0 && view.height > 0) referenceController.setViewport(view.width.toFloat() / view.height, axes)
        capture?.targetRotation = nextRotation
        render()
    }

    fun focusAt(x: Float, y: Float): Boolean {
        if (camera == null || zoom.changing || view.width <= 0 || view.height <= 0) return false
        val frame = latest
        val active = run?.target
        if (active?.backgroundSource?.subject?.let { it.id != RememberedComposition.BODY_OUTLINE_ID } == true && active.outline?.person != false) {
            val current = frame?.takeIf { it.subjectGeneration == observer?.subject?.generation } ?: return false
            val regions = faceRegions(active.meteringMembers(current.observation ?: return false, current.trackedFaces))
            if (regions.isEmpty()) return false
            lastMeterRegions = emptyList()
            meterLiveRegions(current, regions)
        } else {
            val uv = Uv(x.toDouble() / view.width, y.toDouble() / view.height)
            observer?.tapMetering?.set(TapMetering(uv, SystemClock.elapsedRealtimeNanos()))
            focusOnPreviewPoint(x, y)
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

    private fun subjectPoint(x: Float, y: Float): Uv? {
        val size = binding?.size ?: return null
        val geometry = latest?.geometry
        return if (geometry != null) {
            val ref = FrameMapping(geometry, size).previewToReference(Point(x, y))
            val refSize = geometry.referenceSize
            ref?.let { Uv((it.x / refSize.width).toDouble().coerceIn(0.0, Math.nextDown(1.0)), (it.y / refSize.height).toDouble().coerceIn(0.0, Math.nextDown(1.0))) }
        } else {
            Uv((x / size.width).toDouble().coerceIn(0.0, Math.nextDown(1.0)), (y / size.height).toDouble().coerceIn(0.0, Math.nextDown(1.0)))
        }
    }

    fun beginSubjectPress(x: Float, y: Float): PressMotion? {
        if (zoom.changing || proactivityMode == ProactivityMode.QUIET) return null
        val analyzer = observer ?: return null
        val frame = latest?.geometry ?: return null
        val origin = subjectPoint(x, y) ?: return null
        return PressMotion(origin, frame, SystemClock.elapsedRealtimeNanos()).also { analyzer.subjectPress.set(it) }
    }

    fun endSubjectPress(press: PressMotion) {
        observer?.subjectPress?.compareAndSet(press, null)
    }

    fun tapSubject(x: Float, y: Float) {
        val press = observer?.subjectPress?.getAndSet(null)
        val size = binding?.size ?: return
        if (zoom.changing) return
        val origin = subjectPoint(x, y) ?: return
        val geometry = latest?.geometry
        val tapUv = press?.resolve(SystemClock.elapsedRealtimeNanos(), geometry, origin) ?: origin
        val preview = if (geometry != null && tapUv != origin) {
            val ref = geometry.referenceSize
            FrameMapping(geometry, size).referenceToPreview(Point((tapUv.x * ref.width).toFloat(), (tapUv.y * ref.height).toFloat()))
        } else Point(x, y)
        focusOnPreviewPoint(preview.x, preview.y)
        if (proactivityMode == ProactivityMode.QUIET) {
            pendingTapPreview = preview
            render()
            handler.removeCallbacks(clearPendingTap)
            handler.postDelayed(clearPendingTap, 900L)
            return
        }
        recommend(origin, preview, press = press)
    }

    fun setPoseCoachActive(active: Boolean) {
        poseCoachOpen = active
        if (!active && poseFaceId != null) {
            val tap = observer?.tapMetering
            tap?.get()?.takeIf { it.id == poseFaceId }?.let { tap.compareAndSet(it, null) }
            poseFaceId = null
        }
        observer?.poseCoachActive = active
        render()
    }

    fun pickPoseFace(x: Float, y: Float): Boolean {
        if (!poseCoachOpen || run != null || zoom.changing) return false
        val sample = lastFaceSample ?: return false
        if (SystemClock.elapsedRealtimeNanos() - sample.capturedNs !in 0..RotationGuidance.FRESH_NS) return false
        val mapping = FrameMapping(sample.geometry, binding?.size ?: return false)
        val p = mapping.previewToReference(Point(x, y)) ?: return false
        val u = p.x.toDouble() / sample.geometry.referenceSize.width
        val v = p.y.toDouble() / sample.geometry.referenceSize.height
        val face = sample.trackedFaces.singleOrNull { u in it.box.left..it.box.right && v in it.box.top..it.box.bottom } ?: return false
        poseFaceId = face.id ?: return false
        observer?.tapMetering?.set(TapMetering(Uv(u, v), SystemClock.elapsedRealtimeNanos(), face.id))
        focusOnPreviewPoint(x, y)
        render()
        return true
    }

    private fun poseMemberIds(): Set<Int> {
        val target = run?.target ?: return setOfNotNull(poseFaceId)
        return target.groupFaceIds.ifEmpty { setOfNotNull(target.backgroundSource.subject?.id?.takeIf { it >= 0 }) }
    }

    fun latestCameraPose(): Pose? = poses?.latestAt(SystemClock.elapsedRealtimeNanos())

    /**
     * T2 Scene-Aware AI Pose Director: captures one clean upright JPEG frame without disturbing
     * active composition guidance and asks the VLM for 3-4 scene-specific pose options.
     */
    fun requestAiPoses(
        request: PoseSceneRequest,
        avoidCues: List<String>,
        onResult: (Result<AiPosePlan>) -> Unit,
    ) {
        val slot = observer?.poseRequests
        slot?.cancel("现场摆姿请求已被替换")
        val config = requests.config
        if (config.validationError(BuildConfig.DEBUG) != null) {
            onResult(Result.failure(IllegalStateException("未配置云端模型，当前使用离线摆姿词库")))
            return
        }
        if (slot == null || request.selection != poseSelection || binding?.lensFacing != lensFacing || request.front != (lensFacing == CameraSelector.LENS_FACING_FRONT)) {
            onResult(Result.failure(IllegalStateException("相机未就绪，请稍后重试")))
            return
        }
        val chat = VisionChat(config, request.deadlineNs)
        val timeout = Runnable { slot.finish(request, Result.failure(IllegalStateException("现场摆姿请求超时，请重试"))) }
        val remainingNs = request.deadlineNs - SystemClock.elapsedRealtimeNanos()
        handler.postDelayed(timeout, (remainingNs.coerceAtLeast(0L) + 999_999L) / 1_000_000L)
        slot.begin(request, send = { jpeg ->
            network.execute {
                if (slot.canContinue(request)) {
                    val result = runCatching {
                        chat.suggestPoses(jpeg, request.group, request.front, avoidCues).also {
                            check(it.group == request.group) { "摆姿建议与所选人群不符，请重试" }
                        }
                    }
                    main.execute { slot.finish(request, result) }
                }
            }
        }, complete = { result ->
            handler.removeCallbacks(timeout)
            if (result.isFailure) chat.cancel()
            if (Looper.myLooper() == Looper.getMainLooper()) onResult(result)
            else main.execute { onResult(result) }
        })
    }

    fun cancelAiPoses() { observer?.poseRequests?.cancel("现场摆姿请求已取消") }

    fun selectSubjectCandidate(candidateId: Int) {
        val picked = lastCandidates.firstOrNull { it.id == candidateId } ?: return
        val source = lastCandidateFrame ?: return
        if (binding == null || zoom.changing) return
        if (activeCandidateId != null && activeCandidateId != candidateId) {
            LumiTelemetry.recordSubjectReselected()
        }
        val obs = source.observation ?: return
        val selection = CandidateSelection(picked, obs, CandidateSelection.memberIds(picked, source), source.geometry)
        recommend(null, null, "正在重新确认 ${picked.id}·${picked.displayLabel}…", selection)
    }

    fun applySuggestedZoom() {
        val guide = run?.target ?: return
        val pose = poses?.latestAt(SystemClock.elapsedRealtimeNanos()) ?: return
        val lens = liveLens(guide.observation.lens) ?: return
        val targetZoom = guide.liveSuggestedZoom(pose, lens, zoom.ratio, latestShift) ?: return
        if (targetZoom in zoom.min..zoom.max) setZoom(targetZoom)
    }

    fun selectCloseupProposal(proposalId: String) {
        val proposal = latestCloseups.firstOrNull { it.id == proposalId } ?: return
        val sourceFrame = latestCloseupFrame ?: latest ?: return
        val source = sourceFrame.observation ?: return
        val guide = run?.target ?: return
        if (SystemClock.elapsedRealtimeNanos() - sourceFrame.capturedNs !in 0..RotationGuidance.FRESH_NS) return
        val face = guide.meteringFaces(source,sourceFrame.trackedFaces).singleOrNull() ?: return
        val locked = sourceFrame.trackedFaces.singleOrNull { it.box == face &&
            (guide.backgroundSource.subject?.id?.takeIf { id -> id >= 0 }?.let { id -> id == it.id } ?: true) } ?: return
        val target = RememberedComposition.closeup(sourceFrame, proposal.aimUv, proposal.targetZoom, zoom.ratio, locked) ?: return
        cancelRecommendation()
        selection = null
        latestShift = null
        latestStepProgress = null
        trackerLostSinceNs = null
        subjectLostNotified = false
        observer?.replaceSubject(target = target)
        val targetZoom = proposal.targetZoom.coerceIn(zoom.min, zoom.max)
        onRecommendationStatus(null)
        startGuide(target, "${proposal.kind.label} · 对准框中心")
        if (abs(zoom.ratio - targetZoom) > 0.1f) {
            setZoom(targetZoom)
        }
        onMessage("已切至 ${proposal.chipLabel}，将白点对准绿环拍摄")
    }

    fun recommend() = recommend(null, null, null)

    private fun recommend(tapUv: Uv?, tapPreview: Point?, statusOverride: String? = null,
        picked: CandidateSelection? = null, press: PressMotion? = null) {
        if (proactivityMode == ProactivityMode.QUIET) return
        if (binding == null || zoom.changing) return
        val now = SystemClock.elapsedRealtimeNanos()
        if (statusOverride == null) {
            proactiveTrigger.onManualOrCaptured(now, poses?.latestAt(now) ?: latest?.observation?.pose)
        }
        cancelRecommendation()
        if (picked == null) {
            run = null
            selection = null
            latestShift = null
            latestStepProgress = null
            stepSatisfiedSinceNs = null
            trackerLostSinceNs = null
            subjectLostNotified = false
            lastReadyState = false
            clearSubjectMetering()
            pendingTapPreview = tapPreview
            observer?.apply { watchPerson = false; replaceSubject() }
            render()
            lastCandidates = emptyList()
            lastCandidateFrame = null
            activeCandidateId = null
        }
        DebugSampleStore.beginScene()
        val token = requests.begin(now, tapUv, selection = picked)
        observer?.pendingFrame?.await(token, press)
        onRecommendationStatus(statusOverride ?: if (tapUv != null) "正在确认点选主体…" else "正在取景…")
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
        var advice = OnDeviceCompositionAdvisor.advise(
            frame = source,
            candidates = candidates,
            preset = presetSelection.preset,
            currentZoom = capturedZoom,
            zoomStops = zoomStops,
            tapUv = tapUv, preferredThird = presetSelection.thirdChoice, sideMemory = thirdSideMemory,
        ) ?: return false
        val candidateId = advice.candidateId ?: candidates.firstOrNull { it.userPicked }?.id ?: candidates.firstOrNull()?.id
        val measured = source.probedOutline?.takeIf { it.usedSeed == advice.subject.seed && it.outline?.bounds == advice.subject.bounds }
        var instantOutline = measured?.outline ?: SubjectOutline.instantBox(obs, advice.subject, pixels)
        val closeup = advice.closeupFallback(source, missingOutline = instantOutline == null)
        if (closeup != null) {
            val faceOutline = SubjectOutline.instantBox(obs, closeup.subject, pixels)
            if (faceOutline != null) {
                advice = closeup
                instantOutline = faceOutline
            }
        }
        if (instantOutline == null) return false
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
        val rawCategoryLabel = candidates.firstOrNull { it.id == candidateId }?.label
        val tracker = SubjectTracker.forGuidance(instantOutline, pixels, advice.subject.person, rawCategoryLabel,
            source.trackedFaces.singleOrNull { it.id == baseTarget.backgroundSource.subject?.id })
        activeCandidateId = candidateId
        lastCandidates = candidates
        lastCandidateFrame = source
        latestShift = null
        trackerLostSinceNs = if (tracker?.needsDetection == true) SystemClock.elapsedRealtimeNanos() else null
        subjectLostNotified = false
        observer?.replaceSubject(tracker, target = effectiveTarget)
        latestStepProgress = null
        stepSatisfiedSinceNs = null
        val subjectName = advice.subject.name
        selection = Selection(subjectName, source.geometry, obs, instantOutline)
        val caption = if (effectiveTarget.choice == advice.choice) {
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
        if (!requests.acceptsSnapshot(token, source.capturedNs, now)) {
            sample.close()
            return
        }
        if ((token.selection != null || token.tapUv != null) && sample.candidates.none { it.userPicked && !it.syntheticTap }) {
            sample.close()
            cancelRecommendation()
            onRecommendationStatus("未能在当前画面确认所选主体，请重新点选")
            render()
            return
        }
        val capturedZoom = appliedZoom
        val hasBaseline = try {
            val install = { applyOfflineBaseline(source, sample.candidates, sample.tapUv, capturedZoom) }
            token.selection?.confirm(source, sample.candidates, now, install) ?: install()
        } catch (t: Throwable) {
            Log.w("LumiCamera", "Offline baseline failed; continuing safely", t)
            false
        }
        if (!hasBaseline && token.selection != null) {
            sample.close()
            cancelRecommendation()
            onRecommendationStatus("未能确认所选主体的构图，请重新点选")
            return
        }
        if (!hasBaseline) {
            lastCandidateFrame = source
            lastCandidates = sample.candidates
        }
        LumiTelemetry.recordAiTriggered(hasBaseline)
        val firstAdviceMs = if (hasBaseline) {
            ((SystemClock.elapsedRealtimeNanos() - token.startedNs) / 1_000_000L).also {
                LumiTelemetry.recordFirstAdviceLatency(it)
            }
        } else null
        val cloudConfigured = token.config.validationError(BuildConfig.DEBUG) == null
        if (!cloudConfigured) {
            if (BuildConfig.DEBUG) {
                DebugSampleStore.saveAutoSample(
                    context = context,
                    encode = { sample.use { it.jpeg() } },
                    candidates = sample.candidates.map(source.axes::candidate),
                    selected = sample.candidates.firstOrNull { it.id == activeCandidateId }?.toSelectedSubject()?.map(source.axes),
                    firstAdviceMs = firstAdviceMs,
                )
            } else sample.close()
            requests.finish(token, SystemClock.elapsedRealtimeNanos())
            handler.removeCallbacks(timeout)
            call = null
            requestGeometry = null
            pendingCandidates = emptyList()
            pendingCandidateGeometry = null
            pendingTapPreview = null
            if (hasBaseline) {
                onRecommendationStatus(null)
            } else {
                onRecommendationStatus("没找到明确主体，长按画面选主角")
            }
            render()
            return
        }
        val capturedZoomStops = if (lensFacing == CameraSelector.LENS_FACING_FRONT) emptyList() else zoom.keyRatios
        val capturedFront = lensFacing == CameraSelector.LENS_FACING_FRONT
        val capturedPreset = presetSelection.preset
        val candidates = sample.candidates
        val userTapped = sample.tapUv != null
        val isPortraitContext = candidates.any { it.person } || source.faces.isNotEmpty()
        val preferencePrior = aestheticPrefs.read().promptPrior(isPortrait = isPortraitContext)
        val sessionMemoryHint = sessionMemory.promptSummary()
        val telemetry = currentTelemetry(source)
        val telemetrySummary = telemetry.promptSummary(exposureController.capabilities)
        val requestExposureAdvice = exposureController.exposureMode != ExposureControlMode.AUTO
        val requestFilterAdvice = filterController.shouldRequestAiFilterAdvice
        pendingFilterRequest = if (requestFilterAdvice) filterController.adviceRequest(telemetry) else null
        val capturedFilterPreset = filterController.manualPresetForPrompt
        val capturedRefRecipe = referenceController.currentRecipe
        val capturedRefJpeg = referenceController.compareJpeg
        val review = if (hasBaseline && capturedPreset == CompositionPreset.AUTO &&
            !requestExposureAdvice && !requestFilterAdvice && capturedRefRecipe == null && capturedRefJpeg == null) {
            PortraitReview.forLock(token.config.model, candidates, activeCandidateId)
        } else null
        val request = if (review != null) {
            val time = SystemClock.elapsedRealtimeNanos()
            requests.reviewPortrait(token, review, time)?.also {
                handler.removeCallbacks(timeout)
                handler.postDelayed(timeout, (it.deadlineNs - time) / 1_000_000L)
            } ?: run { sample.close(); return }
        } else token
        val task = VisionChat(request.config, request.deadlineNs)
        call = task
        requestGeometry = source.geometry
        if (!hasBaseline) {
            pendingCandidates = candidates
            pendingCandidateGeometry = source.geometry
        } else pendingTapPreview = null
        render()
        onRecommendationStatus(
            when {
                review != null -> null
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
                            jpeg, capturedPreset, candidates.map(source.axes::candidate), capturedZoomStops, capturedZoom,
                            preferencePrior, telemetrySummary, requestExposureAdvice,
                            capturedRefRecipe, capturedRefJpeg,
                            requestFilterAdvice, capturedFilterPreset,
                            sessionMemoryHint, FramingGeometry.feasibleChoices(source, candidates), review,
                        ).toPreview(source.axes, candidates)
                    )
                } catch (t: Throwable) {
                    Log.w("LumiCamera", "Cloud composition request failed", t)
                    Result.failure(if (t is Exception) t else RuntimeException(t))
                }
                val times = RequestTimes(token.config, token.startedNs, sentNs ?: now, SystemClock.elapsedRealtimeNanos(), firstAdviceMs, source.axes)
                main.execute select@{
                    if (requests.active != request) return@select
                    call = null
                    if (sentNs != null) {
                        onConnection(result.fold(ConnectionResult::fromReply) {
                            (it as? ModelFailure)?.kind ?: ConnectionResult.UNREACHABLE
                        })
                    }
                    val analyzer = observer
                    val reply = result.getOrNull()
                    val subject = reply?.subject?.takeIf { reply.decision is PlanResult.Accepted }
                    if (review != null && subject != null) {
                        // The network callback can land between camera observations. Verify once
                        // on the next confirmed frame or discard after one freshness window.
                        val verify = Runnable {
                            pendingReview?.let(handler::removeCallbacks)
                            pendingReview = null
                            finishRecommendation(request, source, result, times, null, sentJpeg, capturedFront,
                                capturedZoom, candidates.size, userTapped)
                        }
                        pendingReview = verify
                        handler.postDelayed(verify, RotationGuidance.FRESH_NS / 1_000_000L)
                    } else if (analyzer == null || subject == null) {
                        finishRecommendation(request, source, result, times, null, sentJpeg, capturedFront, capturedZoom, candidates.size, userTapped)
                    } else {
                        val queued = runCatching {
                            worker.execute {
                                val attempt = try {
                                    val group = (reply.decision as? PlanResult.Accepted)?.value?.candidate?.isGroup == true
                                    analyzer.selectDiagnosed(source, subject, allowBoxFallback = true, group = group)
                                } catch (t: Throwable) {
                                    Log.w("LumiCamera", "Subject segmentation unavailable", t)
                                    OutlineAttempt(null, "SEGMENTER_ERROR")
                                }
                                main.execute {
                                    finishRecommendation(request, source, result, times, attempt, sentJpeg, capturedFront, capturedZoom, candidates.size, userTapped)
                                }
                            }
                        }.isSuccess
                        if (!queued) {
                            finishRecommendation(request, source, result, times, OutlineAttempt(null, "SEGMENTER_EXECUTOR_CLOSED"), sentJpeg, capturedFront, capturedZoom, candidates.size, userTapped)
                        }
                    }
                }
            }
        }.isSuccess
        if (!dispatched) {
            sample.close()
        }
    }

    private fun applyPortraitReview(review: PortraitReview, source: SceneFrame, reply: ModelReply, nowNs: Long): String {
        val active = run ?: return "STALE_PORTRAIT"
        if (active.shutter.framingCommitted) return "SHOT_COMMITTED"
        val live = latest ?: return "STALE_PORTRAIT"
        val observation = live.observation ?: return "STALE_PORTRAIT"
        if (activeCandidateId != review.candidateId || lastCandidateFrame !== source ||
            live.subjectGeneration != observer?.subject?.generation) return "LOCK_CHANGED"
        if (presetSelection.preset != CompositionPreset.AUTO || !active.target.isOfflineBaseline ||
            live.geometry != source.geometry || captureAxes() != source.axes || zoom.changing) return "VIEW_CHANGED"
        if (subjectLostNotified || trackerLostSinceNs != null ||
            nowNs - live.capturedNs !in 0..RotationGuidance.FRESH_NS) return "STALE_PORTRAIT"
        val plan = (reply.decision as? PlanResult.Accepted)?.value ?: return "LOW_CONFIDENCE"
        val face = lastFaceSample?.takeIf { it.subjectGeneration == live.subjectGeneration &&
            nowNs - it.capturedNs in 0..RotationGuidance.FRESH_NS }?.let { frame ->
            frame.observation?.let { active.target.meteringMembers(it, frame.trackedFaces).singleOrNull() }
        }
        val choice = plan.choice ?: return "LOW_CONFIDENCE"
        review.rejection(choice, active.target.choice, latestShift, nowNs, face?.headEulerAngleY,
            live.geometry.mirrored, lastReadyState)?.let { return it }
        if (choice != active.target.choice) {
            val framing = if (choice == CompositionChoice.CENTER) PresetSelection(CompositionPreset.SYMMETRY)
                else PresetSelection(CompositionPreset.RULE_OF_THIRDS, choice)
            // Keep the exact live tracker, outline, manual preset and shutter. Only move the aim.
            val updated = active.target.withPreset(framing, observation.pose, observation.lens, latestShift)
            if (updated.choice != choice) return "SUBJECT_CROPPED"
            active.target = updated
            active.reason = plan.caption
            active.guidance.resetHold()
            return "ACCEPTED"
        }
        return "AGREED"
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
        token.portraitReview?.let { review ->
            val now = SystemClock.elapsedRealtimeNanos()
            val reply = result.getOrNull()
            val outcome = when {
                completion == RecommendationRequests.Completion.EXPIRED -> "EXPIRED"
                reply == null -> "REQUEST_FAILED"
                now - times.replied !in 0..RotationGuidance.FRESH_NS -> "STALE_PORTRAIT"
                else -> applyPortraitReview(review, source, reply, now)
            }
            val duration = (times.replied - times.sent).coerceAtLeast(0L) / 1_000_000L
            LumiTelemetry.recordCloudOutcome(outcome == "ACCEPTED" || outcome == "AGREED", duration)
            recordDecision(outcome, times, now)
            if (BuildConfig.DEBUG) {
                DebugSampleStore.saveAutoSample(context, sentJpeg, lastCandidates.map(source.axes::candidate),
                    lastCandidates.firstOrNull { it.id == review.candidateId }?.toSelectedSubject()?.map(source.axes),
                    reply?.rawContent, duration, times.firstAdviceMs)
            }
            render()
            return
        }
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
                if (BuildConfig.DEBUG) DebugSampleStore.saveAutoSample(context, sentJpeg, lastCandidates.map(source.axes::candidate),
                    lastCandidates.firstOrNull { it.id == activeCandidateId }?.toSelectedSubject()?.map(source.axes), firstAdviceMs = times.firstAdviceMs)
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
                onRecommendationStatus(if (problem == PlanProblem.UNCONFIRMED_OUTLINE) "没有确认到主体，请点选想拍的对象" else problem.notice)
            }
            render()
        }
        val outline = attempt?.outline
        val plan = when (val decision = reply.decision) {
            is PlanResult.Accepted -> if (outline != null && source.observation != null) {
                val autoPortrait = presetSelection.preset == CompositionPreset.AUTO &&
                    (decision.value.candidate?.isGroup == false || source.faces.size <= 1)
                decision.value.withAnchors(source, outline, autoPortrait).withMeasuredBounds(outline.bounds,
                    autoPortrait = autoPortrait,
                    currentZoom = capturedZoom, zoomStops = if (capturedFront) emptyList() else zoom.keyRatios,
                    source = source.observation, preferredChoice = presetSelection.activeThirdSide)
            } else decision.value
            is PlanResult.Rejected -> return reject(decision.problem)
        }
        if (reply.unconfirmedFallback) return reject(PlanProblem.UNCONFIRMED_OUTLINE)
        // A late refinement must not restart alignment during the current shot.
        if (hadOfflineBaseline && run?.shutter?.framingCommitted == true) {
            val now = SystemClock.elapsedRealtimeNanos()
            recordDecision("SHOT_COMMITTED", times, now)
            saveDiagnostic("SHOT_COMMITTED", times, now, sentJpeg, capturedFront, capturedZoom,
                source.observation, reply, null, attempt, candidateCount, userTapped)
            onRecommendationStatus(null)
            render()
            return
        }
        // Phase 3.2 honest low-confidence suppression: don't fabricate a drifting green ring when uncertain.
        if (plan.confidence < 0.40) {
            onRecommendationStatus("没看清主体，长按画面选主角")
            render()
            return
        }
        val baseTarget = when (val decision = RememberedComposition.recommended(source, plan, outline, capturedZoom)) {
            is PlanResult.Accepted -> decision.value
            is PlanResult.Rejected -> return reject(decision.problem)
        }
        // Apply AI filter suggestion before installing tracker/selection/exposure so any needed
        // PreviewFilterEffect bind runs before we populate the new guidance session.
        val filterRequest = pendingFilterRequest
        if (plan.filterSuggestion != null && filterRequest != null) {
            filterController.applyAiSuggestion(plan.filterSuggestion, currentTelemetry(), previewFilterEffect, filterRequest)
            syncFilterPreviewBinding()
        }
        val rawCategoryLabel = plan.candidateId?.let { cid -> lastCandidates.firstOrNull { it.id == cid }?.label }
        val subjectTracker = if (outline != null && source.pixels != null) {
            SubjectTracker.forGuidance(outline, source.pixels, plan.subject.person, rawCategoryLabel,
                source.trackedFaces.singleOrNull { it.id == baseTarget.backgroundSource.subject?.id })
        } else null
        val stepDir = plan.stepDirection
        val step = if (stepDir != null && outline != null && source.pixels != null) {
            ParallaxStepTracker.from(stepDir, outline, source.pixels, source.axes)
        } else null
        val activePreset = presetSelection.preset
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
        val cloudLatencyMs = (times.replied - times.sent).coerceAtLeast(0L) / 1_000_000L
        if (!hadOfflineBaseline) {
            LumiTelemetry.recordFirstAdviceLatency((decided - token.startedNs).coerceAtLeast(0L) / 1_000_000L)
        }
        LumiTelemetry.recordCloudOutcome(
            succeeded = true,
            latencyMs = cloudLatencyMs,
        )
        if (BuildConfig.DEBUG) {
            DebugSampleStore.saveAutoSample(
                context = context,
                jpeg = sentJpeg,
                candidates = lastCandidates.map(source.axes::candidate),
                selected = plan.subject.map(source.axes),
                cloudReply = reply.rawContent,
                cloudLatencyMs = cloudLatencyMs,
                firstAdviceMs = times.firstAdviceMs,
            )
        }
        recordDecision("ACCEPTED", times, decided)
        saveDiagnostic("ACCEPTED", times, decided, sentJpeg, capturedFront, capturedZoom, source.observation, reply, null, attempt, candidateCount, userTapped)
        if (BuildConfig.DEBUG) Log.i("LumiRecommendation", token.config.safeText("aimPoint=(${plan.aimPoint.x},${plan.aimPoint.y}) " +
            "confidence=${plan.confidence} alreadyGood=${plan.alreadyGood} zoom=${plan.suggestedZoom} candidate=${plan.candidateId} reason=" + plan.reason))
        onRecommendationStatus(null)
        val safeName = token.config.safeText(reply.name)
        val caption = if (effectiveTarget.choice == plan.choice) token.config.safeText(plan.caption)
            else effectiveTarget.choice?.let { "$safeName·${it.label}" } ?: token.config.safeText(plan.caption)
        val analyzer = observer ?: return
        val shutter = run?.shutter ?: GuideShutter(++guideSerial)
        fun install(shift: TrackedShift?) {
            installRefinement = null
            if (shutter.framingCommitted) {
                analyzer.refinement = null
                recordDecision("SHOT_COMMITTED", times, SystemClock.elapsedRealtimeNanos())
                return
            }
            activeCandidateId = plan.candidateId
            latestShift = shift
            trackerLostSinceNs = if (shift == null && subjectTracker?.needsDetection == true) decided else null
            // The baseline can be lost between accepting the reply and matching its replacement.
            if (subjectLostNotified) onRecommendationStatus(null)
            subjectLostNotified = false
            selection = Selection(safeName, source.geometry, source.observation, outline)
            analyzer.replaceSubject(subjectTracker, step, effectiveTarget)
            latestStepProgress = stepDir?.let { StepProgress(it, 0f, satisfied = false) }
            stepSatisfiedSinceNs = null
            if (exposureController.onAiExposureReceived(plan.exposureSuggestion, proactivityMode)) applyExposureToHardware()
            publishExposureState()
            startGuide(effectiveTarget, caption, safeName, shutter) {
                recordDecision("ACCEPTED", times, decided, SystemClock.elapsedRealtimeNanos())
            }
        }
        val rebased = if (hadOfflineBaseline && trackerLostSinceNs == null && lastCandidateFrame === source) {
            reanchorShift(activeCandidateId, plan.candidateId, run?.target?.outline, outline,
                latest?.observation, latestShift, decided)
        } else null
        if (rebased != null || !hadOfflineBaseline) {
            if (rebased != null) subjectTracker?.seed(rebased)
            install(rebased)
        } else {
            // Continue analyzing and displaying the baseline while the new subject earns its own first match.
            analyzer.refinement = TrackingSubject(analyzer.subject.generation, subjectTracker, step, effectiveTarget)
            installRefinement = ::install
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
            axes = times.axes,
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

    private data class RequestTimes(val config: ModelConfig, val tap: Long, val sent: Long, val replied: Long, val firstAdviceMs: Long?, val axes: com.lumi.camera.vision.CaptureAxes)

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
        pendingReview?.let(handler::removeCallbacks)
        pendingReview = null
        installRefinement = null
        observer?.refinement = null
        pendingFilterRequest = null
        invalidateFilterScene()
        requests.cancel()
        observer?.pendingFrame?.await(null)
        handler.removeCallbacks(timeout)
        call?.cancel()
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
            // If user zoomed drastically (>2x or <0.5x) away from a large anchored box (e.g. 6.2x -> 2x),
            // clear stale guidance instead of shrinking an old full-screen box into a narrow strip.
            val activeRun = run
            val anchorOutline = activeRun?.target?.outline
            if (activeRun != null && anchorOutline != null) {
                val anchorFx = anchorOutline.sourceObservation.lens.fx.coerceAtLeast(1e-3)
                val currentFx = liveLens(anchorOutline.sourceObservation.lens)?.fx ?: anchorFx
                val ratioShift = (currentFx / anchorFx).toFloat()
                val ob = anchorOutline.bounds
                val anchorArea = (ob.right - ob.left) * (ob.bottom - ob.top)
                if (anchorArea > 0.55 && (ratioShift > 2.0f || ratioShift < 0.5f)) {
                    run = null
                    invalidateFilterScene()
                    selection = null
                    latestShift = null
                    trackerLostSinceNs = null
                    subjectLostNotified = false
                    observer?.apply { watchPerson = false; replaceSubject() }
                    onRecommendationStatus(null)
                    onMessage("焦段变化较大，请重新点击 AI 构图")
                }
            }
            render()
        }, main)
    }

    fun confirmBackground(guideId: Long) {
        val active = run?.takeIf { it.shutter.id == guideId } ?: return
        active.backgroundConfirmed = true
        render()
    }

    fun setAutoCountdown(guideId: Long, countingDown: Boolean) {
        run?.shutter?.takeIf { it.id == guideId }?.countingDown = countingDown
    }

    fun autoShutterAction(guideId: Long): PermittedShot? {
        render()
        val currentGuide = run?.takeIf { it.shutter.id == guideId } ?: return null
        fun ready() = lastReadyState && (currentGuide.portrait == null ||
            (trackerLostSinceNs == null && currentGuide.portrait.ready(SystemClock.elapsedRealtimeNanos())))
        return currentGuide.shutter.reserve(ready(), stillReady = {
            render()
            run === currentGuide && ready()
        }, start = { result ->
            save(automatic = true) { started ->
                result(started)
                render()
            }
        })
    }

    fun save(onAdmission: (Boolean) -> Unit) = save(automatic = false, onAdmission)

    private fun save(automatic: Boolean, onAdmission: (Boolean) -> Unit) {
        val admission = CaptureAdmission(onAdmission)
        val submitted = try {
            submitCapture(automatic) { started -> main.execute { admission.finish(started) } }
        } catch (error: RuntimeException) {
            Log.w("LumiCamera", "Unable to start capture", error)
            onMessage("快门未能启动，请重试。")
            false
        }
        if (!submitted) admission.finish(false)
    }

    private fun submitCapture(automatic: Boolean, report: (Boolean) -> Unit): Boolean {
        if (zoom.changing) return false
        val photo = capture ?: return false
        val now = SystemClock.elapsedRealtimeNanos()
        val capturePose = poses?.latestAt(now) ?: latest?.observation?.pose
        val captureLens = liveLens(run?.target?.observation?.lens ?: latest?.observation?.lens)
        val captureRotation = deviceSurfaceRotation
        val captureRoll = poses?.effectiveRollDeg(capturePose, captureRotation)
        val captureReady = lastReadyState
        val captureReason = run?.reason ?: selection?.name
        val captureChoice = run?.target?.choice
        val capturePreset = presetSelection.preset
        val captureKind = run?.target?.let { target ->
            when {
                target.outline?.person == true -> PhotoSceneKind.PORTRAIT
                target.framing.anchors?.scale == ShotScale.SCENERY -> PhotoSceneKind.LANDSCAPE
                target.outline != null -> PhotoSceneKind.STILL_LIFE
                else -> null
            }
        }
        val captureSubjectName = run?.subjectName ?: selection?.name
        val captureZoom = zoom.ratio
        val captureLuma = latest?.meanLuma
        val meteringTap = observer?.tapMetering?.get()
        val measuredFrame = latest?.takeIf { now - it.capturedNs in 0..RotationGuidance.FRESH_NS &&
            it.subjectGeneration == observer?.subject?.generation && (meteringTap == null || meteringTap.started == it.meteringTapNs) }
        val captureCue = measuredFrame?.lumaStats?.headLine?.takeIf { run != null }
            ?.let { DirectorCue(DirectorCategory.FRAMING, it.tip) }
            ?: run?.target?.directorCue?.takeUnless { it == DirectorCue.HEAD_HORIZON }
        val captureClutter = measuredFrame?.backgroundClutter
        val captureFaceBox = measuredFrame?.meteredFaces?.let { it.singleOrNull() ?: SubjectCandidates.unionOf(it) }
        val lockedTarget = run?.target
        val allowReviewDetection = lockedTarget == null && meteringTap == null
        val needsFace = lockedTarget?.backgroundSource?.subject?.let {
            lockedTarget.outline?.person != false && it.id != RememberedComposition.BODY_OUTLINE_ID
        } == true
        val captureBounds = when {
            needsFace && captureFaceBox == null -> null
            lockedTarget != null && capturePose != null && captureLens != null ->
                lockedTarget.liveSubjectBounds(capturePose, captureLens, latestShift) ?: captureFaceBox
            else -> captureFaceBox ?: selection?.outline?.bounds
        }
        val captureLightTag = latest?.lumaStats?.lightGuidance?.position?.name
        val captureSubjectVsBgDiff = measuredFrame?.lumaStats?.subjectVsBgDiff
        val captureHighlightClip = latest?.lumaStats?.highlightClipPct
        val captureShadowClip = latest?.lumaStats?.shadowClipPct
        val captureIsPortrait = captureFaceBox != null || run?.target?.outline?.person == true
        val captureFilterId = filterController.state.resolvedPreset.id
        val capturePoseCue = run?.target?.referenceGuidance?.poseCue
        val captureUnresolvedStep = run?.target?.stepDirection != null && latestStepProgress?.satisfied != true
        val previewUnavailable = previewFilterEffect == null && !filterController.activeGrade.isIdentity
        val presented = previewFilterEffect?.shutterFrame() ?: PresentedFilterFrame()
        val activeGrade = presented.grade
        val activeAspect = aspectRatio
        val frontMirror = lensFacing == CameraSelector.LENS_FACING_FRONT
        photo.targetRotation = captureRotation
        photo.flashMode = if (hasFlashUnit) confirmedFlash.toImageCaptureFlashMode() else ImageCapture.FLASH_MODE_OFF

        val viewSize = binding?.size ?: return false
        val captureInfo = photo.resolutionInfo
        val relativeRotation = (captureRotation - (binding?.rotation ?: 0) + 4) % 4
        val captureGuide = run
        val portrait = captureGuide?.portrait?.takeIf { automatic }?.let {
            val group = captureGuide.target.backgroundSource.subject?.id == RememberedComposition.GROUP_FACE_ID
            it.reference(now, latest?.pixels, relativeRotation, group) ?: return false
        }
        val autoCheck = if (automatic) {
            val objectReference = if (portrait == null && captureGuide?.target?.outline?.person == false &&
                captureBounds != null) {
                latest?.takeIf { now - it.capturedNs in 0..RotationGuidance.FRESH_NS }?.pixels?.let {
                    PortraitReference.sample(captureBounds, it, relativeRotation)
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
        val shotViewport = if (captureInfo != null) {
            val rect = captureInfo.cropRect
            ShotViewport.fromOutput(relativeRotation, rect.width(), rect.height(), captureInfo.rotationDegrees, activeAspect)
        } else ShotViewport.fromOutput(relativeRotation, viewSize.width, viewSize.height, relativeRotation * 90, activeAspect)
        val captureWallTimeMs = System.currentTimeMillis()
        val shutterStartedMs = SystemClock.elapsedRealtime()
        val shot = shotOrder.shutter()
        fun finishSaved(uri: Uri?, filterSaveMs: Long? = null, filterApplied: Boolean = false) {
            if (uri != null) app.galleryChange.value = uri
            val shutterElapsedMs = (SystemClock.elapsedRealtime() - shutterStartedMs).coerceAtLeast(0L)
            LumiTelemetry.recordCapture(
                wasReady = captureReady,
                shutterLatencyMs = shutterElapsedMs,
                filterSaveMs = filterSaveMs,
            )
            aestheticPrefs.recordComposition(
                choice = captureChoice,
                zoomRatio = captureZoom,
                isPortrait = captureIsPortrait,
                filterId = if (filterApplied) activeGrade.lutPresetId ?: captureFilterId else FilterPreset.ORIGINAL.id,
                photoKey = uri?.toString(),
            )
            if (disposed) return
            if (previewUnavailable) onMessage("此设备当前无法预览滤镜，已按取景保存原色照片。")
            if (uri != null) {
                if (!shotOrder.accept(shot)) return
                proactiveTrigger.onManualOrCaptured(SystemClock.elapsedRealtimeNanos(), capturePose)
                val review = PostShotRecrop.buildReview(
                    photoUri = uri,
                    capturedAtMs = captureWallTimeMs,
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
                    output = shotViewport, selectedKind = captureKind, choice = captureChoice, preset = capturePreset,
                    allowReviewDetection = allowReviewDetection,
                    subjectVsBgDiff = captureSubjectVsBgDiff,
                    highlightClipPct = captureHighlightClip,
                    shadowClipPct = captureShadowClip,
                )
                sessionMemory.record(
                    SessionShotRecord(
                        capturedAtMs = shutterStartedMs,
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
            val slot = app.capturePipeline.reserve()
            if (slot == null) {
                onMessage("正在处理前几张照片，请稍候…")
                return false
            }
            val callback = object : ImageCapture.OnImageCapturedCallback() {
                override fun onCaptureStarted() {
                    if (autoCheck == null) report(true)
                }
                override fun onCaptureSuccess(image: ImageProxy) {
                    if (autoCheck == null) report(true)
                    val geometry: FrameGeometry
                    val bytes = try {
                        val rect = image.cropRect
                        geometry = FrameGeometry(
                            Extent(image.width, image.height), Crop(rect.left, rect.top, rect.right, rect.bottom),
                            image.imageInfo.rotationDegrees, frontMirror,
                        )
                        val buffer = image.planes[0].buffer
                        ByteArray(buffer.remaining()).also { buffer.get(it) }
                    } catch (error: Throwable) {
                        slot.cancel()
                        report(false)
                        Log.w("LumiCamera", "Unable to copy captured JPEG", error)
                        main.execute { if (!disposed) onMessage("未能读取拍摄数据，请重试。") }
                        return
                    } finally {
                        image.close()
                    }
                    var rejected = false
                    val accepted = slot.save(
                        work = {
                            val filterStartMs = SystemClock.elapsedRealtime()
                            val saved = PhotoFilterRenderer.saveFilteredJpeg(
                                context = app,
                                jpegBytes = bytes,
                                grade = activeGrade,
                                frame = geometry,
                                aspectRatio = activeAspect,
                                capturedAtMs = captureWallTimeMs,
                                grainSeed = presented.grainSeed,
                                acceptFrame = autoCheck?.let { check ->
                                    { bitmap -> check.accepts(bitmap).also { rejected = !it } }
                                },
                            )
                            saved to (SystemClock.elapsedRealtime() - filterStartMs).coerceAtLeast(0L)
                        },
                        onComplete = { outcome ->
                            val saved = outcome?.first
                            val filterMs = outcome?.second
                            if (autoCheck != null) report(saved != null)
                            if (saved != null) {
                                if (!disposed && !activeGrade.isIdentity && !saved.filterApplied) {
                                    onMessage("滤镜渲染失败，已保存原色照片（${saved.width}×${saved.height}）。")
                                } else if (!disposed && saved.sampled) {
                                    onMessage("照片已保存（${saved.width}×${saved.height}）")
                                }
                                finishSaved(saved.uri, filterMs, saved.filterApplied)
                            } else if (rejected) {
                                explainRejection()
                            } else if (!disposed) {
                                onMessage("保存失败，请检查相册权限和存储空间。")
                            }
                        },
                    )
                    if (!accepted) {
                        report(false)
                        main.execute { if (!disposed) onMessage("照片保存失败。") }
                    }
                }

                override fun onError(exception: ImageCaptureException) {
                    report(false)
                    slot.cancel()
                    Log.w("LumiCamera", "Filtered capture failed", exception)
                    main.execute { if (!disposed) onMessage("保存失败，请检查相册权限和存储空间。") }
                }
            }
            try {
                photo.takePicture(app.jpegCopyExecutor, callback)
            } catch (error: RuntimeException) {
                slot.cancel()
                Log.w("LumiCamera", "Unable to start filtered capture", error)
                onMessage("快门未能启动，请重试。")
                return false
            }
            return true
        }

        val displayName = "Lumi_${captureWallTimeMs}.jpg"
        val values = ContentValues().apply {
            put(MediaStore.Images.Media.DATE_TAKEN, captureWallTimeMs)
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
        if (autoCheck != null) {
            autoCheck.captureJpeg(app, photo, metadata, values, main, app.capturePipeline) { outcome ->
                val uri = outcome.getOrNull()
                report(uri != null)
                if (uri != null) finishSaved(uri)
                else if (outcome.isSuccess) explainRejection()
                outcome.exceptionOrNull()?.let {
                    Log.w("LumiCamera", "Automatic capture failed", it)
                    if (!disposed) onMessage("保存失败，请检查相册权限和存储空间。")
                }
            }
            return true
        }
        val output = ImageCapture.OutputFileOptions.Builder(context.contentResolver,
            MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values)
            .setMetadata(metadata)
            .build()
        photo.takePicture(output, main, object : ImageCapture.OnImageSavedCallback {
            override fun onCaptureStarted() = report(true)
            override fun onImageSaved(result: ImageCapture.OutputFileResults) {
                report(true)
                finishSaved(result.savedUri)
            }
            override fun onError(exception: ImageCaptureException) {
                report(false)
                Log.w("LumiCamera", "Save failed", exception)
                if (!disposed) onMessage("保存失败，请检查相册权限和存储空间。")
            }
        })
        return true
    }

    private fun releaseBinding(preserveExposure: Boolean = false) {
        lastFaceSample = null
        faceContrast.clear()
        lastPortraitEvidenceNs = -1L
        lastMeterRegions = emptyList()
        poseFaceId = null
        poseSelection = PoseSelection(poseSelection.generation + 1)
        observer?.poseRequests?.close()
        zoomObserver?.let { camera?.cameraInfo?.zoomState?.removeObserver(it) }
        zoomObserver = null
        torchObserver?.let { camera?.cameraInfo?.torchState?.removeObserver(it) }
        torchObserver = null
        // Unbinding all use cases releases the torch. Discard callbacks from this binding.
        torchRequests.invalidate()
        torchPending = false
        confirmedFlash = FlashOption.OFF
        zoomGeneration++
        zoomSinceNs = 0L
        logZoomFrame = true
        camera = null
        hasFlashUnit = false
        exposureController.releaseHardware(preserveExposure)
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
        readings = FocalReadings()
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
        publishViewfinder(Viewfinder())
    }

    fun dispose() {
        disposed = true
        referenceController.dispose()
        owner.lifecycle.removeObserver(this)
        view.removeOnLayoutChangeListener(layout)
        displays.unregisterDisplayListener(this)
        releaseBinding()
        app.saveQueueState.removeObserver(queueObserver)
        worker.shutdown()
        network.shutdown()
    }

    companion object {
        private const val ZOOM_SETTLE_NS = 260_000_000L
        private const val STEP_SATISFIED_DISPLAY_NS = 1_200_000_000L
        private const val PREVIEW_WATCHDOG_MS = 2_500L
    }
}
