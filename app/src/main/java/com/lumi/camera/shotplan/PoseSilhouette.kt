package com.lumi.camera.shotplan

import com.lumi.camera.camera.FrameMapping
import com.lumi.camera.camera.Point
import com.lumi.camera.guidance.SubjectPosition
import com.lumi.camera.guidance.Uv
import com.lumi.camera.vision.TrackedFace

// Pixel edges in PreviewView, already cropped, rotated and (on the front camera) mirrored.
internal data class PoseFaceAnchor(val topLeft: Point, val bottomRight: Point, val mirrored: Boolean = false)

internal fun lockedPoseAnchors(
    anchor: SubjectPosition?,
    groupFaceIds: Set<Int>,
    predictedFace: Uv?,
    lensScale: Double,
    faces: List<TrackedFace>,
    mapping: FrameMapping,
): List<PoseFaceAnchor> {
    val matched = RememberedComposition.matchingFaces(anchor, predictedFace, faces, lensScale, groupFaceIds)
    return previewPoseAnchors(matched, mapping)
}

internal fun previewPoseAnchors(faces: List<TrackedFace>, mapping: FrameMapping): List<PoseFaceAnchor> {
    val ref = mapping.frame.referenceSize
    fun preview(x: Double, y: Double) = mapping.referenceToPreview(Point((x * ref.width).toFloat(), (y * ref.height).toFloat()))
    return faces.map { (_, box) -> PoseFaceAnchor(preview(box.left, box.top), preview(box.right, box.bottom), mapping.frame.mirrored) }
}

internal data class PoseStroke(val start: Point, val end: Point, val control: Point? = null, val guide: Boolean = false)
internal data class PoseLayout(
    val headTopLeft: Point,
    val headWidth: Float,
    val headHeight: Float,
    val strokes: List<PoseStroke>,
)

internal enum class PoseSilhouette(
    val wireName: String,
    val label: String,
    private val tilt: Float = 0f,
    private val fullBody: Boolean = false,
) {
    HALF_BODY_LEFT("half_left", "左三分半身", tilt = -0.10f),
    HALF_BODY_RIGHT("half_right", "右三分半身", tilt = 0.10f),
    CENTER_PORTRAIT("center_portrait", "居中人像"),
    FULL_BODY_SCENIC("full_scenic", "人景全身", fullBody = true),
    COUPLE_GROUP("group", "双人/合影"),
    SIDE_GLANCE_LEFT("side_left", "侧身撩发/看右", tilt = -0.16f),
    SIDE_GLANCE_RIGHT("side_right", "侧身迎光/看左", tilt = 0.16f),
    LEAN_WALL("lean_wall", "斜靠墙/栏杆", tilt = -0.16f, fullBody = true),
    CASUAL_STAND("casual_stand", "松弛插兜站姿", fullBody = true),
    WALK_STRIDE("walk_stride", "自然走姿抓拍", fullBody = true),
    SEATED_DIAGONAL("seated_diagonal", "坐姿对角延伸", tilt = -0.12f),
    SELFIE_ANGLE("selfie_angle", "微倾自拍角度", tilt = -0.18f);

    // All template coordinates use face widths, with the origin on the measured eye line.
    fun layout(anchor: PoseFaceAnchor, bucket: Int = 0): PoseLayout {
        val faceW = anchor.bottomRight.x - anchor.topLeft.x
        val faceH = anchor.bottomRight.y - anchor.topLeft.y
        val cx = anchor.topLeft.x + faceW / 2
        val cy = anchor.topLeft.y + faceH / 2
        val sideways = bucket == 90 || bucket == 270
        val width = if (sideways) faceH else faceW
        val height = width * 1.28f
        fun point(x: Float, y: Float): Point {
            val dx = x * width * if (anchor.mirrored) -1 else 1
            val dy = y * width - 0.04f * (if (sideways) faceW else faceH)
            return when (bucket) {
                90 -> Point(cx + dy, cy - dx)
                180 -> Point(cx - dx, cy - dy)
                270 -> Point(cx - dy, cy + dx)
                else -> Point(cx + dx, cy + dy)
            }
        }
        val strokes = buildList {
            add(PoseStroke(point(-0.60f, 0f), point(0.60f, 0f), guide = true))
            for (side in listOf(-1f, 1f)) {
                val shoulder = point(side * 1.23f, 1.23f + side * tilt)
                add(PoseStroke(point(side * 0.23f, 0.78f), shoulder, point(side * 0.67f, 0.99f)))
                add(PoseStroke(shoulder, point(side * 1.24f, 3.05f), point(side * 1.38f, 1.78f)))
                if (fullBody) add(PoseStroke(point(side * 0.53f, 3.45f), point(side * 0.70f, 7.9f)))
            }
            when (this@PoseSilhouette) {
                SIDE_GLANCE_LEFT, SIDE_GLANCE_RIGHT -> {
                    val side = if (this@PoseSilhouette == SIDE_GLANCE_LEFT) 1f else -1f
                    add(PoseStroke(point(side * 1.25f, 2.6f), point(side * 0.46f, 0.22f), point(side * 1.80f, 1.25f)))
                }
                SEATED_DIAGONAL -> add(PoseStroke(point(0.1f, 3f), point(2.3f, 5.1f), guide = true))
                LEAN_WALL -> add(PoseStroke(point(-1.50f, -0.7f), point(-1.50f, 7.9f), guide = true))
                CASUAL_STAND -> add(PoseStroke(point(-1.23f, 1.36f), point(-0.55f, 3.15f), point(-1.75f, 2.48f)))
                WALK_STRIDE -> add(PoseStroke(point(0f, 3.45f), point(1.6f, 7.9f), guide = true))
                else -> Unit
            }
        }
        val headCenter = point(0f, height * 0.04f / width)
        val headW = if (sideways) height else width
        val headH = if (sideways) width else height
        return PoseLayout(Point(headCenter.x - headW / 2, headCenter.y - headH / 2), headW, headH, strokes)
    }

    companion object {
        fun parse(raw: Any?): PoseSilhouette? {
            val key = (raw as? String)?.trim()?.lowercase() ?: return null
            if (key.isEmpty() || key == "none" || key == "null") return null
            return entries.firstOrNull { it.wireName == key }
        }

        fun inferForPortrait(
            choice: CompositionChoice?,
            faceCount: Int,
            isPerson: Boolean,
        ): PoseSilhouette? {
            if (!isPerson && faceCount <= 0) return null
            if (faceCount >= 2 || choice == CompositionChoice.GROUP_BALANCE) return COUPLE_GROUP
            return when (choice) {
                CompositionChoice.GROUP_BALANCE -> COUPLE_GROUP
                CompositionChoice.LEFT_THIRD -> HALF_BODY_LEFT
                CompositionChoice.RIGHT_THIRD -> HALF_BODY_RIGHT
                CompositionChoice.SCENIC_PORTRAIT, CompositionChoice.LOWER_THIRD, CompositionChoice.LOW_ANGLE_TALL -> FULL_BODY_SCENIC
                CompositionChoice.DIAGONAL -> SEATED_DIAGONAL
                CompositionChoice.CENTER, CompositionChoice.LEADING_FRAME,
                CompositionChoice.TIGHT_TOP, CompositionChoice.MORE_HEADROOM,
                CompositionChoice.PULL_IN, CompositionChoice.KEEP, null -> CENTER_PORTRAIT
            }
        }
    }
}
