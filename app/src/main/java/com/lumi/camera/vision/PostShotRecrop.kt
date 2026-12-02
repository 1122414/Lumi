package com.lumi.camera.vision

import android.content.ContentValues
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Matrix
import android.graphics.Paint
import android.media.ExifInterface
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import com.google.android.gms.tasks.Tasks
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.face.FaceDetection
import com.google.mlkit.vision.face.FaceDetectorOptions
import com.google.mlkit.vision.objects.ObjectDetection
import com.google.mlkit.vision.objects.defaults.ObjectDetectorOptions
import com.lumi.camera.shotplan.DirectorCue
import com.lumi.camera.shotplan.PhotoQualityEvaluator
import com.lumi.camera.shotplan.PhotoQualityScore
import com.lumi.camera.shotplan.SubjectCandidates
import java.util.concurrent.TimeUnit
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sin

internal enum class RecropAspect(
    val wire: String,
    val label: String,
    val ratioWOverH: Float?,
) {
    ORIGINAL("orig", "原比例", null),
    RATIO_4_5("4_5", "4:5", 4f / 5f),
    RATIO_1_1("1_1", "1:1", 1f),
    RATIO_16_9("16_9", "16:9", 16f / 9f);
}

internal data class DetectedPhotoSubject(
    val subjectBounds: FaceBox?,
    val faceBox: FaceBox?,
)

internal data class NormalizedCrop(
    val left: Float,
    val top: Float,
    val right: Float,
    val bottom: Float,
) {
    val width: Float get() = (right - left).coerceAtLeast(0f)
    val height: Float get() = (bottom - top).coerceAtLeast(0f)

    fun isMeaningfullyDifferentFrom(other: NormalizedCrop, minDelta: Float = 0.055f): Boolean =
        abs(left - other.left) + abs(top - other.top) + abs(right - other.right) + abs(bottom - other.bottom) >= minDelta * 2f

    fun isNearFullFrame(): Boolean = width >= 0.94f && height >= 0.94f

    companion object {
        val FULL = NormalizedCrop(0f, 0f, 1f, 1f)
    }
}

internal data class RecropProposal(
    val id: String,
    val title: String,
    val subtitle: String,
    val crop: NormalizedCrop,
)

internal data class PostShotReview(
    val photoUri: Uri,
    val summary: String,
    val proposals: List<RecropProposal>,
    val qualityScore: PhotoQualityScore? = null,
    val capturedAtMs: Long = System.currentTimeMillis(),
    val rollDeg: Double? = null,
    val subjectBounds: FaceBox? = null,
    val faceBox: FaceBox? = null,
) {
    /**
     * Suggested straighten angle (degrees to rotate the photo to level the horizon).
     * Active when camera tilt was noticeably off-level (1.5°..12°).
     */
    val recommendedStraightenDeg: Float
        get() {
            val r = rollDeg ?: return 0f
            if (abs(r) < 1.5 || abs(r) > 12.0) return 0f
            return ((-r * 10.0).roundToInt() / 10.0).toFloat()
        }
}

internal object PostShotRecrop {
    private const val MAX_RECROP_EDGE = 4096

