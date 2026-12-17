package com.lumi.camera.shotplan

import com.lumi.camera.guidance.Uv
import com.lumi.camera.vision.FaceBox
import kotlin.math.hypot

internal enum class CompositionPreset(val label: String, val promptHint: String?) {
    AUTO("智能", null),
    RULE_OF_THIRDS("三分", "用户偏好三分线构图：请结合主体视线/朝向与背景留白，优先从 left_third 或 right_third 中选择更合适的一侧。"),
    SYMMETRY("对称", "用户偏好居中对称构图：请优先选择 center 或 leading_frame（若主体已稳定居中可选 keep）。"),
    SCENIC_SPACE("人景", "用户偏好人小景大与高天空留白：请优先选择 scenic_portrait 或 lower_third，让人物落低三分线并留出大片风景与天空。"),
    LOW_ANGLE("显高", "用户偏好贴底显高仰拍：请优先选择 low_angle_tall，让人物双脚贴近画面底部约 92% 位置、上方留足呼吸空间。"),
    DIAGONAL("对角", "用户偏好对角线动感构图：请优先选择 diagonal，将主体与腿部/走廊/楼梯延伸线落到主副对角线上。"),
    CLOSEUP("特写", "用户偏好半身/神态特写构图：请优先选择 tight_top 收紧上方留白，若当前在 1x 且设备支持 2x/3x 优先推荐切换中长焦。");

    fun resolveChoice(
        box: FaceBox,
        originalChoice: CompositionChoice?,
        preferredThird: CompositionChoice = CompositionChoice.LEFT_THIRD,
    ): CompositionChoice? = when (this) {
        AUTO -> originalChoice
        RULE_OF_THIRDS -> when (preferredThird) {
            CompositionChoice.LEFT_THIRD, CompositionChoice.RIGHT_THIRD -> preferredThird
            else -> if ((box.left + box.right) / 2.0 > 0.5) CompositionChoice.RIGHT_THIRD else CompositionChoice.LEFT_THIRD
        }
        SYMMETRY -> CompositionChoice.CENTER
        SCENIC_SPACE -> CompositionChoice.SCENIC_PORTRAIT
        LOW_ANGLE -> CompositionChoice.LOW_ANGLE_TALL
        DIAGONAL -> CompositionChoice.DIAGONAL
        CLOSEUP -> CompositionChoice.TIGHT_TOP
    }
}

internal data class PresetSelection(
    val preset: CompositionPreset = CompositionPreset.AUTO,
    val thirdChoice: CompositionChoice = CompositionChoice.LEFT_THIRD,
) {
    val activeThirdSide: CompositionChoice?
        get() = if (preset == CompositionPreset.RULE_OF_THIRDS) thirdChoice else null
}

internal enum class CompositionChoice(val wireName: String, val label: String) {
    KEEP("keep", "保持当前构图"),
    CENTER("center", "主体居中"),
    LEFT_THIRD("left_third", "主体放左三分"),
    RIGHT_THIRD("right_third", "主体放右三分"),
    TIGHT_TOP("tight_top", "减少顶部留白"),
    MORE_HEADROOM("more_headroom", "增加顶部留白"),
    PULL_IN("pull_in", "拉回安全区"),
    LOWER_THIRD("lower_third", "低三分显天空"),
    GROUP_BALANCE("group_balance", "合影重心平衡"),
    SCENIC_PORTRAIT("scenic_portrait", "人小景大留白"),
    LEADING_FRAME("leading_frame", "对称线条聚焦"),
    DIAGONAL("diagonal", "对角线延展"),
    LOW_ANGLE_TALL("low_angle_tall", "贴底显高仰拍");

    fun withBodyEvidence(person: Boolean, fullBody: Boolean): CompositionChoice =
        if (this == LOW_ANGLE_TALL && (!person || !fullBody)) CENTER else this

