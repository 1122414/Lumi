package com.lumi.camera.ui

import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import android.content.Intent
import android.graphics.BitmapFactory
import android.graphics.Color as AndroidColor
import android.net.Uri
import android.os.Bundle
import android.provider.Settings
import android.view.HapticFeedbackConstants
import android.view.KeyEvent
import android.view.OrientationEventListener
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.camera.view.PreviewView
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectTransformGestures
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.Dialog
import com.lumi.camera.BuildConfig
import com.lumi.camera.update.AppUpdater
import com.lumi.camera.update.ReleaseInfo
import com.lumi.camera.update.UpdateCheckResult
import com.lumi.camera.camera.CameraControlsUiState
import com.lumi.camera.camera.CameraPermissions
import com.lumi.camera.camera.PermittedShot
import com.lumi.camera.camera.CameraSession
import com.lumi.camera.camera.CandidateOverlay
import com.lumi.camera.camera.CaptureAspectRatio
import com.lumi.camera.camera.CaptureQueueState
import com.lumi.camera.camera.CloseupOverlay
import com.lumi.camera.camera.DeviceOrientationHelper
import com.lumi.camera.camera.ExposureControlMode
import com.lumi.camera.camera.ExposureSolver
import com.lumi.camera.camera.ShutterSession
import com.lumi.camera.camera.FlashOption
import com.lumi.camera.camera.LiveTelemetry
import com.lumi.camera.camera.NativeProcessingMode
import com.lumi.camera.camera.NativeProcessingUiState
import com.lumi.camera.camera.Point
import com.lumi.camera.camera.TimerOption
import com.lumi.camera.camera.Viewfinder
import com.lumi.camera.camera.ViewfinderLens
import com.lumi.camera.camera.ViewfinderZoom
import com.lumi.camera.filter.FilterAdjuster
import com.lumi.camera.filter.FilterPreset
import com.lumi.camera.filter.FilterSelectionMode
import com.lumi.camera.filter.FilterThumbnailRenderer
import com.lumi.camera.filter.FilterUiState
import com.lumi.camera.gallery.GalleryPhotoItem
import com.lumi.camera.gallery.GalleryQueries
import com.lumi.camera.gallery.LumiGalleryStore
import com.lumi.camera.guidance.PoseGuidance
import com.lumi.camera.observability.LumiCrashGuard
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import com.lumi.camera.observability.DebugSampleStore
import com.lumi.camera.observability.DiscomfortTag
import com.lumi.camera.observability.LumiTelemetry
import com.lumi.camera.shotplan.CompositionChoice
import com.lumi.camera.shotplan.AiPosePlan
import com.lumi.camera.shotplan.CompositionPreset
import com.lumi.camera.shotplan.ConnectionResult
import com.lumi.camera.shotplan.ModelConfig
import com.lumi.camera.shotplan.ModelConfigStore
import com.lumi.camera.shotplan.PoseSilhouette
import com.lumi.camera.shotplan.PoseCatalog
import com.lumi.camera.shotplan.PoseScene
import com.lumi.camera.shotplan.SelectedPosePlan
import com.lumi.camera.shotplan.PoseSceneRequest
import com.lumi.camera.shotplan.PoseSubjectGroup
import com.lumi.camera.shotplan.PresetSelection
import com.lumi.camera.shotplan.ProactivityMode
import com.lumi.camera.shotplan.ReferenceGuidance
import com.lumi.camera.shotplan.SubjectCandidates
import com.lumi.camera.vision.PostShotRecrop
import com.lumi.camera.vision.PostShotReview
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.math.abs

private enum class BottomTray {
    NONE,
    FILTER,
    EXPOSURE,
    POSE,
}

internal fun consumeVolumeShutter(repeatCount: Int?, shutter: (() -> Boolean)?) =
    repeatCount == 0 && shutter?.invoke() == true

internal class OrientationLifecycle(private val enable: () -> Unit, private val disable: () -> Unit) :
    DefaultLifecycleObserver {
    override fun onResume(owner: LifecycleOwner) = enable()
    override fun onPause(owner: LifecycleOwner) = disable()
    override fun onStop(owner: LifecycleOwner) = disable()
}

class MainActivity : ComponentActivity() {
    private var allowed by mutableStateOf(false)
    private var requested by mutableStateOf(false)
    private var session: CameraSession? = null
    internal var hardwareShutterHandler: (() -> Boolean)? = null
    private var pendingShutter: ((Boolean) -> Unit)? = null
    private val permissions = CameraPermissions(this, { granted ->
        allowed = granted
        requested = true
    }, { granted ->
        val shutter = pendingShutter
        pendingShutter = null
        shutter?.invoke(granted)
        if (!granted) notifyUser("未获准写入系统相册。请在系统设置中允许存储权限后重试。")
    })

    override fun onKeyDown(keyCode: Int, event: KeyEvent?): Boolean {
        if (keyCode == KeyEvent.KEYCODE_VOLUME_UP || keyCode == KeyEvent.KEYCODE_VOLUME_DOWN) {
            if (consumeVolumeShutter(event?.repeatCount, hardwareShutterHandler)) return true
        }
        return super.onKeyDown(keyCode, event)
    }

    override fun onResume() {
        super.onResume()
        allowed = permissions.hasCamera()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        requested = savedInstanceState?.getBoolean("requested") ?: false
        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.dark(AndroidColor.TRANSPARENT),
            navigationBarStyle = SystemBarStyle.dark(AndroidColor.TRANSPARENT),
        )
        setContent {
            val store = remember { ModelConfigStore(applicationContext) }
            MaterialTheme(
                colorScheme = darkColorScheme(
                    primary = LumiColors.Ivory,
                    onPrimary = LumiColors.IvoryInk,
                    background = LumiColors.Obsidian,
                    surface = LumiColors.SurfaceDark,
                ),
            ) {
                Box(
                    Modifier
                        .fillMaxSize()
                        .background(LumiColors.Obsidian),
                ) {
                    if (allowed) {
                        val initial by produceState<ModelConfig?>(null, store) {
                            value = withContext(Dispatchers.IO) { store.read() }
                        }
                        initial?.let {
                            CameraScreen(
                                this@MainActivity,
                                store,
                                it,
                                { session = it },
                                { action ->
                                    if (pendingShutter == null) {
                                        pendingShutter = action
                                        permissions.requestAlbum()
                                    } else action(false)
                                },
                                ::notifyUser,
                            )
                        }
                    } else {
                        Box(Modifier.fillMaxSize().safeDrawingPadding()) {
                            CameraPermissionGate(
                                requested = requested,
                                onRequestPermission = permissions::requestCamera,
                                onOpenSettings = {
                                    startActivity(Intent(
                                        Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                                        Uri.fromParts("package", packageName, null),
                                    ))
                                },
                            )
                        }
                    }
                }
            }
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        outState.putBoolean("requested", requested)
        super.onSaveInstanceState(outState)
    }

    private fun notifyUser(text: String) = Toast.makeText(this, text, Toast.LENGTH_SHORT).show()
}