    fun buildReview(
        photoUri: Uri,
        subjectBounds: FaceBox?,
        rollDeg: Double?,
        wasReady: Boolean,
        reason: String?,
        directorCue: DirectorCue?,
        meanLuma: Int? = null,
        zoomRatio: Float = 1f,
        backgroundClutter: Double? = null,
        unresolvedStep: Boolean = false,
        faceBox: FaceBox? = null,
        surfaceRotation: Int = android.view.Surface.ROTATION_0,
        aspectRatio: com.lumi.camera.camera.CaptureAspectRatio = com.lumi.camera.camera.CaptureAspectRatio.RATIO_3_4,
        subjectVsBgDiff: Int? = null,
        highlightClipPct: Int? = null,
        shadowClipPct: Int? = null,
        isStaticEstimate: Boolean = false,
    ): PostShotReview {
        val mappedSubject = subjectBounds?.let { mapPortraitBoxToSavedPhoto(it, surfaceRotation, aspectRatio) }
        val mappedFace = faceBox?.let { mapPortraitBoxToSavedPhoto(it, surfaceRotation, aspectRatio) }
        val isLandscape = surfaceRotation == android.view.Surface.ROTATION_90 ||
            surfaceRotation == android.view.Surface.ROTATION_270
        val imageAspect = when (aspectRatio) {
            com.lumi.camera.camera.CaptureAspectRatio.FULL -> if (isLandscape) 20f / 9f else 9f / 20f
            com.lumi.camera.camera.CaptureAspectRatio.RATIO_1_1 -> 1f
            com.lumi.camera.camera.CaptureAspectRatio.RATIO_9_16 -> if (isLandscape) 16f / 9f else 9f / 16f
            com.lumi.camera.camera.CaptureAspectRatio.RATIO_3_4 -> if (isLandscape) 4f / 3f else 3f / 4f
        }
        val summary = reviewSummary(mappedSubject, rollDeg, wasReady, reason, directorCue)
        val proposals = generateProposals(mappedSubject, mappedFace, imageAspect = imageAspect)
        val quality = PhotoQualityEvaluator.evaluate(
            subjectBounds = subjectBounds,
            rollDeg = rollDeg,
            wasReady = wasReady,
            meanLuma = meanLuma,
            zoomRatio = zoomRatio,
            backgroundClutter = backgroundClutter,
            unresolvedStep = unresolvedStep,
            directorCue = directorCue,
            hasFace = mappedFace != null || faceBox != null,
            subjectVsBgDiff = subjectVsBgDiff,
            highlightClipPct = highlightClipPct,
            shadowClipPct = shadowClipPct,
            isStaticEstimate = isStaticEstimate,
        )
        return PostShotReview(
            photoUri = photoUri,
            summary = summary,
            proposals = proposals,
            qualityScore = quality,
            rollDeg = rollDeg,
            subjectBounds = mappedSubject,
            faceBox = mappedFace,
        )
    }

    /**
     * Exact maximum scale factor f in (0, 1] for an axis-aligned rectangle of the same aspect
     * ratio inscribed inside a rotated (imageW x imageH) rectangle. Guarantees zero black corners.
     */
    internal fun inscribedScaleForRotation(imageW: Float, imageH: Float, angleDeg: Float): Float {
        if (imageW <= 0f || imageH <= 0f) return 1f
        val absAngle = abs(angleDeg).coerceAtMost(25f)
        if (absAngle < 0.05f) return 1f
        val rad = Math.toRadians(absAngle.toDouble())
        val c = cos(rad)
        val s = sin(rad)
        val maxRatio = max(imageW / imageH, imageH / imageW).toDouble()
        return (1.0 / (c + maxRatio * s)).toFloat().coerceIn(0.45f, 1.0f)
    }

    /**
     * Computes the maximum normalized (w, h) inside [0,1]x[0,1] that yields the requested
     * [aspect] on an image of ratio [imageAspect] (width / height).
     */
    internal fun maxNormalizedBoxForAspect(imageAspect: Float, aspect: RecropAspect): Pair<Float, Float> {
        val target = aspect.ratioWOverH ?: return 1f to 1f
        val safeImg = imageAspect.coerceIn(0.25f, 4.0f)
        val normRatio = target / safeImg
        return if (normRatio >= 1f) {
            1f to (1f / normRatio).coerceIn(0.20f, 1f)
        } else {
            normRatio.coerceIn(0.20f, 1f) to 1f
        }
    }