    companion object {
        fun parse(raw: Any?): CompositionChoice? {
            val text = (raw as? String)?.trim()?.lowercase() ?: return null
            return entries.firstOrNull { it.wireName == text }
        }

        // Convert a semantic framing choice into the camera aimPoint in current upright UV coordinates.
        // Moving the camera toward aimPoint = 0.5 + (current - desired) places the subject at desired.
        fun aimPointFor(box: FaceBox, choice: CompositionChoice, anchors: FramingAnchors? = null): Uv {
            val desired = desiredCenterFor(box, choice, anchors = anchors)
            return Uv(0.5 + ((box.left + box.right) / 2 - desired.x),
                0.5 + ((box.top + box.bottom) / 2 - desired.y))
        }

        // The capture box fixes the chosen side/headroom. Zoom changes only the live dimensions.
        fun desiredCenterFor(
            box: FaceBox,
            choice: CompositionChoice?,
            liveWidth: Double = box.right - box.left,
            liveHeight: Double = box.bottom - box.top,
            legacyCenter: Uv? = null,
            anchors: FramingAnchors? = null,
        ): Uv {
            val w = liveWidth.coerceIn(0.01, 1.0)
            val h = liveHeight.coerceIn(0.01, 1.0)
            val cx = (box.left + box.right) / 2.0
            val cy = (box.top + box.bottom) / 2.0

            val safeMarginX = minOf(0.08, ((1.0 - w) / 2.0).coerceAtLeast(0.0))
            val safeMarginY = minOf(0.08, ((1.0 - h) / 2.0).coerceAtLeast(0.0))
            val minCx = safeMarginX + w / 2.0
            val maxCx = 1.0 - safeMarginX - w / 2.0
            val minCy = safeMarginY + h / 2.0
            val maxCy = 1.0 - safeMarginY - h / 2.0

            fun clampX(x: Double) = x.coerceIn(minOf(minCx, maxCx), maxOf(minCx, maxCx))
            fun clampY(y: Double) = y.coerceIn(minOf(minCy, maxCy), maxOf(minCy, maxCy))

            val desiredX: Double
            val desiredY: Double
            when (choice) {
                KEEP -> return keptCenter(box, legacyCenter ?: Uv(cx, cy), w, h, anchors?.required.orEmpty())
                null -> {
                    val center = legacyCenter ?: Uv(cx, cy)
                    desiredX = clampX(center.x)
                    desiredY = clampY(center.y)
                }
                CENTER -> {
                    desiredX = clampX(0.50)
                    desiredY = clampY(0.50)
                }
                LEFT_THIRD -> {
                    desiredX = clampX(0.36)
                    desiredY = clampY(cy)
                }
                RIGHT_THIRD -> {
                    desiredX = clampX(0.64)
                    desiredY = clampY(cy)
                }
                TIGHT_TOP -> {
                    // Reduce excess top headroom and gently pull far-edge subjects into a balanced horizontal band.
                    val targetTop = minOf(box.top, 0.14)
                    desiredX = clampX(cx.coerceIn(0.34, 0.66))
                    desiredY = clampY(targetTop + h / 2.0)
                }
                MORE_HEADROOM -> {
                    // Give more breathing room above the subject and avoid locking far-edge subjects at the border.
                    val targetTop = maxOf(box.top, 0.24)
                    desiredX = clampX(cx.coerceIn(0.34, 0.66))
                    desiredY = clampY(targetTop + h / 2.0)
                }
                PULL_IN -> {
                    // Pull an edge-crowded subject cleanly inside safe margins and closer to center.
                    val pullMarginX = minOf(0.14, ((1.0 - w) / 2.0).coerceAtLeast(0.0))
                    val pullMarginY = minOf(0.14, ((1.0 - h) / 2.0).coerceAtLeast(0.0))
                    val pulledX = (cx + (0.50 - cx) * 0.5).coerceIn(
                        minOf(pullMarginX + w / 2.0, 1.0 - pullMarginX - w / 2.0),
                        maxOf(pullMarginX + w / 2.0, 1.0 - pullMarginX - w / 2.0),
                    )
                    val pulledY = (cy + (0.50 - cy) * 0.5).coerceIn(
                        minOf(pullMarginY + h / 2.0, 1.0 - pullMarginY - h / 2.0),
                        maxOf(pullMarginY + h / 2.0, 1.0 - pullMarginY - h / 2.0),
                    )
                    desiredX = clampX(pulledX)
                    desiredY = clampY(pulledY)
                }
                LOWER_THIRD -> {
                    desiredX = clampX(cx.coerceIn(0.36, 0.64))
                    desiredY = clampY(0.66)
                }
                GROUP_BALANCE -> {
                    // Balance multi-person group horizontally around center with clean portrait headroom
                    val targetTop = box.top.coerceIn(0.16, 0.24)
                    desiredX = clampX(0.50)
                    desiredY = clampY(targetTop + h / 2.0)
                }
                SCENIC_PORTRAIT -> {
                    // Place person cleanly on lower-left or lower-right third so sky/scenery dominates
                    val targetX = if (cx <= 0.50) 0.36 else 0.64
                    desiredX = clampX(targetX)
                    desiredY = clampY(0.64)
                }
                LEADING_FRAME -> {
                    desiredX = clampX(0.50)
                    desiredY = clampY(cy.coerceIn(0.42, 0.58))
                }
                DIAGONAL -> {
                    // A slight left bias breaks a perfectly centered tie. The ramp spans .10W.
                    val t = ((cx - 0.47) / 0.10).coerceIn(0.0, 1.0)
                    desiredX = clampX(0.35 + 0.30 * t)
                    desiredY = clampY(0.38 + 0.24 * ((cy - 0.47) / 0.10).coerceIn(0.0, 1.0))
                }
                LOW_ANGLE_TALL -> {
                    // Anchor subject feet near lower 92% safety line with airy headroom above for tall proportions.
                    val targetBottom = 0.92
                    desiredX = clampX(cx.coerceIn(0.38, 0.62))
                    desiredY = clampY((targetBottom - h / 2.0).coerceAtLeast(0.46))
                }
            }

            val sy = h / (box.bottom - box.top).coerceAtLeast(0.001)
            val sx = w / (box.right - box.left).coerceAtLeast(0.001)
            fun protect(value: Double, minOffset: Double, maxOffset: Double): Double {
                val margin = minOf(0.04, ((1 - (maxOffset - minOffset)) / 2).coerceAtLeast(0.0))
                val low = margin - minOffset
                val high = 1 - margin - maxOffset
                return if (low <= high) value.coerceIn(low, high) else (low + high) / 2
            }
            val eye = anchors?.eyeY
            val ideal = when {
                eye != null && anchors.scale in setOf(ShotScale.CLOSEUP, ShotScale.HALF_BODY) &&
                    choice !in setOf(KEEP, SCENIC_PORTRAIT, LOWER_THIRD) -> 0.34 - (eye - cy) * sy
                anchors?.focalPoint != null && choice != KEEP -> {
                    val y = if (anchors.scale == ShotScale.SCENERY)
                        (if (anchors.focalPoint.y < .5) 1/3.0 else 2/3.0) else desiredY
                    y - (anchors.focalPoint.y - cy) * sy
                }
                else -> desiredY
            }
            val required = listOf(box) + anchors?.required.orEmpty()
            val y = if (anchors == null) ideal else protect(ideal,
                (required.minOf { it.top } - cy)*sy, (required.maxOf { it.bottom } - cy)*sy)
            val x = if (anchors == null) desiredX else protect(desiredX - ((anchors.focalPoint?.x ?: cx)-cx)*sx,
                (required.minOf { it.left }-cx)*sx, (required.maxOf { it.right }-cx)*sx)
            val dy = (y - cy).coerceIn(-0.45, 0.45)
            val dx = (x - cx).coerceIn(-0.45, 0.45)
            return if (anchors == null && choice != DIAGONAL && hypot(dx, dy) < 0.02) Uv(cx, cy) else Uv(cx + dx, cy + dy)
        }
    }
}

