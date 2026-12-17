package com.lumi.camera.vision

import com.lumi.camera.guidance.Uv
import com.lumi.camera.guidance.RotationGuidance

internal enum class LightPosition(val label: String, val arrow: String) {
    FRONT("顺光柔和", "◉"),
    LEFT_SIDE("左侧主光", "←"),
    RIGHT_SIDE("右侧主光", "→"),
    TOP_HARSH("顶光较硬", "↓"),
    BACKLIT("强逆光", "☀"),
    FACE_HIGHLIGHTS("面部高光过亮", "△"),
    MIXED_GROUP("合影明暗不均", "◐"),
    LOW_LIGHT("环境偏暗", "☾"),
    UNCERTAIN("光向不确定", "◇"),
    EVEN("光线均匀", "◎"),
}

internal data class LightSample(
    val meanLuma: Int,
    val leftMean: Int,
    val rightMean: Int,
    val topMean: Int,
    val bottomMean: Int,
    val subjectVsBgDiff: Int? = null,
    val subjectLeftMean: Int? = null,
    val subjectRightMean: Int? = null,
    val subjectTopMean: Int? = null,
    val subjectBottomMean: Int? = null,
    val highlightSpot: Uv? = null,
    val hasFace: Boolean = false,
    val darkestFace: Int? = null,
    val brightestFace: Int? = null,
    val group: Boolean = false,
)

internal data class LightGuidance(
    val position: LightPosition,
    val sourceUv: Uv? = null,
    val tip: String,
    val isActionable: Boolean,
    val ambientDark: Boolean = false,
    val faceBackgroundContrast: Int? = null,
    val cheekDifference: Int? = null,
    val photographerTip: String? = null,
) {
    val badgeText: String
        get() = "${position.arrow} ${position.label}" + if (ambientDark && position != LightPosition.LOW_LIGHT) " · 环境偏暗" else ""

    val promptTag: String
        get() = "主光方位:${position.label}" + if (ambientDark && position != LightPosition.LOW_LIGHT) "，环境偏暗" else ""
}

internal object LightFinder {
    fun analyze(sample: LightSample): LightGuidance {
        val result = classify(sample)
        val tip = if (!sample.hasFace) null else when (result.position) {
            LightPosition.FACE_HIGHLIGHTS -> "脸部过亮，稍降曝光保留细节"
            LightPosition.MIXED_GROUP -> "合影明暗不一，选整片阴影处"
            LightPosition.BACKLIT -> when {
                (sample.darkestFace ?: 0) >= 110 -> "逆光下脸已亮，保留轮廓光"
                sample.group -> "逆光压暗合影，换个侧光角度"
                else -> "脸在暗处，侧移让强光避开镜头"
            }
            LightPosition.TOP_HARSH -> "顶光太硬，选阴影边缘取景"
            LightPosition.LOW_LIGHT -> "光线不足，靠近柔和光源取景"
            LightPosition.LEFT_SIDE -> if ((sample.subjectRightMean ?: 255) < 60)
                "右脸偏暗，向左侧亮处取景" else "保留左侧光，让轮廓更立体"
            LightPosition.RIGHT_SIDE -> if ((sample.subjectLeftMean ?: 255) < 60)
                "左脸偏暗，向右侧亮处取景" else "保留右侧光，让轮廓更立体"
            else -> null
        }
        return result.copy(photographerTip = tip, ambientDark = sample.meanLuma < 52, faceBackgroundContrast = sample.subjectVsBgDiff,
            cheekDifference = sample.subjectLeftMean?.let { l -> sample.subjectRightMean?.let { l - it } })
    }