    /**
     * Produces a subject-centered normalized crop for switching aspect ratios without slicing off
     * faces or subjects.
     */
    internal fun cropForAspect(
        subjectBounds: FaceBox?,
        faceBox: FaceBox?,
        imageAspect: Float,
        aspect: RecropAspect,
    ): NormalizedCrop {
        if (aspect == RecropAspect.ORIGINAL) return NormalizedCrop.FULL
        val (maxW, maxH) = maxNormalizedBoxForAspect(imageAspect, aspect)
        val anchor = faceBox ?: subjectBounds
        val cx = anchor?.let { ((it.left + it.right) * 0.5).toFloat() } ?: 0.5f
        val cy = if (faceBox != null) {
            // Keep eyes near upper third when switching to 1:1 / 16:9 / 4:5
            val fh = (faceBox.bottom - faceBox.top).toFloat()
            val eyeY = faceBox.top.toFloat() + fh * 0.38f
            (eyeY + (0.5f - 0.36f) * maxH).coerceIn(0.15f, 0.85f)
        } else {
            anchor?.let { ((it.top + it.bottom) * 0.5).toFloat() } ?: 0.5f
        }
        val left = (cx - maxW / 2f).coerceIn(0f, 1f - maxW)
        val top = (cy - maxH / 2f).coerceIn(0f, 1f - maxH)
        return NormalizedCrop(
            left = left,
            top = top,
            right = (left + maxW).coerceAtMost(1f),
            bottom = (top + maxH).coerceAtMost(1f),
        )
    }

    /**
     * Remaps portrait 3:4 ImageAnalysis UV boxes into the upright saved-photo UV coordinate space
     * after accounting for device orientation (landscape/upside-down captures) and aspect-ratio
     * center cropping (1:1 / 9:16).
     */
    internal fun mapPortraitBoxToSavedPhoto(
        box: FaceBox,
        surfaceRotation: Int,
        aspectRatio: com.lumi.camera.camera.CaptureAspectRatio,
    ): FaceBox? {
        val rotated = when (surfaceRotation) {
            android.view.Surface.ROTATION_90 -> FaceBox(
                left = box.top,
                top = 1.0 - box.right,
                right = box.bottom,
                bottom = 1.0 - box.left,
            )
            android.view.Surface.ROTATION_270 -> FaceBox(
                left = 1.0 - box.bottom,
                top = box.left,
                right = 1.0 - box.top,
                bottom = box.right,
            )
            android.view.Surface.ROTATION_180 -> FaceBox(
                left = 1.0 - box.right,
                top = 1.0 - box.bottom,
                right = 1.0 - box.left,
                bottom = 1.0 - box.top,
            )
            else -> box
        }
        if (aspectRatio == com.lumi.camera.camera.CaptureAspectRatio.RATIO_3_4 ||
            aspectRatio == com.lumi.camera.camera.CaptureAspectRatio.FULL) {
            return rotated
        }
        val isLandscape = surfaceRotation == android.view.Surface.ROTATION_90 ||
            surfaceRotation == android.view.Surface.ROTATION_270
        val baseW = if (isLandscape) 4000 else 3000
        val baseH = if (isLandscape) 3000 else 4000
        val cropRect = aspectRatio.cropRectFor(baseW, baseH)
        val cLeft = cropRect.left.toDouble() / baseW
        val cTop = cropRect.top.toDouble() / baseH
        val cW = cropRect.width.toDouble() / baseW
        val cH = cropRect.height.toDouble() / baseH
        if (cW <= 0.0 || cH <= 0.0) return rotated
        val mappedLeft = ((rotated.left - cLeft) / cW).coerceIn(0.0, 1.0)
        val mappedTop = ((rotated.top - cTop) / cH).coerceIn(0.0, 1.0)
        val mappedRight = ((rotated.right - cLeft) / cW).coerceIn(0.0, 1.0)
        val mappedBottom = ((rotated.bottom - cTop) / cH).coerceIn(0.0, 1.0)
        if (mappedRight - mappedLeft < 0.02 || mappedBottom - mappedTop < 0.02) return null
        return FaceBox(mappedLeft, mappedTop, mappedRight, mappedBottom)
    }

