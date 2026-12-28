package com.lumi.camera.vision

import android.content.Context
import android.graphics.Bitmap
import android.util.Log
import com.google.mediapipe.framework.image.BitmapImageBuilder
import com.google.mediapipe.tasks.core.BaseOptions
import com.google.mediapipe.tasks.core.Delegate
import com.google.mediapipe.tasks.vision.core.RunningMode
import com.google.mediapipe.tasks.vision.objectdetector.ObjectDetector
import com.google.mediapipe.tasks.vision.poselandmarker.PoseLandmarker
import java.io.FileInputStream
import java.nio.channels.FileChannel
import java.util.Locale

// Two camera bindings can initialize the same model concurrently. A relative
// model path lets MediaPipe truncate the cache file still mapped by the first
// graph (google-ai-edge/mediapipe#6369). Each graph gets its own read-only view.
internal fun bundledModel(context: Context, name: String, delegate: Delegate = Delegate.CPU): BaseOptions {
    val model = context.assets.openFd(name).use { asset ->
        FileInputStream(asset.fileDescriptor).use { stream ->
            stream.channel.map(FileChannel.MapMode.READ_ONLY, asset.startOffset, asset.declaredLength)
        }
    }
    return BaseOptions.builder().setModelAssetBuffer(model).setDelegate(delegate).build()
}

internal data class DetectedObject(
    val box: FaceBox,
    val categoryEn: String,
    val labelZh: String,
    val isPerson: Boolean,
    val score: Float,
)

internal data class LowerBodyEvidence(val kneesVisible: Boolean, val anklesVisible: Boolean, val footMargin: Double,
    val feetVisible: Boolean = true) {
    val supportsFullBody get() = kneesVisible && anklesVisible && feetVisible && footMargin >= 0.025
}

internal fun lowerBodyEvidence(visible: (Int) -> Boolean, y: (Int) -> Double): LowerBodyEvidence {
    val feet = (29..32).all(visible) // both heels and both foot indices
    val ankles = visible(27) && visible(28)
    val margin = if (feet && ankles) 1.0 - (27..32).maxOf(y) else 0.0
    return LowerBodyEvidence(visible(25) && visible(26), ankles, margin, feet)
}

internal data class PoseBounds(val box: FaceBox, val legs: LowerBodyEvidence)

// Creation, inference and terminal close share the monitor, including a late prepare().
internal class DetectorEngine<T : AutoCloseable>(private val create: () -> T?) : AutoCloseable {
    private var closed = false
    private var engine: T? = null
    @Synchronized fun <R> useEngine(block: (T) -> R): R? {
        if (closed) return null
        val task = engine ?: create()?.also { engine = it } ?: return null
        return block(task)
    }

    @Synchronized override fun close() {
        closed = true
        try { engine?.close() } finally { engine = null }
    }
}

internal object CocoLabels {
    private val map = mapOf(
        "person" to "人物",
        "bicycle" to "自行车",
        "car" to "汽车",
        "motorcycle" to "摩托",
        "airplane" to "飞机",
        "bus" to "公交车",
        "train" to "火车",
        "truck" to "卡车",
        "boat" to "船",
        "traffic light" to "红绿灯",
        "bench" to "长椅",
        "bird" to "小鸟",
        "cat" to "猫",
        "dog" to "狗",
        "horse" to "马",
        "sheep" to "羊",
        "cow" to "牛",
        "elephant" to "大象",
        "bear" to "熊",
        "zebra" to "斑马",
        "giraffe" to "长颈鹿",
        "backpack" to "背包",
        "umbrella" to "雨伞",
        "handbag" to "手提包",
        "suitcase" to "行李箱",
        "frisbee" to "飞盘",
        "kite" to "风筝",
        "skateboard" to "滑板",
        "surfboard" to "冲浪板",
        "bottle" to "瓶子",
        "wine glass" to "酒杯",
        "cup" to "杯子",
        "fork" to "餐具",
        "knife" to "餐具",
        "spoon" to "餐具",
        "bowl" to "碗",
        "banana" to "香蕉",
        "apple" to "苹果",
        "sandwich" to "三明治",
        "orange" to "橙子",
        "broccoli" to "蔬菜",
        "carrot" to "胡萝卜",
        "hot dog" to "热狗",
        "pizza" to "披萨",
        "donut" to "甜甜圈",
        "cake" to "蛋糕",
        "chair" to "椅子",
        "couch" to "沙发",
        "potted plant" to "绿植",
        "bed" to "床",
        "dining table" to "餐桌",
        "tv" to "屏幕",
        "laptop" to "电脑",
        "mouse" to "鼠标",
        "keyboard" to "键盘",
        "cell phone" to "手机",
        "book" to "书",
        "clock" to "时钟",
        "vase" to "花瓶",
        "teddy bear" to "玩偶",
    )

