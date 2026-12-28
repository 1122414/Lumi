package com.lumi.camera.vision

import com.lumi.camera.camera.FrameMapping
import android.content.Context
import android.graphics.Rect
import android.os.SystemClock
import android.util.Log
import android.graphics.Bitmap
import com.google.android.gms.tasks.Task
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.TimeoutException
import java.util.concurrent.Future
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageProxy
import androidx.core.graphics.createBitmap
import com.google.android.gms.tasks.Tasks
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.face.FaceDetection
import com.google.mlkit.vision.face.FaceDetectorOptions
import com.google.mlkit.vision.objects.ObjectDetection
import com.google.mlkit.vision.objects.defaults.ObjectDetectorOptions
import com.lumi.camera.camera.CameraOptics
import com.lumi.camera.camera.CameraPose
import com.lumi.camera.camera.Crop
import com.lumi.camera.camera.Extent
import com.lumi.camera.camera.FrameGeometry
import com.lumi.camera.camera.LumaStats
import com.lumi.camera.camera.Point
import com.lumi.camera.guidance.Lens
import com.lumi.camera.guidance.Observation
import com.lumi.camera.guidance.ParallaxStepTracker
import com.lumi.camera.guidance.Pose
import com.lumi.camera.guidance.RotationGuidance
import com.lumi.camera.guidance.StepProgress
import com.lumi.camera.guidance.SubjectPosition
import com.lumi.camera.guidance.Uv
import com.lumi.camera.observability.LumiTelemetry
import com.lumi.camera.shotplan.PoseRequestSlot
import com.lumi.camera.shotplan.PendingRecommendationFrame
import com.lumi.camera.shotplan.PhotoQualityEvaluator
import com.lumi.camera.shotplan.RememberedComposition
import com.lumi.camera.shotplan.RequestToken
import com.lumi.camera.shotplan.SelectedSubject
import com.lumi.camera.shotplan.SubjectCandidate
import com.lumi.camera.shotplan.SubjectCandidates
import com.lumi.camera.shotplan.PortraitContinuity

import java.util.concurrent.CompletableFuture
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

internal data class FaceBox(val left: Double, val top: Double, val right: Double, val bottom: Double)
internal data class TrackedFace(val id: Int?, val box: FaceBox, val headEulerAngleY: Float? = null, val headEulerAngleX: Float? = null)
internal data class AsyncDetections(val capturedNs: Long, val pose: Pose, val lens: Lens,
    val items: List<DetectedObject>, val generation: Long = 0, val pixels: SubjectPixels? = null,
    val faces: List<TrackedFace> = emptyList()) {
    fun appliesTo(frameNs: Long, framePose: Pose, frameLens: Lens, currentGeneration: Long = 0): Boolean =
        generation == currentGeneration && frameNs - capturedNs in 0L..SubjectTracker.RECHECK_WINDOW_NS && frameLens == lens && pose.degreesTo(framePose) <= 4.0
}

internal fun FrameGeometry.visibleBox(left: Float, top: Float, right: Float, bottom: Float,
    detectorRotation: Int = rotation, requireCenter: Boolean = false): FaceBox? {
    val size = referenceSize
    val detectorFrame = FrameGeometry(buffer, Crop(0, 0, buffer.width, buffer.height), detectorRotation)
    val mapping = FrameMapping(this, size)
    val a = mapping.toReference(detectorFrame.referenceToAnalysis(left, top))
    val b = mapping.toReference(detectorFrame.referenceToAnalysis(right, bottom))
    if (requireCenter && ((a.x + b.x) / 2 !in 0f..size.width.toFloat() ||
            (a.y + b.y) / 2 !in 0f..size.height.toFloat())) return null
    val box = FaceBox(
        (minOf(a.x, b.x).toDouble() / size.width).coerceIn(0.0, 1.0),
        (minOf(a.y, b.y).toDouble() / size.height).coerceIn(0.0, 1.0),
        (maxOf(a.x, b.x).toDouble() / size.width).coerceIn(0.0, 1.0),
        (maxOf(a.y, b.y).toDouble() / size.height).coerceIn(0.0, 1.0),
    )
    return box.takeIf { it.right > it.left && it.bottom > it.top }
}

private fun FrameGeometry.visibleBox(rect: Rect, detectorRotation: Int, requireCenter: Boolean = false) =
    visibleBox(rect.left.toFloat(), rect.top.toFloat(), rect.right.toFloat(), rect.bottom.toFloat(), detectorRotation, requireCenter)

// A timed-out ML task may still be reading. Only its completion listener releases its copy.
internal class FrameLease(private val dispose: () -> Unit) {
    private val owners = AtomicInteger(1)
    fun retain() { owners.incrementAndGet() }
    fun release() { if (owners.decrementAndGet() == 0) dispose() }

    fun <T> retainUntilComplete(task: Task<T>?): Task<T>? {
        if (task == null) return null
        retain()
        task.addOnCompleteListener(Runnable::run) { release() }
        return task
    }
}

private class OwnedBitmap(val bitmap: Bitmap) {
    val lease = FrameLease(bitmap::recycle)
}

private fun <T> Task<T>.awaitResult(timeoutMs: Long): T? =
    runCatching { Tasks.await(this, timeoutMs, TimeUnit.MILLISECONDS) }
        .onFailure { Log.w("LumiCamera", "Detector did not finish in time", it) }.getOrNull()