    internal fun reviewSummary(
        subjectBounds: FaceBox?,
        rollDeg: Double?,
        wasReady: Boolean,
        reason: String?,
        directorCue: DirectorCue?,
    ): String {
        val tilt = rollDeg?.let { abs(it) }
        return when {
            tilt != null && tilt > 2.5 ->
                "画面倾斜 ${"%.1f".format(tilt)}°，已准备一键拉平与二次精裁"
            directorCue != null && !wasReady ->
                "${directorCue.category.badge}提示：${directorCue.tip} · 可拖拽微调精裁"
            subjectBounds != null && (subjectBounds.left < 0.06 || subjectBounds.right > 0.94) ->
                "主体略贴边，已生成三分与聚焦精裁方案"
            wasReady && !reason.isNullOrBlank() ->
                "成片已对齐（$reason）· 可切换画幅或拖拽精裁"
            wasReady ->
                "构图稳定自然 · 可一键对比二次构图与画幅"
            else ->
                "已保存原图 · 支持自动拉平、多画幅与手势微调"
        }
    }

    internal fun generateProposals(
        subjectBounds: FaceBox?,
        faceBox: FaceBox? = null,
        imageAspect: Float = 3f / 4f,
        aspect: RecropAspect = RecropAspect.ORIGINAL,
    ): List<RecropProposal> {
        val box = subjectBounds ?: faceBox ?: FaceBox(0.30, 0.24, 0.70, 0.78)
        val cx = ((box.left + box.right) / 2.0).toFloat().coerceIn(0.10f, 0.90f)
        val cy = ((box.top + box.bottom) / 2.0).toFloat().coerceIn(0.12f, 0.88f)
        val sw = (box.right - box.left).toFloat().coerceIn(0.08f, 0.90f)
        val sh = (box.bottom - box.top).toFloat().coerceIn(0.10f, 0.90f)
        val (maxAspectW, maxAspectH) = maxNormalizedBoxForAspect(imageAspect, aspect)

        val candidates = mutableListOf<RecropProposal>()

        // 1. Portrait half-body & eye-line close-ups when a face is detected.
        if (faceBox != null) {
            val fw = (faceBox.right - faceBox.left).toFloat().coerceIn(0.04f, 0.90f)
            val fh = (faceBox.bottom - faceBox.top).toFloat().coerceIn(0.04f, 0.90f)
            val fcx = ((faceBox.left + faceBox.right) / 2.0).toFloat()
            val eyeY = (faceBox.top.toFloat() + fh * 0.38f).coerceIn(0.08f, 0.88f)

            if (fw <= 0.34f && fh <= 0.36f) {
                val scale = max(fw * 3.0f / maxAspectW, fh * 2.85f / maxAspectH).coerceIn(0.40f, 0.72f)
                val cropW = (maxAspectW * scale).coerceIn(0.32f, maxAspectW)
                val cropH = (maxAspectH * scale).coerceIn(0.32f, maxAspectH)
                // Anchor eye line near upper third (y ≈ 0.34) with 14–18% headroom
                val halfCrop = fitCropWithAspect(
                    desiredCenterX = fcx,
                    desiredCenterY = eyeY + (0.5f - 0.34f) * cropH,
                    cropW = cropW,
                    cropH = cropH,
                    containBox = faceBox,
                )
                if (!halfCrop.isNearFullFrame()) {
                    candidates += RecropProposal(
                        id = "half_body_closeup",
                        title = "半身人像",
                        subtitle = "眼睛落上三分线，收出电影感半身",
                        crop = halfCrop,
                    )
                }
            }
            if (fw <= 0.28f && fh <= 0.30f) {
                val scale = max(fw * 2.05f / maxAspectW, fh * 2.05f / maxAspectH).coerceIn(0.30f, 0.50f)
                val cropW = (maxAspectW * scale).coerceIn(0.26f, maxAspectW)
                val cropH = (maxAspectH * scale).coerceIn(0.26f, maxAspectH)
                val faceCrop = fitCropWithAspect(
                    desiredCenterX = fcx,
                    desiredCenterY = eyeY + (0.5f - 0.36f) * cropH,
                    cropW = cropW,
                    cropH = cropH,
                    containBox = faceBox,
                )
                if (!faceCrop.isNearFullFrame() && candidates.none { !faceCrop.isMeaningfullyDifferentFrom(it.crop) }) {
                    candidates += RecropProposal(
                        id = "face_closeup",
                        title = "神态特写",
                        subtitle = "眼睛黄金上三分，突出眼神与肤质光影",
                        crop = faceCrop,
                    )
                }
            }
        }

        // 2. Meaningful Rule-of-Thirds recrop (20–36% tighter, respects breathing room side).
        val openRight = 1.0 - box.right
        val openLeft = box.left
        val placeLeft = if (abs(openRight - openLeft) >= 0.06) openRight > openLeft else cx <= 0.5f
        val targetThirdX = if (placeLeft) 0.34f else 0.66f
        val thirdScale = max(0.64f, min(0.82f, max(sw / (0.56f * maxAspectW), sh / (0.72f * maxAspectH))))
        val thirdW = (maxAspectW * thirdScale).coerceIn(0.34f, maxAspectW)
        val thirdH = (maxAspectH * thirdScale).coerceIn(0.34f, maxAspectH)
        val thirdCenterY = if (faceBox != null) {
            val fh = (faceBox.bottom - faceBox.top).toFloat()
            val eyeY = faceBox.top.toFloat() + fh * 0.38f
            eyeY + (0.5f - 0.35f) * thirdH
        } else {
            cy + (0.5f - 0.46f) * thirdH
        }
        val thirdCrop = fitCropWithAspect(
            desiredCenterX = cx + (0.5f - targetThirdX) * thirdW,
            desiredCenterY = thirdCenterY,
            cropW = thirdW,
            cropH = thirdH,
            containBox = faceBox ?: box,
        )
        if (!thirdCrop.isNearFullFrame() && candidates.none { !thirdCrop.isMeaningfullyDifferentFrom(it.crop) }) {
            val sideLabel = if (placeLeft) "左三分" else "右三分"
            candidates += RecropProposal(
                id = "rule_of_thirds",
                title = "${sideLabel}精裁",
                subtitle = "主体落${sideLabel}线，另一侧留出舒展呼吸感",
                crop = thirdCrop,
            )
        }

        // 3. Decisive tight subject focus (trims cluttered borders cleanly).
        val tightScale = max(0.56f, min(0.76f, max(sw * 1.38f / maxAspectW, sh * 1.24f / maxAspectH)))
        val tightW = (maxAspectW * tightScale).coerceIn(0.32f, maxAspectW)
        val tightH = (maxAspectH * tightScale).coerceIn(0.32f, maxAspectH)
        val tightCrop = fitCropWithAspect(
            desiredCenterX = cx,
            desiredCenterY = (cy - sh * 0.04f).coerceIn(0.14f, 0.86f),
            cropW = tightW,
            cropH = tightH,
            containBox = box,
        )
        if (!tightCrop.isNearFullFrame() && candidates.none { !tightCrop.isMeaningfullyDifferentFrom(it.crop) }) {
            candidates += RecropProposal(
                id = "tight_focus",
                title = "聚焦特写",
                subtitle = "利落裁去杂乱边缘，画面更集中",
                crop = tightCrop,
            )
        }

        // 4. Fallback balanced trim if subject already dominates frame.
        if (candidates.size < 2) {
            val centerScale = max(0.74f, min(0.86f, max(sw * 1.18f / maxAspectW, sh * 1.14f / maxAspectH)))
            val cW = (maxAspectW * centerScale).coerceIn(0.34f, maxAspectW)
            val cH = (maxAspectH * centerScale).coerceIn(0.34f, maxAspectH)
            val centerCrop = fitCropWithAspect(
                desiredCenterX = cx,
                desiredCenterY = cy,
                cropW = cW,
                cropH = cH,
                containBox = box,
            )
            if (!centerCrop.isNearFullFrame() && candidates.none { !centerCrop.isMeaningfullyDifferentFrom(it.crop) }) {
                candidates += RecropProposal(
                    id = "balanced_center",
                    title = "居中平衡",
                    subtitle = "收紧四周边界，重心更稳",
                    crop = centerCrop,
                )
            }
        }

        return candidates.take(3)
    }