    fun toZh(categoryEn: String?): String {
        val key = categoryEn?.trim()?.lowercase(Locale.ROOT) ?: return "物体"
        return map[key] ?: "物体"
    }

    fun isPerson(categoryEn: String?): Boolean =
        categoryEn?.trim()?.equals("person", ignoreCase = true) == true
}

/**
 * On-device MediaPipe ObjectDetector (EfficientDet-Lite0 INT8, COCO 80 classes).
 * Uses CPU delegate to avoid EGL/OpenCL conflicts with CameraX GL preview filters.
 * Confined to the CameraX analysis executor.
 */
internal class OnDeviceObjectDetector(private val context: Context) : AutoCloseable {
    private val engine = DetectorEngine(::task)
    @Volatile private var unavailable = false

    fun prepare() {
        engine.useEngine { }
    }

    private fun task(): ObjectDetector? {
        if (unavailable) return null
        return runCatching {
            val baseOptions = bundledModel(context, "efficientdet_lite0.tflite")
            val options = ObjectDetector.ObjectDetectorOptions.builder()
                .setBaseOptions(baseOptions)
                .setRunningMode(RunningMode.IMAGE)
                .setMaxResults(6)
                .setScoreThreshold(0.35f)
                .build()
            ObjectDetector.createFromOptions(context, options)
        }.onFailure {
            unavailable = true
            Log.w("LumiCamera", "MediaPipe ObjectDetector unavailable; falling back to ML Kit", it)
        }.getOrNull()
    }

    fun detect(pixels: SubjectPixels): List<DetectedObject> {
        val bitmap = runCatching {
            Bitmap.createBitmap(pixels.argb(), pixels.width, pixels.height, Bitmap.Config.ARGB_8888)
        }.getOrNull() ?: return emptyList()
        return try {
            val w = pixels.width.toDouble().coerceAtLeast(1.0)
            val h = pixels.height.toDouble().coerceAtLeast(1.0)
            engine.useEngine { detector ->
                BitmapImageBuilder(bitmap).build().use { mpImage ->
                    val result = detector.detect(mpImage) ?: return@use emptyList()
                    result.detections().mapNotNull { det ->
                        val topCat = det.categories().maxByOrNull { it.score() } ?: return@mapNotNull null
                        val rect = det.boundingBox()
                        val left = (rect.left / w).coerceIn(0.0, 1.0)
                        val top = (rect.top / h).coerceIn(0.0, 1.0)
                        val right = (rect.right / w).coerceIn(0.0, 1.0)
                        val bottom = (rect.bottom / h).coerceIn(0.0, 1.0)
                        if (right <= left || bottom <= top) return@mapNotNull null
                        val catEn = topCat.categoryName().orEmpty()
                        DetectedObject(
                            box = FaceBox(left, top, right, bottom),
                            categoryEn = catEn,
                            labelZh = CocoLabels.toZh(catEn),
                            isPerson = CocoLabels.isPerson(catEn),
                            score = topCat.score(),
                        )
                    }
                }
            }.orEmpty()
        } catch (t: Throwable) {
            Log.w("LumiCamera", "MediaPipe object detection failed", t)
            emptyList()
        } finally {
            if (!bitmap.isRecycled) bitmap.recycle()
        }
    }