internal fun <T> Future<T>.awaitDetection(timeoutMs: Long): T? = try {
    get(timeoutMs, TimeUnit.MILLISECONDS)
} catch (_: TimeoutException) {
    // The result has expired. Interrupting a live model mapping closes its
    // file channel and can leave the detector unavailable for this binding.
    cancel(false)
    null
} catch (_: java.util.concurrent.ExecutionException) {
    null
} catch (_: java.util.concurrent.CancellationException) {
    null
}

// A region-specific result may identify the tapped face in this frame, never a new live ID.
internal fun verifyTapFace(
    faces: List<TrackedFace>, point: Uv?, verify: (Uv) -> List<TrackedFace>,
): List<TrackedFace> {
    if (faces.isNotEmpty() || point == null || point.x !in 0.0..<1.0 || point.y !in 0.0..<1.0) return faces
    val hit = verify(point).singleOrNull { point.x in it.box.left..it.box.right && point.y in it.box.top..it.box.bottom }
    return listOfNotNull(hit?.copy(id = null))
}

internal data class TapMetering(val seed: Uv, val started: Long, val id: Int? = null) {
    fun match(now: Long, faces: List<TrackedFace>): TrackedFace? {
        if (id != null) return faces.singleOrNull { it.id == id }
        if (now - started !in 0..RotationGuidance.FRESH_NS) return null
        return faces.filter { seed.x in it.box.left..it.box.right && seed.y in it.box.top..it.box.bottom }
            .minByOrNull { (it.box.right - it.box.left) * (it.box.bottom - it.box.top) }
    }
}

internal data class TrackingSubject(val generation: Long = 0, val tracker: SubjectTracker? = null,
    val step: ParallaxStepTracker? = null, val target: RememberedComposition? = null)

internal class SubjectTrackingSlot {
    @Volatile var current = TrackingSubject()
        private set
    private var pending: AsyncDetections? = null
    private var future: Future<*>? = null

    @Synchronized fun replace(tracker: SubjectTracker? = null, step: ParallaxStepTracker? = null,
        target: RememberedComposition? = null) {
        current = TrackingSubject(current.generation + 1, tracker, step, target)
        pending = null
        future?.cancel(false)
        future = null
    }
    @Synchronized fun schedule(generation: Long, submit: () -> Future<*>): Boolean {
        if (generation != current.generation || future?.isDone == false) return false
        future = submit()
        return true
    }
    // Pair the two results without making either worker wait on the other.
    // The closure keeps this capture's faces even if a newer frame arrives.
    fun startRecheck(generation: Long, executor: ExecutorService,
        detect: () -> AsyncDetections): CompletableFuture<List<TrackedFace>>? {
        val faces = CompletableFuture<List<TrackedFace>>()
        val started = schedule(generation) {
            executor.submit {
                val result = detect()
                faces.thenAccept { publish(result.copy(faces = it)) }
            }
        }
        return faces.takeIf { started }
    }
    @Synchronized fun publish(result: AsyncDetections) {
        if (result.generation == current.generation) pending = result
    }
    @Synchronized fun take(generation: Long): AsyncDetections? {
        if (generation != current.generation) return null
        return pending.also { pending = null }
    }
}

internal data class SceneFrame(
    val sequence: Long,
    val capturedNs: Long,
    val geometry: FrameGeometry,
    val observation: Observation?,
    val box: FaceBox?,
    val background: Background?,
    val pixels: SubjectPixels? = null,
    val follower: SubjectOutline? = null,
    val outline: SeenOutline? = null,
    val shift: TrackedShift? = null,
    val faces: List<FaceBox> = emptyList(),
    val meanLuma: Int? = null,
    val trackedFaces: List<TrackedFace> = emptyList(),
    val stepProgress: StepProgress? = null,
    val backgroundClutter: Double? = null,
    val lumaStats: LumaStats? = null,
    val detectedObjects: List<DetectedObject> = emptyList(),
    val subjectGeneration: Long = 0,
    val sampledFaces: Boolean = false,
    val meteredFaces: List<FaceBox> = emptyList(),
    val meteredMemberIds: Set<Int> = emptySet(),
    val meteringTapNs: Long? = null,
    val segmentation: RequestSegmentation? = null,
    val probedOutline: OutlineAttempt? = null,
    val axes: CaptureAxes = CaptureAxes(),
    val refinement: TrackingSubject? = null,
    val refinementShift: TrackedShift? = null,
) {
    fun currentRefinement(expected: TrackingSubject?): TrackedShift? =
        refinementShift?.takeIf { expected != null && refinement === expected && expected.generation == subjectGeneration &&
            it.confirmed && it.timeNs == capturedNs }
}