    private fun fitCropWithAspect(
        desiredCenterX: Float,
        desiredCenterY: Float,
        cropW: Float,
        cropH: Float,
        containBox: FaceBox,
    ): NormalizedCrop {
        val margin = 0.03f
        val needW = ((containBox.right - containBox.left).toFloat() + margin * 2f).coerceIn(0.24f, 1.0f)
        val needH = ((containBox.bottom - containBox.top).toFloat() + margin * 2f).coerceIn(0.24f, 1.0f)
        val growFactor = max(1f, max(needW / cropW.coerceAtLeast(0.05f), needH / cropH.coerceAtLeast(0.05f)))
        val maxGrow = min(1f / cropW.coerceAtLeast(0.05f), 1f / cropH.coerceAtLeast(0.05f))
        val appliedGrow = min(growFactor, maxGrow)
        val w = (cropW * appliedGrow).coerceIn(0.24f, 1.0f)
        val h = (cropH * appliedGrow).coerceIn(0.24f, 1.0f)

        var left = (desiredCenterX - w / 2f).coerceIn(0f, 1f - w)
        var top = (desiredCenterY - h / 2f).coerceIn(0f, 1f - h)

        val subjLeft = (containBox.left.toFloat() - margin).coerceAtLeast(0f)
        val subjRight = (containBox.right.toFloat() + margin).coerceAtMost(1f)
        val subjTop = (containBox.top.toFloat() - margin).coerceAtLeast(0f)
        val subjBottom = (containBox.bottom.toFloat() + margin).coerceAtMost(1f)

        if (subjLeft < left) left = subjLeft
        if (subjRight > left + w) left = (subjRight - w).coerceIn(0f, 1f - w)
        if (subjTop < top) top = subjTop
        if (subjBottom > top + h) top = (subjBottom - h).coerceIn(0f, 1f - h)

        return NormalizedCrop(
            left = left.coerceIn(0f, 1f - w),
            top = top.coerceIn(0f, 1f - h),
            right = (left + w).coerceIn(w, 1f),
            bottom = (top + h).coerceIn(h, 1f),
        )
    }