    override fun close() = engine.close()
}

/**
 * On-device MediaPipe PoseLandmarker (lite, 33 landmarks) for true body bounds
 * when a person is seen from back/profile or full-body framing.
 * Load the model at camera bind. Run inference only when requested.
 */
internal class OnDevicePoseDetector(private val context: Context) : AutoCloseable {
    private val engine = DetectorEngine(::task)
    private var unavailable = false

    fun prepare() {
        engine.useEngine { }
    }

    private fun task(): PoseLandmarker? {
        if (unavailable) return null
        return runCatching {
            val baseOptions = bundledModel(context, "pose_landmarker_lite.task")
            val options = PoseLandmarker.PoseLandmarkerOptions.builder()
                .setBaseOptions(baseOptions)
                .setRunningMode(RunningMode.IMAGE)
                .setNumPoses(1)
                .setMinPoseDetectionConfidence(0.45f)
                .setMinPosePresenceConfidence(0.45f)
                .build()
            PoseLandmarker.createFromOptions(context, options)
        }.onFailure {
            unavailable = true
            Log.w("LumiCamera", "MediaPipe PoseLandmarker unavailable", it)
        }.getOrNull()
    }

    /**
     * Estimates a tight body bounding box from visible pose landmarks.
     * Optionally validates overlap with [hintBox] to avoid snapping to a different person.
     */
    fun estimateBodyBox(pixels: SubjectPixels, hintBox: FaceBox? = null): PoseBounds? {
        val bitmap = runCatching {
            Bitmap.createBitmap(pixels.argb(), pixels.width, pixels.height, Bitmap.Config.ARGB_8888)
        }.getOrNull() ?: return null
        return try {
            engine.useEngine { landmarker ->
                BitmapImageBuilder(bitmap).build().use { mpImage ->
                    val result = landmarker.detect(mpImage) ?: return@use null
                    val landmarks = result.landmarks().firstOrNull() ?: return@use null
                    val visible = landmarks.filter { lm ->
                        val vis = lm.visibility().orElse(0f)
                        vis >= 0.45f && lm.x() in 0f..1f && lm.y() in 0f..1f
                    }
                    if (visible.size < 5) return@use null
                    val minX = visible.minOf { it.x().toDouble() }
                    val maxX = visible.maxOf { it.x().toDouble() }
                    val minY = visible.minOf { it.y().toDouble() }
                    val maxY = visible.maxOf { it.y().toDouble() }
                    val w = (maxX - minX).coerceAtLeast(0.05)
                    val h = (maxY - minY).coerceAtLeast(0.08)
                    val box = FaceBox(
                        left = (minX - 0.10 * w).coerceIn(0.01, 0.98),
                        top = (minY - 0.12 * h).coerceIn(0.01, 0.98),
                        right = (maxX + 0.10 * w).coerceIn(0.02, 0.99),
                        bottom = (maxY + 0.05 * h).coerceIn(0.02, 0.99),
                    )
                    if (hintBox != null) {
                        val cx = (box.left + box.right) / 2.0
                        val cy = (box.top + box.bottom) / 2.0
                        val hcx = (hintBox.left + hintBox.right) / 2.0
                        val hcy = (hintBox.top + hintBox.bottom) / 2.0
                        if (kotlin.math.abs(cx - hcx) > 0.35 || kotlin.math.abs(cy - hcy) > 0.35) {
                            return@use null
                        }
                    }
                    fun seen(index: Int) = landmarks.getOrNull(index)?.let {
                        it.visibility().orElse(0f) >= 0.45f && it.x() > 0f && it.x() < 1f && it.y() > 0f && it.y() < 1f
                    } == true
                    PoseBounds(box, lowerBodyEvidence(::seen) { landmarks[it].y().toDouble() })
                }
            }
        } catch (t: Throwable) {
            Log.w("LumiCamera", "MediaPipe pose estimation failed", t)
            null
        } finally {
            if (!bitmap.isRecycled) bitmap.recycle()
        }
    }

    override fun close() = engine.close()
}