internal class CompositionAnalyzer(
    context: Context,
    private val optics: CameraOptics,
    private val poses: CameraPose,
    private val mirrored: Boolean = false,
    private val modelFrameReady: (RequestToken, RecommendationFrame) -> Unit,
    private val deliver: (SceneFrame) -> Unit,
) : ImageAnalysis.Analyzer, AutoCloseable {
    private val segmenter = SubjectSegmenter(context.applicationContext)
    private val mpObjectDetector = OnDeviceObjectDetector(context.applicationContext)
    private val mpPoseDetector = OnDevicePoseDetector(context.applicationContext)
    // Dedicated low-priority background thread for MediaPipe so analysis/tracking frames stay < 35ms (30fps).
    private val mpExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "lumi-mp-detector").apply {
            isDaemon = true
            priority = Thread.NORM_PRIORITY - 1
        }
    }
    private val trackingSlot = SubjectTrackingSlot()
    private val detector = runCatching {
        FaceDetection.getClient(
            FaceDetectorOptions.Builder()
                .setPerformanceMode(FaceDetectorOptions.PERFORMANCE_MODE_FAST)
                .setMinFaceSize(0.06f)
                .enableTracking()
                .build()
        )
    }.onFailure { Log.w("LumiCamera", "Face detector initialization failed", it) }.getOrNull()
    private val portraitVerifier = lazy {
        runCatching {
            FaceDetection.getClient(FaceDetectorOptions.Builder()
                .setPerformanceMode(FaceDetectorOptions.PERFORMANCE_MODE_ACCURATE)
                .setMinFaceSize(0.06f)
                .build())
        }.getOrNull()
    }
    private val objectDetector = runCatching {
        ObjectDetection.getClient(
            ObjectDetectorOptions.Builder()
                .setDetectorMode(ObjectDetectorOptions.SINGLE_IMAGE_MODE)
                .enableMultipleObjects()
                .build()
        )
    }.onFailure { Log.w("LumiCamera", "Object detector initialization failed", it) }.getOrNull()
    private var reportedFailure = false
    val pendingFrame = PendingRecommendationFrame()

    // Avoid cold model initialization between selecting someone and tracking
    // their next frame. No preview image or detection result is used here.
    private val warmUp = mpExecutor.submit {
        runCatching { warmMlKit() }
        if (!mpExecutor.isShutdown) mpObjectDetector.prepare()
        if (!mpExecutor.isShutdown) mpPoseDetector.prepare()
    }

    private fun warmMlKit() {
        val blank = OwnedBitmap(createBitmap(96, 96))
        try {
            val input = InputImage.fromBitmap(blank.bitmap, 0)
            blank.lease.retainUntilComplete(runCatching { detector?.process(input) }.getOrNull())
            blank.lease.retainUntilComplete(runCatching { objectDetector?.process(input) }.getOrNull())
        } finally {
            blank.lease.release()
        }
    }

    @Volatile var watchPerson = false
    @Volatile var proactiveMonitor = false
    @Volatile var poseCoachActive = false
    @Volatile var captureQuarterTurns = 0
    @Volatile var filterPreviewEnabled = false
    @Volatile var latestFilterPreview: SubjectPixels? = null
    val tapMetering = AtomicReference<TapMetering?>(null)
    val subjectPress = AtomicReference<PressMotion?>(null)
    val subject get() = trackingSlot.current
    @Volatile var refinement: TrackingSubject? = null
    fun replaceSubject(tracker: SubjectTracker? = null, step: ParallaxStepTracker? = null,
        target: RememberedComposition? = null) {
        refinement = null
        trackingSlot.replace(tracker, step, target)
        tapMetering.set(null)
    }

    @Volatile var expectedZoom = 1f
    val poseRequests = PoseRequestSlot(SystemClock::elapsedRealtimeNanos)
    private var lastProactiveFaceCheckNs = 0L
    private val portraitContinuity = PortraitContinuity()
    private var lastFilterPreviewNs = 0L
    private var lastDetectorReconfirmNs = 0L

    fun prepareSelection() = segmenter.prepare()

    fun selectDiagnosed(source: SceneFrame, subject: SelectedSubject, allowBoxFallback: Boolean = false, group: Boolean = false): OutlineAttempt {
        val observation = source.observation ?: return OutlineAttempt(null, "NO_OBSERVATION")
        val pixels = source.pixels ?: return OutlineAttempt(null, "NO_PIXELS")
        // A single connected component cannot measure the union of separate people.
        if (group) return OutlineAttempt(SubjectOutline.instantBox(observation, subject, pixels), "GROUP_MEMBERS")
        source.probedOutline?.takeIf { it.outline?.bounds == subject.bounds && it.usedSeed == subject.seed }?.let { return it }
        return SubjectOutline.diagnose(observation, subject, pixels, segmenter::segment, allowBoxFallback,
            source.segmentation ?: RequestSegmentation())
    }

    private fun facesNearTap(source: Bitmap, frame: FrameGeometry, point: Uv, deadlineNs: Long): List<TrackedFace> {
        if (SystemClock.elapsedRealtimeNanos() >= deadlineNs) return emptyList()
        val verifier = portraitVerifier.value ?: return emptyList()
        val region = DetectionRegion.atTap(frame, point)
        val crop = region.frame.crop
        // createBitmap may return its source for a full crop. Keep ownership separate.
        if (crop.width == source.width && crop.height == source.height) return emptyList()
        val bitmap = OwnedBitmap(Bitmap.createBitmap(source, crop.left, crop.top, crop.width, crop.height))
        try {
            val wait = (deadlineNs - SystemClock.elapsedRealtimeNanos()) / 1_000_000L
            if (wait <= 0L) return emptyList()
            val input = InputImage.fromBitmap(bitmap.bitmap, frame.rotation)
            val faces = bitmap.lease.retainUntilComplete(runCatching { verifier.process(input) }.getOrNull())
                ?.awaitResult(wait).orEmpty()
            val local = region.bitmapFrame
            return faces.mapNotNull { face ->
                local.visibleBox(face.boundingBox, frame.rotation, requireCenter = true)?.let {
                    TrackedFace(null, region.toViewport(it), face.headEulerAngleY, face.headEulerAngleX)
                }
            }
        } finally {
            bitmap.lease.release()
        }
    }

    override fun analyze(image: ImageProxy) {
        val analyzeStartNs = SystemClock.elapsedRealtimeNanos()
        val tracking = subject
        val refining = refinement?.takeIf { it.generation == tracking.generation }
        var snapshot: OwnedBitmap? = null
        fun copyImage(): OwnedBitmap = snapshot ?: OwnedBitmap(image.toBitmap()).also { snapshot = it }
        var request: RequestToken? = null
        try {
            val ts = image.imageInfo.timestamp
            val captured = optics.captureTimeNs(ts)
            val r = image.cropRect
            val frame = FrameGeometry(
                Extent(image.width, image.height),
                Crop(r.left, r.top, r.right, r.bottom),
                image.imageInfo.rotationDegrees,
                mirrored,
            )
            val axes = CaptureAxes(captureQuarterTurns)
            val captureFrame = axes.geometry(frame)
            val empty = SceneFrame(ts, captured, frame, null, null, null, subjectGeneration = tracking.generation, axes = axes)
            var candidates: List<SubjectCandidate> = emptyList()
            val result = try {
                val pose = poses.at(captured)
                val lens = optics.lens(image, frame, expectedZoom)
                val pairedNs = SystemClock.elapsedRealtimeNanos()
                if (pose == null || lens == null || pairedNs - captured !in 0..RotationGuidance.FRESH_NS) empty else {
                    val token = pendingFrame.forCapture(captured)?.takeIf {
                        pendingFrame.claim(it, captured, pairedNs)
                    }
                    request = token
                    if (token != null) copyImage()
                    val activeTracker = tracking.tracker
                    val faceInterval = if (poseCoachActive) 150_000_000L else PROACTIVE_FACE_INTERVAL_NS
                    val runProactiveFace = (poseCoachActive || proactiveMonitor) && captured - lastProactiveFaceCheckNs >= faceInterval
                    if (runProactiveFace) lastProactiveFaceCheckNs = captured
                    val runFilterPreview = filterPreviewEnabled &&
                        (captured - lastFilterPreviewNs >= FILTER_PREVIEW_INTERVAL_NS)
                    val press = subjectPress.get()?.takeIf { token == null && it.wantsFrame(captured, frame) }
                    // SubjectPixels copies only the shared viewport; ML Kit owns a separate bitmap lease.
                    val pixels = when {
                        token != null -> SubjectPixels.readRequest(image, frame)
                        activeTracker != null || refining?.tracker != null || watchPerson || press != null ->
                            SubjectPixels.read(image, frame, targetHeight = 128)
                        runFilterPreview -> SubjectPixels.read(image, frame, targetHeight = 96)
                        else -> null
                    }
                    if (press != null && pixels != null) press.observe(captured, frame, pixels)
                    // Kick off MediaPipe ObjectDetector in parallel on mpExecutor BEFORE ML Kit runs
                    // (pixels is already an independent IntArray copy, so zero buffer contention!).
                    val needsDetection = activeTracker?.needsDetection == true || refining?.tracker?.needsDetection == true
                    val relocate = needsDetection && captured - lastDetectorReconfirmNs >= RELOCATION_INTERVAL_NS
                    if (relocate) lastDetectorReconfirmNs = captured
                    val mpFuture = if ((token != null || relocate) && pixels != null) {
                        runCatching { mpExecutor.submit<List<DetectedObject>> { mpObjectDetector.detect(pixels.rotated(axes)) } }.getOrNull()
                    } else null
                    val uncertain = activeTracker?.needsPortraitRecheck(captured) == true &&
                        tracking.target?.backgroundSource?.subject?.id != RememberedComposition.SINGLE_FACE_NO_ID
                    val interval = if (uncertain) RELOCATION_INTERVAL_NS else DETECTOR_RECONFIRM_INTERVAL_NS
                    val due = token == null && !needsDetection && activeTracker != null &&
                        captured - lastDetectorReconfirmNs >= interval
                    fun recheck(): CompletableFuture<List<TrackedFace>>? {
                        if (!due || pixels == null) return null
                        val job = trackingSlot.startRecheck(tracking.generation, mpExecutor) {
                            val items = mpObjectDetector.detect(pixels.rotated(axes)).map { it.copy(box = axes.inverse.box(it.box)) }
                            AsyncDetections(captured, pose, lens, items, tracking.generation, pixels)
                        }
                        if (job != null) lastDetectorReconfirmNs = captured
                        return job
                    }
                    // Start early only while uncertain. A clear face lock usually skips the object detector.
                    val early = if (uncertain) recheck() else null
                    val tap = tapMetering.get()
                    val objectPick = token?.selection?.picked?.takeUnless { it.person }
                    val needAnonymousObjects = token != null && (objectPick == null || objectPick.label == "物体")
                    val sampleFaces = poseRequests.needsFaces() || (token != null && objectPick == null) || refining?.target?.outline?.person == true || watchPerson || runProactiveFace || tap != null
                    val owned = if (sampleFaces || needAnonymousObjects) copyImage() else null
                    val detectorRotation = captureFrame.rotation
                    val input = owned?.let { InputImage.fromBitmap(it.bitmap, detectorRotation) }
                    // The two readers share the request bitmap. Attach both release
                    // listeners before waiting so either task can finish first.
                    val faceTask = if (sampleFaces && input != null) {
                        owned.lease.retainUntilComplete(runCatching { detector?.process(input) }.getOrNull())
                    } else null
                    val objectTask = if (needAnonymousObjects && input != null) {
                        owned.lease.retainUntilComplete(runCatching { objectDetector?.process(input) }.getOrNull())
                    } else null
                    // The image claimed by CameraX can be one or two frames after
                    // gesture recognition. Finish following the finger on this image.
                    val tapPoint = token?.tapUv?.let { origin ->
                        val motion = pendingFrame.takeMotion(token)
                        if (motion != null && motion.wantsFrame(captured, frame)) {
                            motion.observe(captured, frame, SubjectPixels.read(image, frame, targetHeight = 128))
                        }
                        axes.point(motion?.resolve(captured, frame, origin) ?: origin)
                    }
                    val faceResult = faceTask?.awaitResult(token?.waitMs(SystemClock.elapsedRealtimeNanos(), 900L) ?: 900L)
                    val rawFaces = faceResult.orEmpty()
                    val rawObjects = objectTask?.awaitResult(token?.waitMs(SystemClock.elapsedRealtimeNanos(), 900L) ?: 900L).orEmpty()
                    if (runFilterPreview && pixels != null) {
                        lastFilterPreviewNs = captured
                        latestFilterPreview = pixels
                    }
                    val visibleFaces = rawFaces.mapNotNull { f ->
                        captureFrame.visibleBox(f.boundingBox, detectorRotation, requireCenter = true)?.let { b -> TrackedFace(f.trackingId, b, f.headEulerAngleY, f.headEulerAngleX) }
                    }
                    val captureFaces = verifyTapFace(visibleFaces, tapPoint) { point ->
                        if (token == null || token.selection != null || owned == null) emptyList()
                        else facesNearTap(owned.bitmap, captureFrame, point,
                            minOf(token.deadlineNs, SystemClock.elapsedRealtimeNanos() + 160_000_000L))
                    }
                    val established = if (sampleFaces) portraitContinuity.observe(captureFrame, captured, captureFaces)
                        else emptySet()
                    val trackedFaces = captureFaces.map { it.copy(box = axes.inverse.box(it.box)) }
                    val faceBoxes = trackedFaces.map { it.box }
                    val primaryBox = when {
                        faceBoxes.size == 1 -> faceBoxes.first()
                        faceBoxes.size >= 2 -> SubjectCandidates.unionOf(faceBoxes)
                        else -> null
                    }
                    val detected = when {
                        trackedFaces.size == 1 -> {
                            val (id, b) = trackedFaces.first()
                            val center = Uv((b.left + b.right) / 2.0, (b.top + b.bottom) / 2.0)
                            if (id != null && center.x in 0.0..1.0 && center.y in 0.0..1.0) {
                                SubjectPosition(id, center, b.right - b.left)
                            } else null
                        }
                        faceBoxes.size >= 2 && primaryBox != null -> {
                            val center = Uv((primaryBox.left + primaryBox.right) / 2.0, (primaryBox.top + primaryBox.bottom) / 2.0)
                            if (center.x in 0.0..1.0 && center.y in 0.0..1.0) {
                                SubjectPosition(RememberedComposition.GROUP_FACE_ID, center, primaryBox.right - primaryBox.left)
                            } else null
                        }
                        else -> null
                    }
                    val observation = Observation(captured, pose, lens, detected)
                    val target = tracking.target
                    // Follow the original face ID while it is available. Keep the fallback's
                    // search centred on the moving person for the first frame of a turn.
                    val anchor = target?.backgroundSource?.subject
                    val faceShift = if (activeTracker != null && pixels != null && anchor != null &&
                        !target.isCloseup && target.outline === activeTracker.outline) {
                        when {
                            anchor.id >= 0 -> activeTracker.followFace(observation, pixels, anchor, trackedFaces,
                                target.directFaceShift(observation, trackedFaces, null))
                            anchor.id == RememberedComposition.SINGLE_FACE_NO_ID && token == null && owned != null ->
                                activeTracker.followTapFace(observation, pixels, anchor, trackedFaces) { point ->
                                    val deadline = minOf(captured + RotationGuidance.FRESH_NS,
                                        SystemClock.elapsedRealtimeNanos() + 70_000_000L)
                                    facesNearTap(owned.bitmap, captureFrame, axes.point(point), deadline)
                                        .map { axes.inverse.box(it.box) }
                                }
                            else -> null
                        }
                    } else null
                    val recheckFaces = when {
                        uncertain -> early
                        faceShift == null -> recheck()
                        else -> null
                    }
                    recheckFaces?.complete(trackedFaces)
                    // Use the template search time for detection, then consume a ready
                    // result on this frame. Late results keep their original timestamp.
                    val firstPass = if (recheckFaces != null && faceShift == null && pixels != null)
                        activeTracker?.track(observation, pixels) else null
                    val pending = trackingSlot.take(tracking.generation)?.takeIf {
                        token == null && it.appliesTo(captured, pose, lens, tracking.generation)
                    }
                    val mpObjects = if (token != null) {
                        mpFuture?.awaitDetection(token.waitMs(SystemClock.elapsedRealtimeNanos(), MP_REQUEST_TIMEOUT_MS)).orEmpty()
                    } else if (relocate) {
                        // A detection-only track needs a dated box. Bound the wait to the current frame budget.
                        mpFuture?.awaitDetection(RELOCATION_WAIT_MS).orEmpty().map { it.copy(box = axes.inverse.box(it.box)) }
                    } else {
                        pending?.items.orEmpty()
                    }

                    val budget = token?.segmentation
                    var probedOutline: OutlineAttempt? = null
                    if (token != null && pixels != null && budget != null) {
                        val objectBoxes = rawObjects.mapNotNull { obj -> captureFrame.visibleBox(obj.boundingBox, detectorRotation) }
                        val people = mpObjects.filter { it.isPerson }
                        val bodies = people.map { it.box }
                        val roiBody = when {
                            token.selection != null && bodies.size > 1 -> {
                                val choices = SubjectCandidates.build(captureFaces.map { it.box }, objectBoxes, detectedObjects = mpObjects,
                                    trackedFaces = captureFaces).map(axes.inverse::candidate)
                                val picked = token.selection.resolve(empty.copy(observation = observation, trackedFaces = trackedFaces), choices)
                                picked?.takeIf { it.person && !it.isGroup && it.detectedBody }?.box?.let(axes::box)
                            }
                            tapPoint != null -> bodies.singleOrNull { tapPoint.x in it.left..it.right && tapPoint.y in it.top..it.bottom }
                            bodies.size == 1 -> bodies.single()
                            else -> null
                        }
                        val poseBounds = if (objectPick == null && (people.isNotEmpty() || faceBoxes.isNotEmpty()) &&
                            SystemClock.elapsedRealtimeNanos() < token.deadlineNs) {
                            val region = roiBody?.let { DetectionRegion.around(captureFrame, it) }?.takeIf { it.frame.crop != frame.crop }
                            val poseInput = region?.let { SubjectPixels.readRequest(image, it.frame) } ?: pixels.rotated(axes)
                            val future = mpExecutor.submit<PoseBounds?> { mpPoseDetector.estimateBodyBox(poseInput) }
                            val local = future.awaitDetection(token.waitMs(SystemClock.elapsedRealtimeNanos(), MP_REQUEST_TIMEOUT_MS))
                            if (region == null || local == null) local else {
                                val roi = region.bounds
                                local.copy(box = region.toViewport(local.box), legs = local.legs.copy(
                                    footMargin = 1 - roi.bottom + local.legs.footMargin * (roi.bottom - roi.top)))
                            }
                        } else null
                        var measured: ForegroundMask? = null
                        candidates = SubjectCandidates.build(captureFaces.map { it.box }, objectBoxes, tapPoint, mpObjects,
                            poseBounds?.box, poseBounds?.legs, captureFaces, forReconfirmation = token.selection != null,
                            establishedIds = established) { point ->
                            if (SystemClock.elapsedRealtimeNanos() >= token.deadlineNs) null
                            else budget.run(pixels, axes.inverse.point(point), segmenter::segment).also { measured = it }?.rotated(axes, point)
                        }
                        if (token.selection == null && tapPoint == null && input != null) {
                            candidates = SubjectCandidates.verifyPortraitGroup(candidates) {
                                val wait = token.waitMs(SystemClock.elapsedRealtimeNanos(), 160L)
                                if (wait == 0L) return@verifyPortraitGroup null
                                owned.lease.retainUntilComplete(runCatching { portraitVerifier.value?.process(input) }.getOrNull())
                                    ?.awaitResult(wait)
                                    ?.mapNotNull { captureFrame.visibleBox(it.boundingBox, detectorRotation, requireCenter = true) }
                            }
                        }
                        candidates = candidates.map(axes.inverse::candidate)
                        val first = candidates.firstOrNull()
                        if (measured != null && first != null && first.box == measured?.bounds && !first.syntheticTap) {
                            probedOutline = SubjectOutline.diagnose(observation, first.toSelectedSubject(), pixels,
                                segmenter::segment, budget = budget, measured = measured)
                        }
                    }
                    val picked = token?.selection?.let { selection ->
                        selection.resolve(empty.copy(observation = observation, trackedFaces = trackedFaces), candidates, SystemClock.elapsedRealtimeNanos())
                    } ?: candidates.firstOrNull { it.userPicked }
                    if (token?.selection != null) {
                        val visible = candidates.take(SubjectCandidates.MAX_CANDIDATES)
                        val resolved = if (picked != null && picked !in visible) visible.dropLast(1) + picked else visible
                        candidates = resolved.mapIndexed { index, c ->
                            c.copy(id = index + 1, userPicked = c === picked)
                        }
                    }
                    val tapFace = tap?.match(captured, trackedFaces)
                    if (tap != null && tap.id == null && captured >= tap.started) {
                        tapMetering.compareAndSet(tap, tapFace?.id?.let { tap.copy(id = it) })
                    }
                    fun memberFaces(candidate: SubjectCandidate): List<TrackedFace> {
                        val people = if (candidate.isGroup) candidate.members else listOf(candidate)
                        return people.mapNotNull { person -> person.associatedFace?.let { TrackedFace(person.associatedTrackingId, it) } }
                    }
                    val meteredMembers = when {
                        picked != null -> memberFaces(picked)
                        target != null -> target.meteringMembers(observation, trackedFaces)
                        tap != null -> listOfNotNull(tapFace)
                        token != null && candidates.isNotEmpty() -> memberFaces(candidates.first())
                        else -> trackedFaces
                    }
                    val metered = meteredMembers.map { it.box }
                    val lumaStats = sampleLumaStats(image, captureFrame, metered.map(axes::box))
                    val meanLuma = lumaStats?.meanLuma
                    val trackingDetections = if (token == null) mpObjects else mpObjects.map { it.copy(box = axes.inverse.box(it.box)) }
                    fun measure(tracker: SubjectTracker?): TrackedShift? {
                        if (tracker == null || pixels == null) return null
                        val estimate = if (tracker === activeTracker && firstPass != null) firstPass
                            else tracker.track(observation, pixels)
                        if (trackingDetections.isEmpty() && !(tracker.needsDetection && (relocate || token != null))) return estimate
                        val detectedNs = if (relocate || token != null) captured else pending?.capturedNs ?: captured
                        val detectedPixels = if (detectedNs == captured) pixels else pending?.pixels
                        val detectedFaces = if (detectedNs == captured) trackedFaces else pending?.faces.orEmpty()
                        return tracker.reconfirmWithDetections(observation, trackingDetections, estimate,
                            detectedNs, detectedPixels, detectedFaces)
                    }
                    val measured = faceShift ?: measure(activeTracker)
                    val shift = if (anchor?.id == RememberedComposition.BODY_OUTLINE_ID &&
                        activeTracker != null && measured != null && pixels != null) {
                        activeTracker.followBody(observation, pixels, trackedFaces, measured)
                    } else measured
                    val refinementShift = refining?.let {
                        val targetFace = it.target?.takeIf { plan -> plan.outline?.person == true &&
                            plan.backgroundSource.subject?.id != RememberedComposition.BODY_OUTLINE_ID }
                        if (targetFace != null) targetFace.directFaceShift(observation, trackedFaces, null) else measure(it.tracker)
                    }
                    val activeStep = tracking.step
                    val stepProgress = if (activeStep != null) activeStep.update(observation, pixels, shift) else null
                    val subjectBounds = picked?.box ?: target?.liveSubjectBounds(pose, lens, shift) ?: candidates.firstOrNull()?.box ?: primaryBox
                    val clutter = PhotoQualityEvaluator.estimateBackgroundClutter(pixels, subjectBounds)
                    SceneFrame(
                        sequence = ts,
                        capturedNs = captured,
                        geometry = frame,
                        observation = observation,
                        box = primaryBox,
                        background = null,
                        pixels = if (token != null || watchPerson || activeTracker != null) pixels else null,
                        follower = activeTracker?.outline,
                        refinement = refining, refinementShift = refinementShift,
                        shift = shift,
                        faces = faceBoxes,
                        meanLuma = meanLuma,
                        trackedFaces = trackedFaces,
                        meteredFaces = metered,
                        meteredMemberIds = meteredMembers.mapNotNull { it.id }.toSet(),
                        meteringTapNs = tap?.started,
                        stepProgress = stepProgress,
                        backgroundClutter = clutter,
                        lumaStats = lumaStats,
                        detectedObjects = if (token != null) mpObjects.map { it.copy(box = axes.inverse.box(it.box)) } +
                            rawObjects.mapNotNull { frame.visibleBox(it.boundingBox, detectorRotation)?.let { box ->
                                DetectedObject(box, "object", "物体", false, .50f)
                            } } else mpObjects,
                        axes = axes,
                        subjectGeneration = tracking.generation,
                        sampledFaces = faceResult != null,
                        segmentation = budget,
                        probedOutline = probedOutline,
                    )
                }
            } catch (t: Throwable) {
                if (!reportedFailure) Log.w("LumiCamera", "Composition observation unavailable", t)
                reportedFailure = true
                empty
            }
            deliver(result)
            poseRequests.offerFrame(captured) { poseRequest ->
                val trackedBox = if (poseRequest.selection.trackedGeneration == result.subjectGeneration) {
                    result.meteredFaces.singleOrNull() ?: result.observation?.let { obs ->
                        result.shift?.takeIf { it.confirmed && it.timeNs == captured }?.let {
                            tracking.target?.liveSubjectBounds(obs.pose, obs.lens, it)
                        }
                    }
                } else null
                val markers = poseRequest.selection.markers(result.trackedFaces, result.subjectGeneration, trackedBox)
                    ?: return@offerFrame null
                rewindPlanes(image)
                RecommendationFrame(result, image.toBitmap(), markers).use { it.jpeg() }
            }
            val token = request
            val owned = snapshot
            if (token != null && owned != null && result.pixels != null) {
                owned.lease.retain()
                val tap = candidates.firstOrNull { it.userPicked }?.seed ?: token.tapUv
                modelFrameReady(token, RecommendationFrame(result, owned.bitmap, candidates, tap, owned.lease::release))
            } else if (token != null) {
                pendingFrame.retry(token)
            }
        } finally {
            snapshot?.lease?.release()
            image.close()
            val elapsedMs = (SystemClock.elapsedRealtimeNanos() - analyzeStartNs) / 1_000_000L
            LumiTelemetry.recordAnalysisFrameLatency(elapsedMs)
        }
    }

    private fun rewindPlanes(image: ImageProxy) {
        for (plane in image.planes) {
            runCatching { plane.buffer.rewind() }
        }
    }

    private fun sampleLumaStats(image: ImageProxy, frame: FrameGeometry, faces: List<FaceBox>): LumaStats? {
        val yPlane = image.planes.firstOrNull() ?: return null
        val buf = yPlane.buffer.duplicate().apply { rewind() }
        val start = 0
        val ref = frame.referenceSize
        fun readY(nx: Double, ny: Double): Int? {
            val px = (nx.coerceIn(0.01, 0.99) * ref.width).toFloat()
            val py = (ny.coerceIn(0.01, 0.99) * ref.height).toFloat()
            val raw = frame.referenceToAnalysis(px, py)
            val rx = raw.x.toInt().coerceIn(0, image.width - 1)
            val ry = raw.y.toInt().coerceIn(0, image.height - 1)
            val idx = start + ry * yPlane.rowStride + rx * yPlane.pixelStride
            return if (idx in 0 until buf.limit()) buf.get(idx).toInt() and 0xFF else null
        }

        return viewportLumaStats(faces, YuvRange.of(image), ::readY)
    }

    override fun close() {
        poseRequests.close()
        pendingFrame.await(null)
        trackingSlot.replace()
        warmUp.cancel(false)
        mpExecutor.shutdown()
        runCatching { detector?.close() }
        if (portraitVerifier.isInitialized()) runCatching { portraitVerifier.value?.close() }
        runCatching { objectDetector?.close() }
        runCatching { mpObjectDetector.close() }
        runCatching { mpPoseDetector.close() }
        runCatching { segmenter.close() }
    }

    companion object {
        private const val PROACTIVE_FACE_INTERVAL_NS = 350_000_000L
        private const val FILTER_PREVIEW_INTERVAL_NS = 360_000_000L
        internal const val RELOCATION_INTERVAL_NS = 180_000_000L
        private const val RELOCATION_WAIT_MS = 150L
        private const val DETECTOR_RECONFIRM_INTERVAL_NS = 600_000_000L
        private const val MP_REQUEST_TIMEOUT_MS = 450L
    }
}