    /**
     * Lightweight on-device ML Kit detection for historical gallery photos that lack capture-time
     * subject metadata. Runs on a background IO thread (~60–100ms on a 1080px preview bitmap).
     */
    fun detectSubjectInBitmap(bitmap: Bitmap): DetectedPhotoSubject? {
        if (bitmap.width < 32 || bitmap.height < 32) return null
        val image = InputImage.fromBitmap(bitmap, 0)
        val bw = bitmap.width.toDouble()
        val bh = bitmap.height.toDouble()

        val faceDetector = runCatching {
            FaceDetection.getClient(
                FaceDetectorOptions.Builder()
                    .setPerformanceMode(FaceDetectorOptions.PERFORMANCE_MODE_FAST)
                    .build(),
            )
        }.getOrNull()
        try {
            val faces = faceDetector?.let {
                runCatching { Tasks.await(it.process(image), 1200, TimeUnit.MILLISECONDS) }.getOrNull()
            }.orEmpty()
            val largestFace = faces.maxByOrNull { it.boundingBox.width() * it.boundingBox.height() }
            if (largestFace != null) {
                val r = largestFace.boundingBox
                val faceBox = FaceBox(
                    left = (r.left / bw).coerceIn(0.0, 0.98),
                    top = (r.top / bh).coerceIn(0.0, 0.98),
                    right = (r.right / bw).coerceIn(0.02, 1.0),
                    bottom = (r.bottom / bh).coerceIn(0.02, 1.0),
                )
                return DetectedPhotoSubject(
                    subjectBounds = SubjectCandidates.expandFaceToUpperBody(faceBox),
                    faceBox = faceBox,
                )
            }
        } finally {
            runCatching { faceDetector?.close() }
        }

        val objectDetector = runCatching {
            ObjectDetection.getClient(
                ObjectDetectorOptions.Builder()
                    .setDetectorMode(ObjectDetectorOptions.SINGLE_IMAGE_MODE)
                    .build(),
            )
        }.getOrNull()
        try {
            val objects = objectDetector?.let {
                runCatching { Tasks.await(it.process(image), 1200, TimeUnit.MILLISECONDS) }.getOrNull()
            }.orEmpty()
            val largestObj = objects.maxByOrNull { it.boundingBox.width() * it.boundingBox.height() }
            if (largestObj != null) {
                val r = largestObj.boundingBox
                val box = FaceBox(
                    left = (r.left / bw).coerceIn(0.0, 0.98),
                    top = (r.top / bh).coerceIn(0.0, 0.98),
                    right = (r.right / bw).coerceIn(0.02, 1.0),
                    bottom = (r.bottom / bh).coerceIn(0.02, 1.0),
                )
                return DetectedPhotoSubject(subjectBounds = box, faceBox = null)
            }
        } finally {
            runCatching { objectDetector?.close() }
        }
        return null
    }