// KEEP already accepted the original framing, including any tight edge. A small scale
// change can consume that margin, but must not suddenly impose a new one.
internal fun keptCenter(box: FaceBox, center: Uv, width: Double, height: Double,
    required: List<FaceBox> = emptyList()): Uv {
    fun axis(start: Double, end: Double, wanted: Double, size: Double, low: Double, high: Double): Double {
        val mid = (start + end) / 2
        val scale = size / (end - start).coerceAtLeast(0.001)
        val before = mid - minOf(start, low)
        val after = maxOf(end, high) - mid
        val margin = minOf(0.08, wanted - before, 1 - wanted - after).coerceAtLeast(0.0)
        val lower = scale * before + margin
        val upper = 1 - scale * after - margin
        return if (lower <= upper) wanted.coerceIn(lower, upper) else ((lower + upper) / 2).coerceIn(0.0, 1.0)
    }
    return Uv(
        axis(box.left, box.right, center.x, width,
            required.minOfOrNull { it.left } ?: box.left, required.maxOfOrNull { it.right } ?: box.right),
        axis(box.top, box.bottom, center.y, height,
            required.minOfOrNull { it.top } ?: box.top, required.maxOfOrNull { it.bottom } ?: box.bottom),
    )
}

// Let a confirmed portrait breathe within the chosen KEEP composition. Only
// compensate subject-relative motion, never camera rotation or a crowded edge.
internal fun portraitKeepAim(desired: Uv, delta: Uv, size: Uv, box: FaceBox, required: FaceBox): Uv {
    fun axis(wanted: Double, motion: Double, span: Double, start: Double, end: Double, lo: Double, hi: Double): Double {
        val tolerance = minOf(0.025, span * 0.10)
        val scale = span / (end - start).coerceAtLeast(0.001)
        val mid = (start + end) / 2
        val before = (wanted - (mid - lo) * scale - 0.02).coerceIn(0.0, tolerance)
        val after = (1 - wanted - (hi - mid) * scale - 0.02).coerceIn(0.0, tolerance)
        return wanted + motion.coerceIn(-before, after)
    }
    return Uv(
        axis(desired.x, delta.x, size.x, box.left, box.right, required.left, required.right),
        axis(desired.y, delta.y, size.y, box.top, box.bottom, required.top, required.bottom),
    )
}