    private fun classify(sample: LightSample): LightGuidance {
        val diff = sample.subjectVsBgDiff
        val sideGrad = sample.leftMean - sample.rightMean
        val faceSideGrad = if (sample.subjectLeftMean != null && sample.subjectRightMean != null) {
            sample.subjectLeftMean - sample.subjectRightMean
        } else 0
        val faceTopGrad = if (sample.subjectTopMean != null && sample.subjectBottomMean != null) {
            sample.subjectTopMean - sample.subjectBottomMean
        } else 0
        val topGrad = sample.topMean - sample.bottomMean

        // Never infer lighting from relative complexion alone. Require a broad exposure
        // split AND a very dark or nearly clipped end of the selected group.
        val darkest = sample.darkestFace
        val brightest = sample.brightestFace
        if (sample.group && brightest != null && darkest != null &&
            brightest - darkest >= 90 && (darkest < 60 || brightest >= 230)) {
            return LightGuidance(LightPosition.MIXED_GROUP, tip = "整组合影换到均匀的光线下", isActionable = true)
        }
        if (sample.hasFace && brightest != null && brightest >= 242) {
            return LightGuidance(LightPosition.FACE_HIGHLIGHTS, tip = "稍降曝光保住面部高光", isActionable = true)
        }
        // Night portraits can have a properly lit subject against a nearly black scene.
        if (sample.meanLuma < 52 && (darkest == null || darkest < 80) && (diff == null || diff > -24)) {
            return LightGuidance(
                position = LightPosition.LOW_LIGHT,
                sourceUv = sample.highlightSpot,
                tip = "环境偏暗 · 靠近窗边或光源再拍",
                isActionable = true,
            )
        }

        // A bright forehead and shadowed lower face can itself lower the interior median.
        // Prefer that direct evidence unless the background contrast is stronger still.
        val topShadow = sample.hasFace && faceTopGrad >= 24
        if (diff != null && diff <= -24 && (!topShadow || -diff >= faceTopGrad)) {
            return LightGuidance(
                position = LightPosition.BACKLIT,
                sourceUv = sample.highlightSpot,
                tip = if (sample.hasFace) "强逆光 · 侧身 30° 借发丝轮廓光" else "强逆光 · 可轻压曝光保高光层次",
                isActionable = true,
            )
        }

        if (!topShadow && sample.hasFace && kotlin.math.abs(sideGrad) >= 22 &&
            (kotlin.math.abs(faceSideGrad) < 12 || sideGrad * faceSideGrad < 0)) {
            return LightGuidance(LightPosition.UNCERTAIN, tip = "脸部与背景光线不同，暂无法确定主光方向", isActionable = false)
        }

        // 3. Harsh overhead top light (forehead/top noticeably brighter than chin/bottom)
        if (topShadow || (!sample.hasFace && topGrad >= 42 && sample.topMean >= 165)) {
            return LightGuidance(
                position = LightPosition.TOP_HARSH,
                sourceUv = sample.highlightSpot ?: Uv(0.5, 0.12),
                tip = if (sample.hasFace) "头顶强光 · 退半步到阴影边缘更柔" else "顶光反差硬 · 寻找斜射光或阴影过渡",
                isActionable = true,
            )
        }

        // 4. Clear left or right directional side light (great for sculpting portraits!)
        val effectiveSide = if (sample.hasFace) faceSideGrad else sideGrad
        if (effectiveSide >= 22) {
            return LightGuidance(
                position = LightPosition.LEFT_SIDE,
                sourceUv = Uv(0.14, 0.35),
                tip = if (sample.hasFace) "左侧光 · 脸微转向左借光" else "左侧主光 · 顺着光影层次构图",
                isActionable = true,
            )
        }
        if (effectiveSide <= -22) {
            return LightGuidance(
                position = LightPosition.RIGHT_SIDE,
                sourceUv = Uv(0.86, 0.35),
                tip = if (sample.hasFace) "右侧光 · 脸微转向右借光" else "右侧主光 · 顺着光影层次构图",
                isActionable = true,
            )
        }

        // 5. Clean front light vs even diffuse light
        if (diff != null && diff >= 20) {
            return LightGuidance(
                position = LightPosition.FRONT,
                sourceUv = sample.highlightSpot,
                tip = "顺光通透 · 肤色均匀适合直接拍摄",
                isActionable = false,
            )
        }

        return LightGuidance(
            position = LightPosition.EVEN,
            sourceUv = sample.highlightSpot,
            tip = "光比均匀 · 可安心构图",
            isActionable = false,
        )
    }
}

internal class LightGuidanceStabilizer(
    private val holdNs: Long = 1_500_000_000L,
) {
    private var stable: LightGuidance? = null
    private var pendingPosition: LightPosition? = null
    private var pendingSinceNs: Long = 0L
    private var generation: Long? = null

    // Only camera samples advance the hold. A redraw cannot turn an old reading into
    // evidence, and the previous direction must not be shown while a reversal settles.
    fun forPortrait(frame: SceneFrame?, nowNs: Long, targetGeneration: Long?, lockedIds: Set<Int>): LightGuidance? {
        val light = frame?.lumaStats?.lightGuidance
        if (frame == null || light == null || frame.subjectGeneration != targetGeneration ||
            nowNs - frame.capturedNs !in 0..RotationGuidance.FRESH_NS ||
            !frame.sampledFaces || frame.meteredFaces.isEmpty() ||
            (lockedIds.isNotEmpty() && (frame.meteredMemberIds != lockedIds || frame.meteredFaces.size != lockedIds.size))) {
            reset()
            return null
        }
        if (generation != targetGeneration) reset()
        generation = targetGeneration
        return update(light, frame.capturedNs)?.takeIf { it.position == light.position }
    }

    fun update(candidate: LightGuidance?, nowNs: Long): LightGuidance? {
        if (candidate == null) return stable
        val current = stable
        if (current == null || candidate.position == LightPosition.UNCERTAIN) {
            stable = candidate
            pendingPosition = null
            return stable
        }
        if (candidate.position == current.position) {
            stable = candidate
            pendingPosition = null
            return stable
        }
        if (pendingPosition != candidate.position) {
            pendingPosition = candidate.position
            pendingSinceNs = nowNs
            return current
        }
        if (nowNs - pendingSinceNs >= holdNs) {
            stable = candidate
            pendingPosition = null
        }
        return stable
    }

    fun reset() {
        generation = null
        stable = null
        pendingPosition = null
        pendingSinceNs = 0L
    }
}