    /**
     * Rotates [src] by [straightenDeg] and extracts its exact largest inscribed axis-aligned
     * rectangle (zero black corners). Returns [src] directly when angle is negligible.
     */
    internal fun straightenBitmapInscribed(src: Bitmap, straightenDeg: Float): Bitmap {
        if (abs(straightenDeg) < 0.05f) return src
        val scale = inscribedScaleForRotation(src.width.toFloat(), src.height.toFloat(), straightenDeg)
        val outW = (src.width * scale).roundToInt().coerceIn(1, src.width)
        val outH = (src.height * scale).roundToInt().coerceIn(1, src.height)
        val out = Bitmap.createBitmap(outW, outH, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(out)
        val matrix = Matrix().apply {
            postTranslate(-src.width / 2f, -src.height / 2f)
            postRotate(straightenDeg)
            postTranslate(outW / 2f, outH / 2f)
        }
        val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
        canvas.drawBitmap(src, matrix, paint)
        return out
    }

    fun loadPreviewBitmap(context: Context, uri: Uri, maxEdge: Int = 1080): Bitmap? = try {
        val resolver = context.contentResolver
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        resolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, bounds) }
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) {
            null
        } else {
            var sample = 1
            while (max(bounds.outWidth, bounds.outHeight) / (sample * 2) >= maxEdge) sample *= 2
            val decode = BitmapFactory.Options().apply { inSampleSize = sample }
            val raw = resolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, decode) }
            raw?.let { applyExifOrientation(context, uri, it) }
        }
    } catch (_: Throwable) {
        null
    }

    fun saveCroppedCopy(
        context: Context,
        sourceUri: Uri,
        crop: NormalizedCrop,
        suffix: String,
        straightenDeg: Float = 0f,
    ): Uri? {
        val resolver = context.contentResolver
        var upright: Bitmap? = null
        var straightened: Bitmap? = null
        var cropped: Bitmap? = null
        var insertedUri: Uri? = null
        return try {
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            resolver.openInputStream(sourceUri)?.use { BitmapFactory.decodeStream(it, null, bounds) }
            if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null

            var sample = 1
            while (max(bounds.outWidth, bounds.outHeight) / sample > MAX_RECROP_EDGE) sample *= 2
            val decodeOpts = BitmapFactory.Options().apply {
                inSampleSize = sample
                inPreferredConfig = Bitmap.Config.ARGB_8888
            }
            val full = resolver.openInputStream(sourceUri)?.use { BitmapFactory.decodeStream(it, null, decodeOpts) }
                ?: return null
            upright = applyExifOrientation(context, sourceUri, full)
            straightened = straightenBitmapInscribed(upright!!, straightenDeg)
            val src = straightened!!
            val x = (crop.left * src.width).roundToInt().coerceIn(0, src.width - 1)
            val y = (crop.top * src.height).roundToInt().coerceIn(0, src.height - 1)
            val w = (crop.width * src.width).roundToInt().coerceIn(1, src.width - x)
            val h = (crop.height * src.height).roundToInt().coerceIn(1, src.height - y)
            cropped = Bitmap.createBitmap(src, x, y, w, h)

            val displayName = "Lumi_${suffix}_${System.currentTimeMillis()}.jpg"
            val values = ContentValues().apply {
                put(MediaStore.Images.Media.DISPLAY_NAME, displayName)
                put(MediaStore.Images.Media.MIME_TYPE, "image/jpeg")
                if (Build.VERSION.SDK_INT >= 29) {
                    put(MediaStore.Images.Media.RELATIVE_PATH, Environment.DIRECTORY_PICTURES + "/Lumi")
                    put(MediaStore.Images.Media.IS_PENDING, 1)
                } else {
                    @Suppress("DEPRECATION")
                    val dir = java.io.File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_PICTURES), "Lumi")
                    runCatching { dir.mkdirs() }
                    @Suppress("DEPRECATION")
                    put(MediaStore.Images.Media.DATA, java.io.File(dir, displayName).absolutePath)
                }
            }
            val dest = resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values) ?: return null
            insertedUri = dest
            val ok = resolver.openOutputStream(dest)?.use { out ->
                cropped!!.compress(Bitmap.CompressFormat.JPEG, 94, out)
            } == true
            if (!ok) {
                runCatching { resolver.delete(dest, null, null) }
                insertedUri = null
                return null
            }
            if (Build.VERSION.SDK_INT >= 29) {
                val publish = ContentValues().apply { put(MediaStore.Images.Media.IS_PENDING, 0) }
                resolver.update(dest, publish, null, null)
            }
            insertedUri = null
            dest
        } catch (_: Throwable) {
            insertedUri?.let { orphan -> runCatching { resolver.delete(orphan, null, null) } }
            null
        } finally {
            if (cropped != null && cropped !== straightened && cropped !== upright && !cropped!!.isRecycled) cropped!!.recycle()
            if (straightened != null && straightened !== upright && !straightened!!.isRecycled) straightened!!.recycle()
            if (upright != null && !upright!!.isRecycled) upright!!.recycle()
        }
    }

    private fun applyExifOrientation(context: Context, uri: Uri, bitmap: Bitmap): Bitmap {
        val orientation = runCatching {
            context.contentResolver.openInputStream(uri)?.use { stream ->
                ExifInterface(stream).getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL)
            }
        }.getOrNull() ?: ExifInterface.ORIENTATION_NORMAL
        val matrix = Matrix()
        when (orientation) {
            ExifInterface.ORIENTATION_ROTATE_90 -> matrix.postRotate(90f)
            ExifInterface.ORIENTATION_ROTATE_180 -> matrix.postRotate(180f)
            ExifInterface.ORIENTATION_ROTATE_270 -> matrix.postRotate(270f)
            ExifInterface.ORIENTATION_FLIP_HORIZONTAL -> matrix.postScale(-1f, 1f)
            ExifInterface.ORIENTATION_FLIP_VERTICAL -> matrix.postScale(1f, -1f)
            ExifInterface.ORIENTATION_TRANSPOSE -> { matrix.postRotate(90f); matrix.postScale(-1f, 1f) }
            ExifInterface.ORIENTATION_TRANSVERSE -> { matrix.postRotate(270f); matrix.postScale(-1f, 1f) }
            else -> return bitmap
        }
        val rotated = Bitmap.createBitmap(bitmap, 0, 0, bitmap.width, bitmap.height, matrix, true)
        if (rotated !== bitmap) bitmap.recycle()
        return rotated
    }
}