internal fun viewportLumaStats(faces: List<FaceBox>, range: YuvRange, rawY: (Double, Double) -> Int?): LumaStats? {
    val readY: (Double, Double) -> Int? = { x, y -> rawY(x, y)?.let(range::luma) }
    val subjectBox = faces.singleOrNull()
    var sum = 0
    var count = 0
    var highlights = 0
    var shadows = 0
    var leftSum = 0; var leftCount = 0
    var rightSum = 0; var rightCount = 0
    var topSum = 0; var topCount = 0
    var bottomSum = 0; var bottomCount = 0
    var brightWeightSum = 0.0
    var brightX = 0.0
    var brightY = 0.0
    for (row in 1..6) {
        val ny = row / 7.0
        for (col in 1..6) {
            val nx = col / 7.0
            val y = readY(nx, ny) ?: continue
            sum += y
            count++
            if (y >= 242) highlights++
            if (y <= 24) shadows++
            if (col <= 2) { leftSum += y; leftCount++ }
            if (col >= 5) { rightSum += y; rightCount++ }
            if (row <= 2) { topSum += y; topCount++ }
            if (row >= 5) { bottomSum += y; bottomCount++ }
            if (y >= 175) {
                val w = (y - 165).toDouble()
                brightWeightSum += w
                brightX += nx * w
                brightY += ny * w
            }
        }
    }
    if (count == 0) return null
    val meanLuma = sum / count
    val readings = faces.mapNotNull { faceLight(it, readY) }
    val diff = readings.mapNotNull { it.contrast }.takeIf { it.isNotEmpty() }?.average()?.toInt()
    val highlightSpot = if (brightWeightSum > 0.0) {
        com.lumi.camera.guidance.Uv(
            (brightX / brightWeightSum).coerceIn(0.08, 0.92),
            (brightY / brightWeightSum).coerceIn(0.08, 0.92),
        )
    } else null

    var sLeft: Int? = null
    var sRight: Int? = null
    var sTop: Int? = null
    var sBottom: Int? = null
    if (subjectBox != null) {
        val cheeks = cheekMedians(subjectBox, readY)
        sLeft = cheeks.first
        sRight = cheeks.second
        sTop = facePatch(subjectBox, .5, .24, readY)
        sBottom = facePatch(subjectBox, .5, .76, readY)
    }

    val lightGuidance = LightFinder.analyze(
        LightSample(
            meanLuma = meanLuma,
            leftMean = if (leftCount > 0) leftSum / leftCount else meanLuma,
            rightMean = if (rightCount > 0) rightSum / rightCount else meanLuma,
            topMean = if (topCount > 0) topSum / topCount else meanLuma,
            bottomMean = if (bottomCount > 0) bottomSum / bottomCount else meanLuma,
            subjectVsBgDiff = diff,
            subjectLeftMean = sLeft,
            subjectRightMean = sRight,
            subjectTopMean = sTop,
            subjectBottomMean = sBottom,
            highlightSpot = highlightSpot,
            hasFace = faces.isNotEmpty(),
            darkestFace = readings.minOfOrNull { it.median },
            brightestFace = readings.maxOfOrNull { it.median },
            group = faces.size > 1,
        ),
    )
    return LumaStats(
        meanLuma = meanLuma,
        highlightClipPct = highlights * 100 / count,
        shadowClipPct = shadows * 100 / count,
        subjectVsBgDiff = diff,
        lightGuidance = lightGuidance,
        headLine = headLineFor(faces, readY),
    )
}