@Composable
private fun CameraScreen(
    owner: MainActivity,
    store: ModelConfigStore,
    initial: ModelConfig,
    onSession: (CameraSession?) -> Unit,
    onShoot: ((Boolean) -> Unit) -> Unit,
    onMessage: (String) -> Unit,
) {
    val context = LocalContext.current
    val hostView = LocalView.current
    val preview = remember(context) {
        PreviewView(context).apply {
            implementationMode = PreviewView.ImplementationMode.COMPATIBLE
            scaleType = PreviewView.ScaleType.FILL_CENTER
        }
    }
    val uiPrefs = remember(context) {
        context.getSharedPreferences("lumi_ui_prefs", android.content.Context.MODE_PRIVATE)
    }

    var frame by remember { mutableStateOf(Viewfinder()) }
    var paintRing by remember { mutableStateOf<Point?>(null) }
    var bound by remember { mutableStateOf(false) }
    var zoom by remember { mutableStateOf(ViewfinderZoom()) }
    var lens by remember { mutableStateOf(ViewfinderLens()) }
    var presetSelection by remember { mutableStateOf(PresetSelection()) }
    var recommendationStatus by remember { mutableStateOf<String?>(null) }
    var config by remember { mutableStateOf(initial) }
    val configured = remember(config) { config.validationError(BuildConfig.DEBUG) == null }
    var lastFailed by remember { mutableStateOf(store.lastFailed) }

    var modelSettingsOpen by remember { mutableStateOf(false) }
    var debugTriageOpen by remember { mutableStateOf(false) }
    var cameraSettingsOpen by remember { mutableStateOf(false) }
    var privacyHealthOpen by remember { mutableStateOf(false) }
    var firstLaunchConsentOpen by remember { mutableStateOf(!PrivacyConsentStore.hasAccepted(context)) }
    var onboardingFlow by remember { mutableStateOf(OnboardingStore.load(context)) }
    val onboardingAnchors = remember { mutableStateMapOf<OnboardingTarget, Rect>() }
    fun updateOnboarding(next: OnboardingFlow) {
        onboardingFlow = next
        OnboardingStore.save(context, next)
    }
    var aiMenuOpen by remember { mutableStateOf(false) }
    var diagnosticOpen by remember { mutableStateOf(false) }
    var quickControlsOpen by remember { mutableStateOf(false) }
    var subjectPickerOpen by remember { mutableStateOf(false) }
    var activeTray by remember { mutableStateOf(BottomTray.NONE) }
    var showGrid by remember { mutableStateOf(uiPrefs.getBoolean("show_grid", false)) }
    var showPoseSilhouette by remember { mutableStateOf(uiPrefs.getBoolean("show_pose_silhouette", true)) }
    var preferredSinglePoseGroup by remember {
        mutableStateOf(PoseSubjectGroup.parse(uiPrefs.getString("pose_group", null)) ?: PoseSubjectGroup.FEMALE)
    }
    var manualPoseGroup by remember { mutableStateOf<PoseSubjectGroup?>(null) }
    var manualPoseScene by remember { mutableStateOf<PoseScene?>(null) }
    var poseIndex by remember { mutableIntStateOf(0) }
    var useCloudPoseCue by remember { mutableStateOf(true) }

    var proactivityMode by remember {
        mutableStateOf(ProactivityMode.fromWire(uiPrefs.getString("proactivity_mode", null)))
    }
    var exposureMode by remember {
        mutableStateOf(ExposureControlMode.fromWire(uiPrefs.getString("exposure_mode", null)))
    }
    var nativeProcessingMode by remember {
        mutableStateOf(NativeProcessingMode.fromWire(uiPrefs.getString("native_processing_mode", null)))
    }
    val initialFlash = remember {
        FlashOption.fromWire(uiPrefs.getString("flash_option", null)).let {
            if (it == FlashOption.TORCH) FlashOption.OFF else it
        }
    }
    val initialAspectRatio = remember {
        CaptureAspectRatio.fromWire(uiPrefs.getString("aspect_ratio", null))
    }
    var timerOption by remember {
        mutableStateOf(TimerOption.fromWire(uiPrefs.getString("timer_option", null)))
    }
    var controlsState by remember {
        mutableStateOf(CameraControlsUiState(flash = initialFlash, aspectRatio = initialAspectRatio))
    }
    var deviceBucketDeg by remember { mutableIntStateOf(0) }
    val uiIconRotation by animateFloatAsState(
        targetValue = DeviceOrientationHelper.toUiIconRotation(deviceBucketDeg),
        animationSpec = tween(220),
        label = "gravity icon rotation",
    )
    var focusTap by remember { mutableStateOf<FocusTapState?>(null) }
    var evDragActive by remember { mutableStateOf(false) }
    var viewfinderWidthPx by remember { mutableFloatStateOf(0f) }
    var viewfinderHeightPx by remember { mutableFloatStateOf(0f) }
    var countdownSession by remember { mutableStateOf<ShutterSession?>(null) }
    var countdownRemaining by remember { mutableIntStateOf(0) }
    var shutterFlashAlpha by remember { mutableFloatStateOf(0f) }
    val scope = rememberCoroutineScope()
    val initialFilterMode = remember {
        FilterSelectionMode.fromWire(uiPrefs.getString("filter_mode", null))
    }
    val initialFilterPreset = remember {
        FilterPreset.fromId(uiPrefs.getString("filter_preset", null)) ?: FilterPreset.ORIGINAL
    }
    val initialFilterIntensity = remember {
        uiPrefs.getFloat("filter_intensity", FilterAdjuster.DEFAULT_INTENSITY).coerceIn(0f, 1f)
    }
    val initialFilterAiAdaptive = remember {
        uiPrefs.getBoolean("filter_ai_adaptive", true)
    }

    var nativeProcessingState by remember {
        mutableStateOf(NativeProcessingUiState(mode = nativeProcessingMode))
    }
    var filterState by remember {
        mutableStateOf(
            FilterUiState(
                mode = initialFilterMode,
                selectedPreset = initialFilterPreset,
                intensity = initialFilterIntensity,
                aiAdaptiveEnabled = initialFilterAiAdaptive,
                resolvedPreset = initialFilterPreset,
            ),
        )
    }
    var exposureState by remember { mutableStateOf(ExposureUiState(mode = exposureMode)) }
    var referenceState by remember { mutableStateOf(ReferenceUiState()) }
    var referenceDialogOpen by remember { mutableStateOf(false) }
    var updateDialogOpen by remember { mutableStateOf(false) }
    var availableUpdate by remember { mutableStateOf<ReleaseInfo?>(null) }
    var lastReview by remember { mutableStateOf<PostShotReview?>(null) }
    var activeReviewDialogTarget by remember { mutableStateOf<PostShotReview?>(null) }
    var reviewBannerVisible by remember { mutableStateOf(false) }
    var galleryPhotos by remember { mutableStateOf<List<GalleryPhotoItem>>(emptyList()) }
    var deletingPhotoIds by remember { mutableStateOf<Set<Long>>(emptySet()) }
    var galleryViewerOpen by remember { mutableStateOf(false) }
    var captureQueue by remember { mutableStateOf(CaptureQueueState()) }
    val filterReferenceThumbnails by produceState<Map<FilterPreset, android.graphics.Bitmap>>(emptyMap()) {
        value = withContext(Dispatchers.Default) {
            FilterThumbnailRenderer.referencePresets()
        }
    }
    var autoShoot by remember { mutableStateOf(false) }
    var autoShootProgress by remember { mutableFloatStateOf(0f) }
    val autoShotFired = frame.autoShotFired
    var wasReady by remember { mutableStateOf(false) }
    var wasHorizonLevel by remember { mutableStateOf(false) }
    var shutterFlashJob by remember { mutableStateOf<kotlinx.coroutines.Job?>(null) }

    val galleryQueries = remember { GalleryQueries() }
    fun refreshGallery(open: Boolean = false) {
        if (open) galleryViewerOpen = true
        val generation = galleryQueries.begin()
        scope.launch {
            val loaded = withContext(Dispatchers.IO) { LumiGalleryStore.loadPhotos(context) }
            if (!galleryQueries.isLatest(generation)) return@launch
            if (loaded == null) {
                if (galleryViewerOpen) onMessage("未能读取相册，请稍后重试")
                if (galleryPhotos.isEmpty()) galleryViewerOpen = false
                return@launch
            }
            galleryPhotos = loaded.filterNot { it.id in deletingPhotoIds }
            if (lastReview != null && galleryPhotos.none { it.uri == lastReview?.photoUri }) lastReview = null
            if (galleryPhotos.isEmpty()) {
                if (galleryViewerOpen) onMessage("相册中暂无照片")
                galleryViewerOpen = false
            }
        }
    }

    DisposableEffect(owner) {
        val observer = object : DefaultLifecycleObserver {
            override fun onResume(owner: LifecycleOwner) = refreshGallery()
        }
        val changes = (context.applicationContext as com.lumi.camera.LumiApplication).galleryChange
        val photoSaved = androidx.lifecycle.Observer<Uri> { refreshGallery() }
        changes.observe(owner, photoSaved)
        owner.lifecycle.addObserver(observer)
        onDispose {
            changes.removeObserver(photoSaved)
            owner.lifecycle.removeObserver(observer)
        }
    }

    fun setFailure(failed: Boolean) {
        if (lastFailed != failed) {
            store.lastFailed = failed
            lastFailed = failed
        }
    }

    val session = remember(preview, owner) {
        CameraSession(
            preview,
            owner,
            { next ->
                frame = next
                if (next.subjectLost || next.subjectTentative || !next.hasTarget) paintRing = null
                else if (next.ring != null) paintRing = next.ring
            },
            { available ->
                bound = available
                if (!available) {
                    countdownSession = null
                    countdownRemaining = 0
                }
            },
            onMessage,
            { recommendationStatus = it },
            config,
            { setFailure(it != ConnectionResult.SUCCESS) },
            { zoom = it },
            { lens = it },
            { presetSelection = it },
            onCaptured = { review ->
                lastReview = review
                val nextOnboarding = onboardingFlow.onPhotoCaptured()
                if (nextOnboarding != onboardingFlow) {
                    updateOnboarding(nextOnboarding)
                    reviewBannerVisible = false
                } else {
                    reviewBannerVisible = true
                }
            },
            onExposure = { nextExp ->
                if (exposureMode != nextExp.mode) uiPrefs.edit().putString("exposure_mode", nextExp.mode.wire).apply()
                exposureState = nextExp
                exposureMode = nextExp.mode
            },
            onReference = { nextRef ->
                referenceState = nextRef
            },
            onNativeProcessing = { nextProc ->
                nativeProcessingState = nextProc
                nativeProcessingMode = nextProc.mode
            },
            onFilter = { nextFilter ->
                filterState = nextFilter
            },
            onControls = { nextControls ->
                if (nextControls.hasFlash && controlsState.flash != nextControls.flash) {
                    uiPrefs.edit().putString("flash_option", nextControls.flash.wire).apply()
                }
                controlsState = nextControls
            },
            onCaptureQueue = { nextQueue ->
                captureQueue = nextQueue
            },
            initialProactivity = proactivityMode,
            initialExposureMode = exposureMode,
            initialNativeProcessing = nativeProcessingMode,
            initialFilterMode = initialFilterMode,
            initialFilterPreset = initialFilterPreset,
            initialFilterIntensity = initialFilterIntensity,
            initialFilterAiAdaptive = initialFilterAiAdaptive,
            initialFlash = initialFlash,
            initialAspectRatio = initialAspectRatio,
        )
    }

    LaunchedEffect(session, firstLaunchConsentOpen) {
        startConsentedNetwork(firstLaunchConsentOpen, session::enableModelNetwork) {
            delay(1800L)
            val result = withContext(Dispatchers.IO) {
                AppUpdater.checkLatestRelease(currentVersion = BuildConfig.VERSION_NAME)
            }
            when (result) {
                is UpdateCheckResult.UpdateAvailable -> availableUpdate = result.release
                is UpdateCheckResult.UpToDate -> {
                    availableUpdate = null
                    withContext(Dispatchers.IO) { AppUpdater.cleanupOldApks(context) }
                }
                is UpdateCheckResult.Failed -> Unit
            }
        }
    }

    val pickReferenceLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.PickVisualMedia(),
    ) { uri ->
        if (uri != null) session.loadReferenceImage(uri)
    }
    fun launchReferencePicker() {
        pickReferenceLauncher.launch(
            PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly),
        )
    }

    LaunchedEffect(lastReview?.capturedAtMs) {
        if (lastReview != null && !onboardingFlow.isOverlayVisible) {
            reviewBannerVisible = true
            delay(3200L)
            reviewBannerVisible = false
        }
    }
    fun fireImmediateShutter(action: PermittedShot = { granted, feedback ->
        if (granted) session.save { started -> if (started) feedback() }
    }) {
        onShoot { granted ->
            action(granted) {
                hostView.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
                shutterFlashJob?.cancel()
                shutterFlashJob = scope.launch {
                    shutterFlashAlpha = 0.72f
                    delay(75L)
                    shutterFlashAlpha = 0f
                }
            }
        }
    }

    fun triggerShutter() {
        if (!bound || zoom.changing) return
        if (countdownRemaining > 0) {
            countdownRemaining = 0
            hostView.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
            return
        }
        if (timerOption == TimerOption.OFF) {
            fireImmediateShutter()
        } else {
            countdownSession = session.shutterSession() ?: return
            countdownRemaining = timerOption.seconds
        }
    }

    LaunchedEffect(filterState.intensity) {
        delay(220L)
        uiPrefs.edit().putFloat("filter_intensity", filterState.intensity).apply()
    }

    LaunchedEffect(focusTap?.token) {
        if (focusTap == null) return@LaunchedEffect
        delay(2800L)
        focusTap = null
        evDragActive = false
    }

    DisposableEffect(context, session) {
        val listener = object : OrientationEventListener(context) {
            override fun onOrientationChanged(orientation: Int) {
                val next = DeviceOrientationHelper.resolveBucketDegrees(orientation, deviceBucketDeg)
                if (next != deviceBucketDeg) {
                    deviceBucketDeg = next
                    session.setDeviceOrientationDegrees(next)
                }
            }
        }
        val lifecycleObserver = OrientationLifecycle(
            enable = { if (listener.canDetectOrientation()) listener.enable() },
            disable = listener::disable,
        )
        owner.lifecycle.addObserver(lifecycleObserver)
        onDispose { owner.lifecycle.removeObserver(lifecycleObserver); listener.disable() }
    }

    val onboardingVisible = !firstLaunchConsentOpen && onboardingFlow.blocksCamera
    LaunchedEffect(frame.hasTarget, firstLaunchConsentOpen) {
        if (!firstLaunchConsentOpen && frame.hasTarget && onboardingFlow.step == OnboardingStep.WELCOME) {
            updateOnboarding(onboardingFlow.onViewfinderUsed())
        }
    }
    LaunchedEffect(onboardingFlow.step) {
        if (onboardingFlow.step == OnboardingStep.COMPOSITION_MODES) {
            activeTray = BottomTray.NONE
        }
    }
    val anyDialogOpen = cameraSettingsOpen || modelSettingsOpen || diagnosticOpen ||
        activeReviewDialogTarget != null || referenceDialogOpen || galleryViewerOpen ||
        firstLaunchConsentOpen || privacyHealthOpen || updateDialogOpen || onboardingVisible
    LaunchedEffect(frame.guideId, frame.subjectChoices, activeTray, reviewBannerVisible,
        anyDialogOpen, quickControlsOpen, aiMenuOpen) {
        subjectPickerOpen = false
    }
    BackHandler(enabled = !anyDialogOpen && !aiMenuOpen &&
        (subjectPickerOpen || quickControlsOpen || activeTray != BottomTray.NONE)) {
        when {
            subjectPickerOpen -> subjectPickerOpen = false
            quickControlsOpen -> quickControlsOpen = false
            else -> activeTray = BottomTray.NONE
        }
    }
    LaunchedEffect(countdownRemaining, bound, anyDialogOpen) {
        if (countdownRemaining <= 0) return@LaunchedEffect
        if (!bound || anyDialogOpen) {
            countdownRemaining = 0
            return@LaunchedEffect
        }
        val started = countdownSession ?: return@LaunchedEffect
        hostView.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
        delay(1000L)
        if (!bound || anyDialogOpen || !started.canFire(session.shutterSession())) {
            countdownRemaining = 0
            return@LaunchedEffect
        }
        if (countdownRemaining == 1) {
            countdownRemaining = 0
            if (!zoom.changing) fireImmediateShutter { granted, feedback ->
                if (granted && started.canFire(session.shutterSession())) session.save { accepted ->
                    if (accepted) feedback()
                }
            }
        } else if (countdownRemaining > 1) {
            countdownRemaining -= 1
        }
    }
    DisposableEffect(owner, bound, zoom.changing, anyDialogOpen, timerOption, countdownRemaining) {
        owner.hardwareShutterHandler = if (!anyDialogOpen) {
            {
                if (bound && !zoom.changing) {
                    triggerShutter()
                    true
                } else {
                    false
                }
            }
        } else {
            null
        }
        onDispose { owner.hardwareShutterHandler = null }
    }

    DisposableEffect(session) {
        onSession(session)
        session.attach()
        onDispose { onSession(null); session.dispose() }
    }

    LaunchedEffect(frame.ready) {
        if (frame.ready && !wasReady) {
            val code = if (android.os.Build.VERSION.SDK_INT >= 30) {
                HapticFeedbackConstants.CONFIRM
            } else {
                HapticFeedbackConstants.KEYBOARD_TAP
            }
            hostView.performHapticFeedback(code)
        }
        wasReady = frame.ready
    }

    LaunchedEffect(frame.rollDeg) {
        val roll = frame.rollDeg ?: return@LaunchedEffect
        val absRoll = abs(roll)
        if (!wasHorizonLevel && absRoll <= 0.8) {
            wasHorizonLevel = true
            val started = countdownSession ?: return@LaunchedEffect
        hostView.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
        } else if (wasHorizonLevel && absRoll >= 2.2) {
            wasHorizonLevel = false
        }
    }

    LaunchedEffect(
        frame.guideId,
        captureQueue.pendingCount,
        frame.autoShotPending,
        frame.ready,
        autoShoot,
        autoShotFired,
        frame.suggestedZoom,
        frame.stepProgress?.satisfied,
        anyDialogOpen,
        bound,
        zoom.changing,
        countdownRemaining,
    ) {
        // The viewfinder may have advanced since this effect was scheduled.
        if (!autoShoot || !frame.ready || frame.autoShotFired || frame.autoShotPending ||
            anyDialogOpen || !bound || zoom.changing ||
            countdownRemaining > 0 || frame.suggestedZoom != null || frame.stepProgress?.satisfied == false
        ) {
            autoShootProgress = 0f
            return@LaunchedEffect
        }
        val guideId = frame.guideId
        val totalMs = 450L
        val stepMs = 30L
        // A busy preview can resume a delay late. Don't add that lag to every tick.
        session.setAutoCountdown(guideId, true)
        try {
            val startedNs = android.os.SystemClock.elapsedRealtimeNanos()
            while (true) {
                val elapsedMs = (android.os.SystemClock.elapsedRealtimeNanos() - startedNs) / 1_000_000L
                if (elapsedMs >= totalMs) break
                autoShootProgress = elapsedMs.toFloat() / totalMs
                delay(minOf(stepMs, totalMs - elapsedMs))
            }
            var shutter = session.autoShutterAction(guideId)
            while (shutter == null) {
                delay(stepMs)
                shutter = session.autoShutterAction(guideId)
            }
            autoShootProgress = 1f
            fireImmediateShutter(shutter)
        } finally {
            session.setAutoCountdown(guideId, false)
        }
    }

    var settled by remember { mutableStateOf(false) }
    LaunchedEffect(frame.merged) {
        settled = false
        if (frame.merged) {
            delay(500)
            settled = true
        }
    }
    val showRing = !frame.subjectLost && !frame.subjectTentative && frame.ring != null && !(frame.merged && settled)
    val ringAlpha by animateFloatAsState(
        if (showRing) 1f else 0f,
        if (showRing) snap() else tween(120),
        label = "ring visibility",
    )

    val modelDotColor = when {
        !configured -> LumiColors.Amber
        lastFailed -> LumiColors.Danger
        else -> LumiColors.Emerald
    }
    val modelStatusLabel = when {
        !configured -> "未配置"
        lastFailed -> "连接异常"
        else -> "可用"
    }

    var aiPosePlan by remember(session, frame.poseSelection, lens.front) { mutableStateOf<SelectedPosePlan?>(null) }
    var aiPoseOptionIndex by remember(session, frame.poseSelection, lens.front) { mutableIntStateOf(0) }
    var pendingPose by remember(session) { mutableStateOf<PoseSceneRequest?>(null) }
    val aiPoseLoading = pendingPose != null
    var aiPoseAnchorPose by remember(session, frame.poseSelection, lens.front) { mutableStateOf<com.lumi.camera.guidance.Pose?>(null) }
    var recentAiPoseCues by remember(session, frame.poseSelection, lens.front) { mutableStateOf<List<String>>(emptyList()) }

    LaunchedEffect(activeTray == BottomTray.POSE) {
        session.setPoseCoachActive(activeTray == BottomTray.POSE)
    }
    LaunchedEffect(frame.poseSelection, frame.poseOptions, frame.referenceGuidance?.poseCue) {
        if (frame.poseOptions.isNotEmpty()) {
            aiPosePlan = SelectedPosePlan(AiPosePlan(
                sceneSummary = "AI 构图实景同步",
                group = frame.poseGender ?: preferredSinglePoseGroup,
                options = frame.poseOptions,
            ), frame.poseSelection, lens.front)
            aiPoseOptionIndex = 0
            aiPoseAnchorPose = session.latestCameraPose()
            useCloudPoseCue = true
            recentAiPoseCues = (recentAiPoseCues + frame.poseOptions.map { it.cue }).distinct().takeLast(8)
        } else if (!frame.referenceGuidance?.poseCue.isNullOrBlank()) {
            useCloudPoseCue = true
        }
    }
    LaunchedEffect(lens.front) {
        manualPoseScene = null
        aiPosePlan = null
        aiPoseAnchorPose = null
        aiPoseOptionIndex = 0
    }
    fun currentPoseGroup() = manualPoseGroup ?: frame.poseGroupForTarget(preferredSinglePoseGroup)
    val activePoseGroup = currentPoseGroup()
    LaunchedEffect(session, activePoseGroup, lens.front, frame.poseSelection) {
        val request = pendingPose
        if (request != null && !request.matches(request, currentPoseGroup(), lens.front, session.poseSelection)) {
            pendingPose = null
            session.cancelAiPoses()
        }
    }
    val inferredPoseScene = PoseCatalog.inferScene(
        front = lens.front,
        faceBox = frame.livePrimaryFaceBox,
        zoomRatio = zoom.ratio,
        meanLuma = frame.meanLuma,
    )
    val activePoseScene = manualPoseScene ?: frame.poseScene ?: inferredPoseScene
    val activeCatalogPose = remember(activePoseGroup, activePoseScene, poseIndex) {
        PoseCatalog.pick(activePoseGroup, activePoseScene, poseIndex)
    }
    val activeAiPlan = aiPosePlan?.forScene(activePoseGroup, frame.poseSelection, lens.front)
    val activeAiOptions = activeAiPlan?.options.orEmpty()
    val selectedAiOption = if (useCloudPoseCue && activeAiOptions.isNotEmpty()) {
        activeAiOptions[aiPoseOptionIndex.coerceIn(0, activeAiOptions.lastIndex)]
    } else null
    val cloudPoseCue = selectedAiOption?.cue
        ?: frame.referenceGuidance?.poseCue?.takeIf { it.isNotBlank() && useCloudPoseCue }
    val effectivePoseCue = cloudPoseCue ?: activeCatalogPose.cue
    val effectivePoseTip = if (selectedAiOption != null && selectedAiOption.silhouette == null)
        listOfNotNull(selectedAiOption.tip, "此口令无线稿").joinToString(" · ") else selectedAiOption?.tip
    val isCloudCustomPose = cloudPoseCue != null
    val aiPoseStale = activeAiPlan?.let { plan ->
        val ageExpired = System.currentTimeMillis() - plan.generatedAtMs > 45_000L
        val turnDeg = aiPoseAnchorPose?.let { anchor ->
            session.latestCameraPose()?.degreesTo(anchor)
        } ?: 0.0
        ageExpired || turnDeg > 35.0
    } == true
    val triggerAiPoseDirector: (Boolean) -> Unit = { avoidPrevious ->
        if (!aiPoseLoading) {
            val request = PoseSceneRequest(currentPoseGroup(), lens.front, android.os.SystemClock.elapsedRealtimeNanos(), frame.poseSelection)
            pendingPose = request
            val anchorNow = session.latestCameraPose()
            val avoid = if (avoidPrevious) recentAiPoseCues else emptyList()
            session.requestAiPoses(request, avoid) { res ->
                if (pendingPose?.id != request.id) return@requestAiPoses
                val current = request.matches(pendingPose, currentPoseGroup(), lens.front, session.poseSelection)
                pendingPose = null
                if (!current) return@requestAiPoses
                res.onSuccess { plan ->
                    aiPosePlan = SelectedPosePlan(plan, request.selection, request.front)
                    aiPoseOptionIndex = 0
                    aiPoseAnchorPose = anchorNow ?: session.latestCameraPose()
                    useCloudPoseCue = true
                    recentAiPoseCues = (recentAiPoseCues + plan.options.map { it.cue }).distinct().takeLast(8)
                    onMessage("已结合现场生成 ${plan.options.size} 套摆姿方案")
                }.onFailure { err ->
                    onMessage(err.message ?: "现场摆姿请求失败，已使用离线词库")
                }
            }
        }
    }
    val cycleNextPose: () -> Unit = {
        if (useCloudPoseCue && activeAiOptions.size >= 2) {
            aiPoseOptionIndex = (aiPoseOptionIndex + 1) % activeAiOptions.size
        } else {
            useCloudPoseCue = false
            poseIndex += 1
        }
    }
    val poseRequested = activeTray == BottomTray.POSE || poseIndex > 0 || manualPoseGroup != null ||
        manualPoseScene != null || selectedAiOption != null || !frame.referenceGuidance?.poseCue.isNullOrBlank()
    val hasPortraitContext = poseRequested && (frame.liveFaceCount > 0 || lens.front ||
        frame.poseSilhouette != null || cloudPoseCue != null || activeTray == BottomTray.POSE)
    val displayedPoseSilhouette = if (!hasPortraitContext || !showPoseSilhouette || frame.subjectLost || frame.subjectTentative) {
        null
    } else if (selectedAiOption != null) {
        selectedAiOption.silhouette
    } else if (activeTray == BottomTray.POSE || poseIndex > 0 || manualPoseGroup != null || manualPoseScene != null) {
        activeCatalogPose.silhouette
    } else {
        frame.poseSilhouette
    }

    val poseLayouts = remember(displayedPoseSilhouette, frame.lockedPoseFaces, deviceBucketDeg) {
        val anchors = if (displayedPoseSilhouette == PoseSilhouette.COUPLE_GROUP) frame.lockedPoseFaces
            else listOfNotNull(frame.lockedPoseFaces.singleOrNull())
        displayedPoseSilhouette?.let { template -> anchors.map { template.layout(it, deviceBucketDeg) } }.orEmpty()
    }

    BoxWithConstraints(
        modifier = Modifier
            .fillMaxSize()
            .background(LumiColors.Obsidian),
    ) {
        val fontScale = LocalDensity.current.fontScale.coerceAtLeast(1f)
        val topActions = 3 + (if (controlsState.hasFlash) 1 else 0) + (if (lens.canSwitch) 1 else 0)
        val titleSpace = maxWidth - 48.dp * topActions - 16.dp
        val shortTitle = titleSpace < (if (timerOption == TimerOption.OFF) 110.dp else 136.dp) * fontScale
        val compactTools = bound && zoom.max > zoom.min &&
            (zoom.keyRatios.size >= 3 || maxWidth < 340.dp * fontScale)

        val available = constraints
        val behindToolbar = controlsState.aspectRatio == CaptureAspectRatio.FULL ||
            controlsState.aspectRatio == CaptureAspectRatio.RATIO_9_16
        val viewfinderModifier = when (controlsState.aspectRatio) {
            CaptureAspectRatio.FULL -> Modifier.fillMaxSize()
            CaptureAspectRatio.RATIO_9_16 -> Modifier
                .align(Alignment.Center)
                .aspectRatio(9f / 16f)
            CaptureAspectRatio.RATIO_3_4, CaptureAspectRatio.RATIO_1_1 -> Modifier
                .align(Alignment.TopCenter)
                .statusBarsPadding()
                .padding(top = 48.dp)
                .aspectRatio(requireNotNull(controlsState.aspectRatio.portraitRatio))
        }
        Box(
            modifier = viewfinderModifier
                .background(Color.Black)
                .onSizeChanged { sz ->
                    viewfinderWidthPx = sz.width.toFloat()
                    viewfinderHeightPx = sz.height.toFloat()
                },
        ) {
            AndroidView({ preview }, Modifier.matchParentSize())

            ReferenceOverlayLayer(
                state = referenceState,
                modifier = Modifier.matchParentSize(),
            )
        }

        // Put the control scrims beneath the tracking marks in every aspect ratio.
        Spacer(Modifier.align(Alignment.TopCenter).fillMaxWidth()
            .background(Brush.verticalGradient(0f to Color(0xC609090B), .68f to Color(0x9609090B), 1f to Color.Transparent))
            .statusBarsPadding().height(72.dp))
        Spacer(Modifier.align(Alignment.BottomCenter).fillMaxWidth()
            .background(Brush.verticalGradient(
                0f to Color.Transparent,
                .22f to Color(0x6609090B),
                .60f to Color(0xB409090B),
                1f to Color(0xD809090B),
            ))
            .navigationBarsPadding().height(188.dp))

        Box(viewfinderModifier) {
            Canvas(
                Modifier
                    .matchParentSize()
                    .clipToBounds()
                    .semantics {
                        contentDescription = when {
                            frame.subjectLost -> "未检测到主体"
                            frame.subjectTentative -> "正在确认主体"
                            frame.outline.any { it != null } -> "已锁定${frame.subjectLabel ?: "主体"}"
                            proactivityMode == ProactivityMode.QUIET -> "安静模式，轻点对焦"
                            else -> "取景器，轻点对焦，长按选择主体"
                        }
                    }
                    .pointerInput(session) {
                        detectTapGestures(
                            onPress = { offset ->
                                val press = session.beginSubjectPress(offset.x, offset.y)
                                try {
                                    tryAwaitRelease()
                                } finally {
                                    if (press != null) session.endSubjectPress(press)
                                }
                            },
                            onTap = { offset ->
                                if (subjectPickerOpen) {
                                    subjectPickerOpen = false
                                    return@detectTapGestures
                                }
                                if (session.pickPoseFace(offset.x, offset.y)) return@detectTapGestures
                                if (activeTray != BottomTray.NONE) activeTray = BottomTray.NONE
                                if (quickControlsOpen) quickControlsOpen = false
                                if (session.focusAt(offset.x, offset.y)) {
                                    focusTap = FocusTapState(offset.x, offset.y, System.nanoTime())
                                    evDragActive = false
                                }
                            },
                            onLongPress = { offset ->
                                subjectPickerOpen = false
                                if (activeTray != BottomTray.NONE) activeTray = BottomTray.NONE
                                if (quickControlsOpen) quickControlsOpen = false
                                focusTap = null
                                evDragActive = false
                                hostView.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
                                session.tapSubject(offset.x, offset.y)
                            },
                        )
                    }
                    .pointerInput(session) {
                        detectTransformGestures { _, pan, scale, _ ->
                            if (abs(scale - 1f) > 0.002f) {
                                session.scaleZoom(scale)
                            } else {
                                val activeFocus = focusTap
                                if (activeFocus != null && controlsState.canQuickEv && abs(pan.y) > 0.4f) {
                                    val deltaEv = -pan.y / 210f
                                    session.setQuickEv(controlsState.quickEvSteps + deltaEv)
                                    evDragActive = true
                                    focusTap = activeFocus.copy(token = System.nanoTime())
                                }
                            }
                        }
                    },
            ) {
                drawCompositionGuides(presetSelection, showGrid, frame.meanLuma, frame.axes)
                poseLayouts.forEach { drawPoseSilhouette(it) }
                drawCloseupFrames(frame.closeups)
                drawCandidateBrackets(frame.candidates)
                frame.tapPoint?.let { tap -> drawTapReticle(tap) }
                if (!frame.subjectLost) drawSubjectLock(frame.outline, frame.measuredContour)
                val mid = center
                frame.rollDeg?.takeIf { !frame.subjectLost && !frame.subjectTentative &&
                    (showGrid || showRing || proactivityMode == ProactivityMode.QUIET ||
                        abs(it) > PoseGuidance.READY_MAX_ROLL_DEG) }?.let { roll ->
                    rotate(DeviceOrientationHelper.toUiIconRotation(deviceBucketDeg), mid) { drawHorizonLevel(mid, roll) }
                }
                paintRing?.takeIf { ringAlpha > 0f }?.let {
                    val dx = it.x - mid.x
                    val dy = it.y - mid.y
                    val radius = 11.dp.toPx()
                    val inset = radius + 3.dp.toPx()
                    val scaleX = if (dx == 0f) 1f else (mid.x - inset) / abs(dx)
                    val scaleY = if (dy == 0f) 1f else (mid.y - inset) / abs(dy)
                    val scale = minOf(1f, scaleX, scaleY).coerceAtLeast(0f)
                    val ring = Offset(mid.x + dx * scale, mid.y + dy * scale)
                    val green = LumiColors.Emerald
                    drawLine(green, mid, ring, 1.4.dp.toPx(), alpha = ringAlpha)
                    drawCircle(green, radius, ring, alpha = ringAlpha, style = Stroke(2.2.dp.toPx()))
                }
                if (showRing) drawCircle(Color.White.copy(alpha = 0.9f), 2.5.dp.toPx(), mid)
            }

            focusTap?.let { activeFocus ->
                FocusEvOverlay(
                    focus = activeFocus,
                    viewWidthPx = viewfinderWidthPx,
                    viewHeightPx = viewfinderHeightPx,
                    evSteps = controlsState.quickEvSteps,
                    minEv = controlsState.minEvSteps,
                    maxEv = controlsState.maxEvSteps,
                    canAdjustEv = controlsState.canQuickEv,
                    evActive = evDragActive,
                )
            }

            if (countdownRemaining > 0) {
                CountdownOverlay(
                    secondsRemaining = countdownRemaining,
                    rotationDegrees = uiIconRotation,
                )
            }

            if (shutterFlashAlpha > 0f) {
                Box(
                    Modifier
                        .matchParentSize()
                        .background(Color.White.copy(alpha = shutterFlashAlpha)),
                )
            }

            // Single clean top-center frosted guidance pill + anti-flicker stabilizer (clears 46dp floating top bar)
            val step = frame.guidanceStep()
            // A held pan from the previous phase can point against the new step.
            val bannerStabilizer = remember(frame.guideId, frame.axes, lens.front, step?.direction, step?.satisfied) {
                GuidanceBannerStabilizer()
            }
            val rawBanner = remember(
                frame,
                bound,
                lens.front,
                recommendationStatus,
                autoShoot,
                autoShotFired,
                proactivityMode,
                viewfinderWidthPx,
                viewfinderHeightPx,
                presetSelection.preset,
            ) {
                resolveGuidanceBanner(
                    frame = frame,
                    bound = bound,
                    front = lens.front,
                    recommendationStatus = recommendationStatus,
                    autoShoot = autoShoot,
                    autoShotFired = autoShotFired,
                    proactivityMode = proactivityMode,
                    viewWidthPx = viewfinderWidthPx,
                    viewHeightPx = viewfinderHeightPx,
                    preset = presetSelection.preset,
                )
            }
            var primaryBanner by remember(bannerStabilizer) { mutableStateOf(rawBanner) }
            LaunchedEffect(rawBanner, bannerStabilizer) {
                val holdMs = if (lens.front) {
                    GuidanceBannerStabilizer.SELFIE_HOLD_MS
                } else {
                    GuidanceBannerStabilizer.DEFAULT_HOLD_MS
                }
                val nowMs = android.os.SystemClock.elapsedRealtime()
                val shown = bannerStabilizer.update(
                    candidate = rawBanner,
                    nowMs = nowMs,
                    minHoldMs = holdMs,
                )
                primaryBanner = shown
                if (shown != rawBanner && rawBanner != null) {
                    val waitMs = bannerStabilizer.remainingHoldMs(rawBanner, nowMs, holdMs)
                    if (waitMs > 0L) {
                        delay(waitMs)
                        primaryBanner = bannerStabilizer.update(
                            candidate = rawBanner,
                            nowMs = android.os.SystemClock.elapsedRealtime(),
                            minHoldMs = holdMs,
                        )
                    }
                }
            }
            Column(
                modifier = Modifier
                    .align(Alignment.TopCenter)
                    .then(if (behindToolbar) Modifier.statusBarsPadding() else Modifier)
                    .padding(
                        top = if (behindToolbar) 50.dp else 12.dp,
                        start = 16.dp,
                        end = if (referenceState.hasReference) 74.dp else 16.dp,
                    ),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                if (quickControlsOpen) {
                    QuickControlsStrip(
                        aspectRatio = controlsState.aspectRatio,
                        timer = timerOption,
                        onSelectAspectRatio = { nextRatio ->
                            uiPrefs.edit().putString("aspect_ratio", nextRatio.wire).apply()
                            session.setAspectRatio(nextRatio, available.maxWidth, available.maxHeight)
                        },
                        onSelectTimer = { nextTimer ->
                            timerOption = nextTimer
                            uiPrefs.edit().putString("timer_option", nextTimer.wire).apply()
                        },
                    )
                }
                val displayedBanner = primaryBanner ?: if (onboardingVisible && onboardingFlow.step == OnboardingStep.AI_GUIDANCE) {
                    GuidanceBanner(text = "实时观察画面 · 准备给出构图建议", subtle = true)
                } else {
                    null
                }
                val targetZoom = frame.suggestedZoom
                Box(
                    modifier = Modifier.onGloballyPositioned { coords ->
                        onboardingAnchors[OnboardingTarget.AI_GUIDANCE] = coords.boundsInRoot()
                    },
                ) {
                    when {
                        displayedBanner?.action == GuideAction.STEP && step != null -> StepProgressPill(step)
                        displayedBanner?.action == GuideAction.ZOOM && targetZoom != null -> {
                            Surface(
                                onClick = session::applySuggestedZoom,
                                shape = RoundedCornerShape(18.dp),
                                color = LumiColors.GlassDark,
                                border = BorderStroke(1.dp, LumiColors.Ivory),
                            ) {
                                Text(
                                    text = "切至 ${SubjectCandidates.formatZoomLabel(targetZoom)} ›",
                                    color = LumiColors.Ivory,
                                    fontSize = 14.sp,
                                    fontWeight = FontWeight.Medium,
                                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 9.dp),
                                )
                            }
                        }
                        displayedBanner != null -> ViewfinderGuidancePill(displayedBanner, frame.guideId)
                        onboardingFlow.step == OnboardingStep.WELCOME && bound && !anyDialogOpen &&
                            !aiMenuOpen && !quickControlsOpen && activeTray == BottomTray.NONE &&
                            !frame.hasTarget && countdownRemaining == 0 && !referenceState.hasReference &&
                            proactivityMode == ProactivityMode.MANUAL -> WelcomeTip(
                                configured = configured,
                                onStartGuide = { updateOnboarding(onboardingFlow.startGuide()) },
                                onSkip = { updateOnboarding(onboardingFlow.skip()) },
                            )
                    }
                }
                val beyondTip = frame.referenceGuidance?.beyondTip
                when {
                    displayedBanner?.action != null || frame.autoShotPending || frame.subjectLost || frame.subjectTentative -> Unit
                    frame.confirmBackground -> {
                        androidx.compose.material3.TextButton(onClick = { session.confirmBackground(frame.guideId) }) {
                            Text("已检查背景", color = LumiColors.Ivory)
                        }
                    }
                    frame.ready -> Unit
                    beyondTip != null -> {
                        ReferenceCoachBanner(ReferenceGuidance(beyondTip = beyondTip))
                    }
                    else -> {
                        AiExposureActionPill(
                            state = exposureState,
                            onApplyPending = session::applyPendingAiExposure,
                            onRevertApplied = session::revertAiExposure,
                        )
                    }
                }
            }

            if (referenceState.hasReference) {
                ReferenceThumbnailDock(
                    state = referenceState,
                    onToggleOverlay = session::toggleReferenceOverlay,
                    onOpenSheet = { referenceDialogOpen = true },
                    modifier = Modifier
                        .align(Alignment.TopEnd)
                        .then(if (behindToolbar) Modifier.statusBarsPadding() else Modifier)
                        .padding(end = 10.dp, top = if (behindToolbar) 50.dp else 10.dp),
                )
            }
        }

        // Layer 2: Floating Translucent Top Bar over upper edge (clears status bar)
        Box(
            modifier = Modifier
                .align(Alignment.TopCenter)
                .fillMaxWidth()
                .statusBarsPadding(),
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(48.dp)
                    .padding(horizontal = 8.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Row(
                    modifier = Modifier.weight(1f),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(if (shortTitle) 0.dp else 4.dp),
                ) {
                    val allowModelConfig = BuildConfig.DEBUG || !config.managedGateway
                    @OptIn(ExperimentalFoundationApi::class)
                    Row(
                        modifier = Modifier
                            .clip(RoundedCornerShape(10.dp))
                            .semantics { contentDescription = "Lumi，云端视觉模型$modelStatusLabel" }
                            .combinedClickable(
                                enabled = allowModelConfig || BuildConfig.DEBUG,
                                role = Role.Button,
                                onClick = {
                                    if (allowModelConfig) modelSettingsOpen = true
                                },
                                onLongClick = {
                                    if (BuildConfig.DEBUG) debugTriageOpen = true
                                },
                            )
                            .padding(horizontal = if (shortTitle) 1.dp else 4.dp, vertical = 6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(if (shortTitle) 2.dp else 5.dp),
                    ) {
                        Text(
                            text = if (shortTitle) "L" else "Lumi",
                            color = LumiColors.TextPrimary,
                            maxLines = 1,
                            fontSize = if (shortTitle) 17.sp else 19.sp,
                            fontWeight = FontWeight.Medium,
                            letterSpacing = 0.4.sp,
                        )
                        Box(
                            Modifier
                                .size(6.dp)
                                .clip(CircleShape)
                                .background(modelDotColor),
                        )
                    }

                    val quickBadgeActive = quickControlsOpen ||
                        controlsState.aspectRatio != CaptureAspectRatio.DEFAULT ||
                        timerOption != TimerOption.OFF
                    val quickLabel = buildString {
                        append(controlsState.aspectRatio.label)
                        if (timerOption != TimerOption.OFF) append(if (shortTitle) "\n${timerOption.label}" else "·${timerOption.label}")
                    }
                    Surface(
                        onClick = { quickControlsOpen = !quickControlsOpen },
                        shape = RoundedCornerShape(12.dp),
                        color = if (quickBadgeActive) LumiColors.IvoryMuted else Color(0x3809090B),
                        border = BorderStroke(
                            1.dp,
                            if (quickBadgeActive) LumiColors.Ivory.copy(alpha = 0.65f) else LumiColors.Hairline,
                        ),
                    ) {
                        Text(
                            text = quickLabel,
                            color = if (quickBadgeActive) LumiColors.Ivory else LumiColors.TextSecondary,
                            fontSize = 11.sp,
                            fontWeight = FontWeight.Medium,
                            maxLines = if (shortTitle) 2 else 1,
                            lineHeight = 13.sp,
                            modifier = Modifier.padding(horizontal = if (shortTitle) 5.dp else 8.dp, vertical = 4.dp),
                        )
                    }
                }

                Row(
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    if (controlsState.hasFlash) {
                        val flashActive = controlsState.flash != FlashOption.OFF
                        TopIconButton(
                            description = controlsState.flash.label,
                            active = flashActive,
                            enabled = bound && !zoom.changing,
                            onClick = {
                                session.cycleFlash()
                            },
                        ) {
                            Box(Modifier.graphicsLayer { rotationZ = uiIconRotation }) {
                                FlashIcon(
                                    option = controlsState.flash,
                                    tint = if (flashActive) LumiColors.Ivory else LumiColors.TextPrimary,
                                )
                            }
                        }
                    }

                    if (lens.canSwitch) {
                        TopIconButton(
                            description = if (lens.front) "切换到后置摄像头" else "切换到前置摄像头",
                            enabled = !zoom.changing,
                            onClick = {
                                countdownSession = null
                                countdownRemaining = 0
                                session.switchCamera()
                            },
                        ) {
                            Box(Modifier.graphicsLayer { rotationZ = uiIconRotation }) {
                                LensFlipIcon(
                                    tint = if (!zoom.changing) LumiColors.TextPrimary else LumiColors.TextMuted,
                                )
                            }
                        }
                    }

                    TopIconButton(
                        description = "导入或管理参考图",
                        active = referenceState.hasReference,
                        modifier = Modifier.onGloballyPositioned { coords ->
                            onboardingAnchors[OnboardingTarget.REFERENCE_PHOTO] = coords.boundsInRoot()
                        },
                        onClick = {
                            if (referenceState.hasReference) referenceDialogOpen = true
                            else launchReferencePicker()
                        },
                    ) {
                        Box(Modifier.graphicsLayer { rotationZ = uiIconRotation }) {
                            ReferenceFrameIcon(
                                tint = if (referenceState.hasReference) LumiColors.Ivory else LumiColors.TextPrimary,
                            )
                        }
                    }

                    Box {
                        val aiHighlighted = proactivityMode == ProactivityMode.PROACTIVE || autoShoot
                        TopIconButton(
                            description = "AI 主动程度与自动拍",
                            active = aiHighlighted,
                            onClick = { aiMenuOpen = true },
                        ) {
                            Box(Modifier.graphicsLayer { rotationZ = uiIconRotation }) {
                                AiModeReticleIcon(
                                    tint = when {
                                        autoShoot -> LumiColors.Emerald
                                        proactivityMode == ProactivityMode.PROACTIVE -> LumiColors.Ivory
                                        proactivityMode == ProactivityMode.QUIET -> LumiColors.TextMuted
                                        else -> LumiColors.TextPrimary
                                    },
                                )
                            }
                        }
                        DropdownMenu(
                            expanded = aiMenuOpen,
                            onDismissRequest = { aiMenuOpen = false },
                            containerColor = LumiColors.SurfaceDark,
                        ) {
                            ProactivityMode.entries.forEach { mode ->
                                val selected = proactivityMode == mode
                                DropdownMenuItem(
                                    text = {
                                        Text(
                                            text = buildString {
                                                append(if (selected) "✓ " else "   ")
                                                append("AI ${mode.label}模式")
                                                append(
                                                    when (mode) {
                                                        ProactivityMode.PROACTIVE -> "（停稳自动发送取景单帧）"
                                                        ProactivityMode.MANUAL -> "（点按触发）"
                                                        ProactivityMode.QUIET -> "（仅水平仪）"
                                                    },
                                                )
                                            },
                                            color = if (selected) LumiColors.Ivory else LumiColors.TextPrimary,
                                            fontSize = 13.sp,
                                        )
                                    },
                                    onClick = {
                                        aiMenuOpen = false
                                        proactivityMode = mode
                                        uiPrefs.edit().putString("proactivity_mode", mode.wire).apply()
                                        session.setProactivityMode(mode)
                                    },
                                )
                            }
                            HorizontalDivider(color = LumiColors.Hairline)
                            DropdownMenuItem(
                                text = {
                                    Text(
                                        text = if (autoShoot) "✓ 到位自动快门 · 已开启" else "   到位自动快门 · 关闭",
                                        color = if (autoShoot) LumiColors.Emerald else LumiColors.TextPrimary,
                                        fontSize = 13.sp,
                                    )
                                },
                                onClick = {
                                    aiMenuOpen = false
                                    autoShoot = !autoShoot
                                    onMessage(if (autoShoot) "已开启到位自动快门" else "已关闭自动快门")
                                },
                            )
                        }
                    }

                    TopIconButton(
                        description = if (availableUpdate != null) "相机设置（有新版本可更新）" else "相机设置",
                        onClick = { cameraSettingsOpen = true },
                    ) {
                        Box(contentAlignment = Alignment.Center) {
                            Box(Modifier.graphicsLayer { rotationZ = uiIconRotation }) {
                                SettingsSlidersIcon(tint = LumiColors.TextPrimary)
                            }
                            if (availableUpdate != null) {
                                Box(
                                    modifier = Modifier
                                        .align(Alignment.TopEnd)
                                        .size(6.dp)
                                        .clip(CircleShape)
                                        .background(LumiColors.Emerald),
                                )
                            }
                        }
                    }
                }
            }
        }

        // Controls float above the live view and its tracking marks.
        Column(
            modifier = Modifier
                .align(Alignment.BottomCenter)
                .fillMaxWidth()
                .navigationBarsPadding()
                .padding(top = 18.dp, bottom = 10.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(7.dp),
        ) {
            // Single mutually-exclusive contextual slot (Review > Subject Choices > Closeups > Pose Coach Pill)
            val bannerReview = lastReview
            if (activeTray == BottomTray.NONE) {
                when {
                    reviewBannerVisible && bannerReview != null -> {
                        Surface(
                            onClick = {
                                reviewBannerVisible = false
                                activeReviewDialogTarget = bannerReview
                            },
                            shape = RoundedCornerShape(18.dp),
                            color = LumiColors.GlassDark,
                            border = BorderStroke(1.dp, LumiColors.Ivory.copy(alpha = 0.7f)),
                            modifier = Modifier.padding(horizontal = 16.dp),
                        ) {
                            Row(
                                Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                Text(
                                    text = bannerReview.summary,
                                    color = LumiColors.TextPrimary,
                                    fontSize = 11.sp,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                    modifier = Modifier.weight(1f, fill = false),
                                )
                                Text(
                                    text = "精裁 ›",
                                    color = LumiColors.Ivory,
                                    fontSize = 11.sp,
                                    fontWeight = FontWeight.Medium,
                                    maxLines = 1,
                                )
                            }
                        }
                    }
                    frame.subjectChoices.size >= 2 && !frame.subjectLost -> {
                        SubjectPicker(
                            choices = frame.subjectChoices,
                            expanded = subjectPickerOpen,
                            onExpandedChange = { subjectPickerOpen = it },
                            onSelect = session::selectSubjectCandidate,
                            modifier = if (subjectPickerOpen) Modifier.padding(horizontal = 8.dp)
                                else Modifier.align(Alignment.End).padding(end = 14.dp),
                        )
                    }
                    frame.closeups.isNotEmpty() -> {
                        Row(
                            modifier = Modifier.padding(horizontal = 16.dp),
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            frame.closeups.forEach { proposal ->
                                Surface(
                                    onClick = { session.selectCloseupProposal(proposal.id) },
                                    shape = RoundedCornerShape(16.dp),
                                    color = LumiColors.GlassDark,
                                    border = BorderStroke(1.dp, LumiColors.Ivory.copy(alpha = 0.72f)),
                                ) {
                                    Text(
                                        text = proposal.label,
                                        color = LumiColors.Ivory,
                                        fontSize = 11.sp,
                                        fontWeight = FontWeight.Medium,
                                        modifier = Modifier.padding(horizontal = 11.dp, vertical = 5.dp),
                                    )
                                }
                            }
                        }
                    }
                    hasPortraitContext && !frame.subjectLost && !frame.subjectTentative -> {
                        PoseCoachPill(
                            group = activePoseGroup,
                            cue = effectivePoseCue,
                            isCloudCustom = isCloudCustomPose,
                            styleLabel = selectedAiOption?.style,
                            optionCounter = if (selectedAiOption != null && activeAiOptions.size >= 2) {
                                "${aiPoseOptionIndex.coerceIn(0, activeAiOptions.lastIndex) + 1}/${activeAiOptions.size}"
                            } else null,
                            onOpenDrawer = { activeTray = BottomTray.POSE },
                            onNextPose = cycleNextPose,
                            modifier = Modifier.padding(horizontal = 16.dp),
                        )
                    }
                }
            }

            // Slim unified tool strip: Filter | ZoomWheel | Pose | Exposure
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = if (compactTools) 6.dp else 12.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                val filterActive = activeTray == BottomTray.FILTER || filterState.isActive
                SlimToolChip(
                    label = if (filterState.isActive) filterState.badgeLabel else "滤镜",
                    active = filterActive,
                    compact = compactTools,
                    onClick = {
                        activeTray = if (activeTray == BottomTray.FILTER) BottomTray.NONE else BottomTray.FILTER
                    },
                    icon = {
                        FilterRingsIcon(
                            tint = if (filterActive) LumiColors.Ivory else LumiColors.TextSecondary,
                            size = if (compactTools) 17.dp else 15.dp,
                        )
                    },
                )

                if (bound && zoom.max > zoom.min) {
                    ZoomWheel(
                        zoom = zoom,
                        select = session::setZoom,
                    )
                }

                val poseActive = activeTray == BottomTray.POSE
                SlimToolChip(
                    label = "摆姿",
                    active = poseActive,
                    compact = compactTools,
                    icon = {
                        PoseIcon(tint = if (poseActive) LumiColors.Ivory else LumiColors.TextSecondary,
                            size = if (compactTools) 17.dp else 15.dp)
                    },
                    onClick = {
                        activeTray = if (activeTray == BottomTray.POSE) BottomTray.NONE else BottomTray.POSE
                    },
                )

                val exposureActive = activeTray == BottomTray.EXPOSURE || exposureMode != ExposureControlMode.AUTO
                val expLabel = when (exposureMode) {
                    ExposureControlMode.AUTO -> "曝光"
                    ExposureControlMode.AI_AUTO -> "AI曝光"
                    ExposureControlMode.MANUAL -> "M挡"
                }
                SlimToolChip(
                    label = expLabel,
                    active = exposureActive,
                    compact = compactTools,
                    onClick = {
                        activeTray = if (activeTray == BottomTray.EXPOSURE) BottomTray.NONE else BottomTray.EXPOSURE
                    },
                    icon = {
                        ExposurePlusMinusIcon(
                            tint = if (exposureActive) LumiColors.Ivory else LumiColors.TextSecondary,
                            size = if (compactTools) 17.dp else 15.dp,
                        )
                    },
                )
            }

            // Mutually exclusive bottom tray (Filter / Exposure+Telemetry / Pose / Preset Tabs)
            when (activeTray) {
                BottomTray.FILTER -> {
                    FilterBar(
                        state = filterState,
                        liveThumbnails = filterReferenceThumbnails,
                        onSelectAiSmart = {
                            uiPrefs.edit().putString("filter_mode", FilterSelectionMode.AI_SMART.wire).apply()
                            session.selectAiSmartFilter()
                        },
                        onSelectPreset = { preset ->
                            uiPrefs.edit()
                                .putString("filter_mode", FilterSelectionMode.MANUAL.wire)
                                .putString("filter_preset", preset.id)
                                .apply()
                            session.selectFilterPreset(preset)
                        },
                        onIntensityChange = { value ->
                            session.setFilterIntensity(value)
                        },
                        onToggleAiAdaptive = { enabled ->
                            uiPrefs.edit().putBoolean("filter_ai_adaptive", enabled).apply()
                            session.setFilterAiAdaptive(enabled)
                        },
                    )
                }
                BottomTray.EXPOSURE -> {
                    ManualExposurePanel(
                        state = exposureState,
                        onSelectMode = session::setExposureMode,
                        onUpdateManual = session::updateManualExposure,
                        onApplyAiToManual = session::applyLatestAiToManual,
                        onResetManual = session::resetManualExposure,
                    )
                }
                BottomTray.POSE -> {
                    PoseCoachTray(
                        activeGroup = activePoseGroup,
                        activeScene = activePoseScene,
                        activeCue = effectivePoseCue,
                        activeTip = effectivePoseTip,
                        isCloudCustom = isCloudCustomPose,
                        aiPlan = activeAiPlan,
                        selectedAiOptionIndex = aiPoseOptionIndex,
                        aiLoading = aiPoseLoading,
                        aiStale = aiPoseStale,
                        showSilhouette = showPoseSilhouette,
                        suggestFacePick = needsPoseFacePick(
                            activePoseGroup, frame.lockedPoseFaces.size, frame.hasTarget, showPoseSilhouette,
                        ),
                        onSelectGroup = { nextGroup ->
                            if (nextGroup != currentPoseGroup()) {
                                pendingPose = null
                                session.cancelAiPoses()
                            }
                            manualPoseGroup = nextGroup
                            if (nextGroup == PoseSubjectGroup.FEMALE || nextGroup == PoseSubjectGroup.MALE) {
                                preferredSinglePoseGroup = nextGroup
                                uiPrefs.edit().putString("pose_group", nextGroup.wireName).apply()
                            }
                            aiPosePlan = null
                            useCloudPoseCue = false
                            poseIndex = 0
                        },
                        onSelectScene = { nextScene ->
                            manualPoseScene = nextScene
                            useCloudPoseCue = false
                            poseIndex = 0
                        },
                        onSelectAiOption = { idx ->
                            aiPoseOptionIndex = idx
                            useCloudPoseCue = true
                        },
                        onRequestAiPoses = triggerAiPoseDirector,
                        onNextPose = cycleNextPose,
                        onToggleSilhouette = {
                            showPoseSilhouette = !showPoseSilhouette
                            uiPrefs.edit().putBoolean("show_pose_silhouette", showPoseSilhouette).apply()
                        },
                    )
                }
                BottomTray.NONE -> {
                    MinimalPresetTabRow(
                        selection = presetSelection,
                        onSelect = session::selectPreset,
                        modifier = Modifier.onGloballyPositioned { coords ->
                            onboardingAnchors[OnboardingTarget.COMPOSITION_MODES] = coords.boundsInRoot()
                        },
                    )
                }
            }

            // Matching side slots keep the shutter centered even with a longer action label.
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 28.dp, vertical = 2.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Box(Modifier.width(86.dp), contentAlignment = Alignment.CenterStart) {
                    Box(Modifier.graphicsLayer { rotationZ = uiIconRotation }) {
                        val latestThumbUri = galleryPhotos.firstOrNull()?.uri ?: lastReview?.photoUri
                        val thumbKey = galleryPhotos.firstOrNull()?.id ?: lastReview?.capturedAtMs ?: 0L
                        LastPhotoThumbSlot(
                            photoUri = latestThumbUri,
                            cacheKey = thumbKey,
                            processingCount = captureQueue.pendingCount,
                            onClick = {
                                reviewBannerVisible = false
                                refreshGallery(open = true)
                            },
                        )
                    }
                }

                TactileShutterButton(
                    enabled = bound && !zoom.changing,
                    ready = frame.ready || countdownRemaining > 0,
                    autoShootProgress = if (autoShoot) autoShootProgress else 0f,
                    onClick = ::triggerShutter,
                    modifier = Modifier.onGloballyPositioned { coords ->
                        onboardingAnchors[OnboardingTarget.SHUTTER] = coords.boundsInRoot()
                    },
                )

                Box(Modifier.width(86.dp), contentAlignment = Alignment.CenterEnd) {
                    val aiEnabled = bound && !zoom.changing && proactivityMode != ProactivityMode.QUIET
                    val statusText = recommendationStatus
                    val aiBusy = statusText != null && !frame.hasTarget &&
                        (statusText.contains("正在") || statusText.contains("精修中"))
                    Surface(
                        onClick = session::recommend,
                        enabled = aiEnabled,
                        shape = CircleShape,
                        color = when {
                            !aiEnabled -> Color(0x16FFFFFF)
                            aiBusy -> LumiColors.IvoryMuted
                            else -> LumiColors.Ivory
                        },
                        border = BorderStroke(
                            width = 1.dp,
                            color = when {
                                !aiEnabled -> LumiColors.Hairline
                                aiBusy -> LumiColors.Ivory
                                else -> LumiColors.Ivory
                            },
                        ),
                        modifier = Modifier.height(48.dp).fillMaxWidth(),
                    ) {
                        Box(
                            modifier = Modifier.padding(horizontal = 6.dp),
                            contentAlignment = Alignment.Center,
                        ) {
                            Text(
                                text = when {
                                    aiBusy -> "分析中…"
                                    !configured -> "离线构图"
                                    else -> "AI 构图"
                                },
                                color = when {
                                    !aiEnabled -> LumiColors.TextMuted
                                    aiBusy -> LumiColors.Ivory
                                    else -> LumiColors.IvoryInk
                                },
                                fontSize = 13.sp,
                                fontWeight = FontWeight.SemiBold,
                                maxLines = 1,
                            )
                        }
                    }
                }
            }
        }

        if (onboardingVisible) {
            OnboardingOverlay(
                flow = onboardingFlow,
                anchorsInRoot = onboardingAnchors,
                firstShotReview = lastReview,
                onNext = { updateOnboarding(onboardingFlow.next()) },
                onPrevious = { updateOnboarding(onboardingFlow.previous()) },
                onSkip = { updateOnboarding(onboardingFlow.skip()) },
                onOpenFirstShotReview = {
                    updateOnboarding(onboardingFlow.dismissFirstShot())
                    lastReview?.let { activeReviewDialogTarget = it }
                },
                onDismissFirstShot = { updateOnboarding(onboardingFlow.dismissFirstShot()) },
            )
        }
    } // end root Box

    // Dialogs & Sheets
    if (cameraSettingsOpen) {
        CameraSettingsDialog(
            nativeProcessingState = nativeProcessingState,
            showGrid = showGrid,
            showModelConfigEntry = BuildConfig.DEBUG || !config.managedGateway,
            modelSummary = if (config.managedGateway) "Lumi 云端托管网关" else config.safeText(config.model).ifBlank { "尚未填写模型" },
            modelStatusLabel = modelStatusLabel,
            modelStatusColor = modelDotColor,
            preferenceSummary = session.preferenceSummary(),
            telemetrySummary = LumiTelemetry.snapshot().compactSummary(),
            availableUpdateTag = availableUpdate?.tagName,
            canRememberComposition = bound && frame.canRemember,
            onSetNativeProcessing = { mode ->
                nativeProcessingMode = mode
                uiPrefs.edit().putString("native_processing_mode", mode.wire).apply()
                session.setNativeProcessingMode(mode)
            },
            onToggleGrid = { enabled ->
                showGrid = enabled
                uiPrefs.edit().putBoolean("show_grid", enabled).apply()
            },
            onOpenModelSettings = { modelSettingsOpen = true },
            onOpenAppUpdate = { updateDialogOpen = true },
            onOpenPrivacyHealth = { privacyHealthOpen = true },
            onReplayOnboarding = {
                activeTray = BottomTray.NONE
                updateOnboarding(onboardingFlow.replay().startGuide())
            },
            onResetPreferences = session::resetPreferences,
            onRememberComposition = session::rememberComposition,
            onOpenDiagnostics = { diagnosticOpen = true },
            onDismiss = { cameraSettingsOpen = false },
        )
    }
    var dialogCrashCount by remember { mutableIntStateOf(0) }
    var dialogCrashSummary by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(firstLaunchConsentOpen, privacyHealthOpen) {
        if (firstLaunchConsentOpen || privacyHealthOpen) {
            val (cnt, summary) = withContext(Dispatchers.IO) {
                LumiCrashGuard.crashCount(context) to LumiCrashGuard.latestCrashSummary(context)
            }
            dialogCrashCount = cnt
            dialogCrashSummary = summary
        }
    }
    if (firstLaunchConsentOpen || privacyHealthOpen) {
        val isFirst = firstLaunchConsentOpen
        PrivacyAndHealthDialog(
            firstLaunch = isFirst,
            crashCount = dialogCrashCount,
            latestCrashSummary = dialogCrashSummary,
            onClearLocalData = {
                session.resetPreferences()
                scope.launch {
                    withContext(Dispatchers.IO) { LumiCrashGuard.clearLogs(context) }
                    dialogCrashCount = 0
                    dialogCrashSummary = null
                }
                LumiTelemetry.reset()
                onMessage("已清除本地偏好与运行日志")
                privacyHealthOpen = false
            },
            onAcceptOrClose = {
                if (isFirst) {
                    PrivacyConsentStore.markAccepted(context)
                    firstLaunchConsentOpen = false
                }
                privacyHealthOpen = false
            },
        )
    }
    if (updateDialogOpen) {
        AppUpdateDialog(
            initialRelease = availableUpdate,
            onReleaseDiscovered = { discovered -> availableUpdate = discovered },
            onMessage = onMessage,
            onDismiss = { updateDialogOpen = false },
        )
    }
    if (BuildConfig.DEBUG && debugTriageOpen) {
        @OptIn(ExperimentalLayoutApi::class)
        val snap = LumiTelemetry.snapshot()
        val savedCount = remember(debugTriageOpen) { DebugSampleStore.sampleCount(context) }
        androidx.compose.material3.AlertDialog(
            onDismissRequest = { debugTriageOpen = false },
            containerColor = Color(0xFF15161A),
            titleContentColor = LumiColors.TextPrimary,
            textContentColor = LumiColors.TextSecondary,
            title = { Text("Phase 0 诊断与不爽标记（Debug）", fontSize = 16.sp, fontWeight = FontWeight.SemiBold) },
            text = {
                Column(
                    modifier = Modifier.verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Text(
                        "点按下方标签，自动保存当前分析帧 + 候选框 + 原始回复到 files/debug_samples（已存 $savedCount 条）：",
                        fontSize = 12.sp,
                        color = LumiColors.TextSecondary,
                    )
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        DiscomfortTag.entries.forEach { tag ->
                            FilterChip(
                                selected = false,
                                onClick = {
                                    DebugSampleStore.saveDiscomfortSample(context, tag)
                                    onMessage("已记录「${tag.label}」样本（可通过 adb pull 导出）")
                                    debugTriageOpen = false
                                },
                                label = { Text(tag.label, fontSize = 12.sp) },
                            )
                        }
                    }
                    HorizontalDivider(color = LumiColors.Hairline)
                    Text(
                        snap.detailedReport(),
                        fontSize = 11.sp,
                        lineHeight = 16.sp,
                        color = LumiColors.TextPrimary,
                    )
                }
            },
            confirmButton = {
                TextButton(onClick = { debugTriageOpen = false }) {
                    Text("关闭", color = LumiColors.Ivory)
                }
            },
        )
    }
    if (modelSettingsOpen) {
        ModelSettingsDialog(
            config,
            store,
            onDismiss = { modelSettingsOpen = false },
            onTested = { draft, result -> if (draft == config) setFailure(result != ConnectionResult.SUCCESS) },
            onSaved = { saved, result ->
                setFailure(result?.let { it != ConnectionResult.SUCCESS } ?: (saved == config && store.lastFailed))
                session.useModelConfig(saved)
                config = saved
                modelSettingsOpen = false
            },
        )
    }
    if (diagnosticOpen && BuildConfig.DEBUG) {
        DiagnosticDialog(onDismiss = { diagnosticOpen = false })
    }
    if (galleryViewerOpen && galleryPhotos.isNotEmpty()) {
        LumiGalleryViewerDialog(
            photos = galleryPhotos,
            onOpenRecrop = { item ->
                galleryViewerOpen = false
                activeReviewDialogTarget = if (lastReview?.photoUri == item.uri) {
                    lastReview
                } else {
                    PostShotRecrop.buildReview(
                        photoUri = item.uri,
                        subjectBounds = null,
                        rollDeg = null,
                        wasReady = false,
                        reason = null,
                        directorCue = null,
                        isStaticEstimate = true,
                    )
                }
            },
            onSharePhoto = { item ->
                session.recordPhotoShared(item.uri)
            },
            onDeletePhoto = { item ->
                if (item.id in deletingPhotoIds) return@LumiGalleryViewerDialog
                galleryQueries.begin()
                deletingPhotoIds = deletingPhotoIds + item.id
                scope.launch {
                    val deleted = try {
                        withContext(Dispatchers.IO) {
                            LumiGalleryStore.deletePhoto(context, item.uri)
                        }
                    } finally {
                        deletingPhotoIds = deletingPhotoIds - item.id
                    }
                    refreshGallery()
                    if (deleted) {
                        session.recordPhotoDeleted(item.uri)
                        if (lastReview?.photoUri == item.uri) lastReview = null
                        galleryPhotos = galleryPhotos.filterNot { it.id == item.id }
                        if (galleryPhotos.isEmpty()) galleryViewerOpen = false
                        onMessage("已删除照片")
                    } else {
                        onMessage("未能删除该照片，请在系统相册中操作")
                    }
                }
            },
            onDismiss = { galleryViewerOpen = false },
        )
    }
    val activeReview = activeReviewDialogTarget
    if (activeReview != null) {
        PostShotReviewDialog(
            review = activeReview,
            preferenceSummary = session.preferenceSummary(),
            onDismiss = { activeReviewDialogTarget = null },
            onSavedCopy = { uri, proposalId, msg ->
                if (uri != null) refreshGallery()
                if (proposalId != null) {
                    session.recordRecropPreference(proposalId, isPortrait = activeReview.faceBox != null)
                }
                onMessage(msg)
            },
            onResetPreferences = session::resetPreferences,
            onRequestAiCritique = session::critiquePhoto,
        )
    }
    if (referenceDialogOpen && referenceState.hasReference) {
        ReferenceRecipeDialog(
            state = referenceState,
            modelConfigured = configured,
            onDismiss = { referenceDialogOpen = false },
            onToggleOverlay = session::toggleReferenceOverlay,
            onAlphaChange = session::setReferenceOverlayAlpha,
            onRetryAnalyze = session::retryReferenceAnalysis,
            onReplaceImage = ::launchReferencePicker,
            onClearReference = session::clearReferenceImage,
        )
    }
}

@Composable
private fun SlimToolChip(
    label: String,
    active: Boolean,
    onClick: () -> Unit,
    compact: Boolean,
    icon: @Composable () -> Unit,
) {
    Surface(
        onClick = onClick,
        modifier = if (compact) Modifier.semantics { contentDescription = label } else Modifier,
        shape = CircleShape,
        color = if (active) LumiColors.IvoryMuted else Color(0x9209090B),
        border = BorderStroke(
            width = 1.dp,
            color = if (active) LumiColors.Ivory.copy(alpha = 0.65f) else LumiColors.Hairline,
        ),
    ) {
        Row(
            modifier = Modifier.padding(horizontal = if (compact) 8.dp else 9.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            icon()
            if (!compact) Text(
                text = label,
                color = if (active) LumiColors.Ivory else LumiColors.TextSecondary,
                fontSize = 11.sp,
                fontWeight = if (active) FontWeight.SemiBold else FontWeight.Medium,
                maxLines = 1,
            )
        }
    }
}
