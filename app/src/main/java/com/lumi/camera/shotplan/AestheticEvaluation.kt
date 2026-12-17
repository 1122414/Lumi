package com.lumi.camera.shotplan

import android.content.Context
import android.graphics.Bitmap
import com.lumi.camera.filter.FilterPreset
import com.lumi.camera.vision.FaceBox
import com.lumi.camera.vision.SubjectPixels
import java.util.Locale
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.roundToInt

internal enum class PhotoSceneKind(val label: String) {
    PORTRAIT("人像"),
    LANDSCAPE("风景/建筑"),
    STILL_LIFE("静物/特写");
}

internal data class ScoreDeduction(
    val label: String,
    val penalty: Int,
    val tip: String? = null,
) {
    val displayText: String get() = "$label(-$penalty)"
}

internal data class PhotoQualityScore(
    val subjectClarity: Int,
    val frameBalance: Int,
    val backgroundCleanliness: Int,
    val naturalness: Int,
    val sceneKind: PhotoSceneKind = PhotoSceneKind.PORTRAIT,
    val deductions: List<ScoreDeduction> = emptyList(),
    val nextShotTip: String? = null,
    val isStaticEstimate: Boolean = false,
) {
    val overall: Int = when (sceneKind) {
        PhotoSceneKind.PORTRAIT -> (
            subjectClarity * 0.30 +
                frameBalance * 0.25 +
                backgroundCleanliness * 0.25 +
                naturalness * 0.20
            )
        PhotoSceneKind.LANDSCAPE -> (
            frameBalance * 0.35 +
                naturalness * 0.30 +
                subjectClarity * 0.20 +
                backgroundCleanliness * 0.15
            )
        PhotoSceneKind.STILL_LIFE -> (
            subjectClarity * 0.35 +
                naturalness * 0.25 +
                backgroundCleanliness * 0.25 +
                frameBalance * 0.15
            )
    }.roundToInt().coerceIn(0, 100)

    val grade: String = when {
        overall >= 88 -> "S"
        overall >= 76 -> "A"
        overall >= 62 -> "B"
        else -> "C"
    }

    val dimensionEntries: List<Pair<String, Int>>
        get() = when (sceneKind) {
            PhotoSceneKind.PORTRAIT -> listOf(
                "主体突出" to subjectClarity,
                "画面平衡" to frameBalance,
                "背景干净" to backgroundCleanliness,
                "光影肤色" to naturalness,
            )
            PhotoSceneKind.LANDSCAPE -> listOf(
                "主体层次" to subjectClarity,
                "水平平衡" to frameBalance,
                "边缘干净" to backgroundCleanliness,
                "光影动态" to naturalness,
            )
            PhotoSceneKind.STILL_LIFE -> listOf(
                "主体聚焦" to subjectClarity,
                "构图平衡" to frameBalance,
                "桌面整洁" to backgroundCleanliness,
                "明暗层次" to naturalness,
            )
        }

    val weakestDimension: String = dimensionEntries.minBy { it.second }.first
}

internal object PhotoQualityEvaluator {
    fun inferSceneKind(
        hasFace: Boolean,
        subjectBounds: FaceBox?,
        selectedKind: PhotoSceneKind? = null,
    ): PhotoSceneKind = when {
        selectedKind != null -> selectedKind
        hasFace -> PhotoSceneKind.PORTRAIT
        subjectBounds == null -> PhotoSceneKind.LANDSCAPE
        else -> PhotoSceneKind.STILL_LIFE
    }

    fun evaluate(
        subjectBounds: FaceBox?,
        rollDeg: Double?,
        wasReady: Boolean,
        meanLuma: Int?,
        zoomRatio: Float,
        backgroundClutter: Double?,
        unresolvedStep: Boolean,
        directorCue: DirectorCue?,
        hasFace: Boolean = false,
        subjectVsBgDiff: Int? = null,
        highlightClipPct: Int? = null,
        shadowClipPct: Int? = null,
        isStaticEstimate: Boolean = false,
        selectedKind: PhotoSceneKind? = null,
        choice: CompositionChoice? = null,
        preset: CompositionPreset = CompositionPreset.AUTO,
    ): PhotoQualityScore {
        val sceneKind = inferSceneKind(hasFace, subjectBounds, selectedKind)
        val scenic = choice == CompositionChoice.SCENIC_PORTRAIT || preset == CompositionPreset.SCENIC_SPACE
        val deductions = mutableListOf<ScoreDeduction>()

        val subjectScore = scoreSubject(subjectBounds, wasReady, sceneKind, scenic, deductions)
        val balanceScore = scoreBalance(subjectBounds, rollDeg, wasReady, deductions)
        val bgScore = scoreBackground(backgroundClutter, unresolvedStep, directorCue, sceneKind, deductions)
        val naturalScore = scoreNaturalness(
            box = subjectBounds,
            meanLuma = meanLuma,
            zoomRatio = zoomRatio,
            sceneKind = sceneKind,
            subjectVsBgDiff = subjectVsBgDiff,
            highlightClipPct = highlightClipPct,
            shadowClipPct = shadowClipPct,
            deductions = deductions,
        )

        val sortedDeductions = deductions.sortedByDescending { it.penalty }.take(3)
        val nextShotTip = deductions.sortedByDescending { it.penalty }.firstNotNullOfOrNull { it.tip }
            ?: if (sortedDeductions.isEmpty()) "这张成片完成度很高，可直接保留或微调画幅" else null

        return PhotoQualityScore(
            subjectClarity = subjectScore,
            frameBalance = balanceScore,
            backgroundCleanliness = bgScore,
            naturalness = naturalScore,
            sceneKind = sceneKind,
            deductions = sortedDeductions,
            nextShotTip = nextShotTip,
            isStaticEstimate = isStaticEstimate,
        )
    }

    /**
     * Honest static-image evaluation for historical gallery photos lacking capture-time sensor
     * telemetry. Samples bitmap brightness/clipping + on-device face/subject bounds.
     */
    fun evaluateStaticBitmap(
        bitmap: Bitmap,
        subjectBounds: FaceBox?,
        faceBox: FaceBox?,
    ): PhotoQualityScore {
        val w = bitmap.width
        val h = bitmap.height
        var lumaSum = 0L
        var hiClip = 0
        var loClip = 0
        var count = 0
        val stepX = max(1, w / 24)
        val stepY = max(1, h / 24)
        var y = stepY / 2
        while (y < h) {
            var x = stepX / 2
            while (x < w) {
                val px = bitmap.getPixel(x, y)
                val r = (px shr 16) and 0xFF
                val g = (px shr 8) and 0xFF
                val b = px and 0xFF
                val luma = (77 * r + 150 * g + 29 * b) shr 8
                lumaSum += luma
                if (luma >= 246) hiClip++
                if (luma <= 10) loClip++
                count++
                x += stepX
            }
            y += stepY
        }
        val meanLuma = if (count > 0) (lumaSum / count).toInt() else 128
        val hiPct = if (count > 0) (hiClip * 100 / count) else 0
        val loPct = if (count > 0) (loClip * 100 / count) else 0
        return evaluate(
            subjectBounds = subjectBounds,
            rollDeg = null,
            wasReady = false,
            meanLuma = meanLuma,
            zoomRatio = 1f,
            backgroundClutter = null,
            unresolvedStep = false,
            directorCue = null,
            hasFace = faceBox != null,
            highlightClipPct = hiPct,
            shadowClipPct = loPct,
            isStaticEstimate = true,
        )
    }

    // Estimate background clutter (0.0 = very clean, 1.0 = very busy) from Y-plane gradients outside subject box.
    fun estimateBackgroundClutter(pixels: SubjectPixels?, subjectBounds: FaceBox?): Double? {
        if (pixels == null || pixels.width < 12 || pixels.height < 12) return null
        val box = subjectBounds ?: FaceBox(0.30, 0.25, 0.70, 0.75)
        var gradSum = 0.0
        var count = 0
        for (row in 1 until 11) {
            val y = row / 12.0
            for (col in 1 until 11) {
                val x = col / 12.0
                // Exclude every gradient endpoint, with one source pixel for quantization.
                val padX = 1.0 / pixels.width
                val padY = 1.0 / pixels.height
                if (x + .04 >= box.left-padX && x <= box.right+padX &&
                    y + .04 >= box.top-padY && y <= box.bottom+padY) continue
                val c = pixels.at(x, y) ?: continue
                val r = pixels.at((x + 0.04).coerceAtMost(0.99), y) ?: continue
                val d = pixels.at(x, (y + 0.04).coerceAtMost(0.99)) ?: continue
                val y0 = c shr 16
                val gx = abs((r shr 16) - y0)
                val gy = abs((d shr 16) - y0)
                gradSum += (gx + gy) * 0.5
                count++
            }
        }
        if (count < 8) return null
        val meanGrad = gradSum / count
        return ((meanGrad - 6.0) / 38.0).coerceIn(0.0, 1.0)
    }

    private fun scoreSubject(
        box: FaceBox?,
        wasReady: Boolean,
        sceneKind: PhotoSceneKind,
        scenic: Boolean,
        deductions: MutableList<ScoreDeduction>,
    ): Int {
        if (box == null) {
            return if (sceneKind == PhotoSceneKind.LANDSCAPE) {
                if (wasReady) 86 else 80
            } else {
                if (wasReady) 76 else 68
            }
        }
        val area = ((box.right - box.left) * (box.bottom - box.top)).coerceIn(0.0, 1.0)
        var score = when {
            scenic && area < 0.12 -> 92
            area in 0.12..0.54 -> 92
            area in 0.06..0.70 -> 82
            else -> {
                val penalty = 16
                if (area < 0.06) {
                    deductions += ScoreDeduction("主体偏小", penalty, "下一张切 2× 或走近两步让主体更突出")
                } else {
                    deductions += ScoreDeduction("主体略满", penalty, "下一张退半步留出边缘呼吸空间")
                }
                66
            }
        }
        val clippedEdges = listOf(
            box.left < 0.025,
            box.right > 0.975,
            box.top < 0.025,
            box.bottom > 0.985,
        ).count { it }
        if (clippedEdges > 0) {
            val pen = clippedEdges * 10
            score -= pen
            deductions += ScoreDeduction(if (box.top < 0.025) "顶部贴边" else "主体贴边", pen, "下一张把主体往画框内侧收一点，避免切边")
        }
        if (wasReady) score += 6
        return score.coerceIn(35, 98)
    }

    private fun scoreBalance(
        box: FaceBox?,
        rollDeg: Double?,
        wasReady: Boolean,
        deductions: MutableList<ScoreDeduction>,
    ): Int {
        val tilt = rollDeg?.let { abs(it) } ?: 1.0
        var score = when {
            tilt <= 2.5 -> 94
            tilt <= 5.0 -> {
                deductions += ScoreDeduction("画面偏斜 ${String.format(Locale.ROOT, "%.1f°", tilt)}", 10, "可先点下方「自动拉平」，下一张留意中心水平仪变绿")
                80
            }
            tilt <= 9.0 -> {
                deductions += ScoreDeduction("画面明显倾斜 ${String.format(Locale.ROOT, "%.1f°", tilt)}", 18, "先用一键拉平校正地平线，下一张对准绿色水平仪再拍")
                64
            }
            else -> {
                deductions += ScoreDeduction("地平线倾斜较大", 26, "下一张先调平水平线再按快门")
                48
            }
        }
        if (box != null) {
            val cx = (box.left + box.right) / 2.0
            val nearThirdOrCenter = minOf(abs(cx - 0.35), abs(cx - 0.50), abs(cx - 0.65))
            if (nearThirdOrCenter <= 0.07) {
                score += 4
            } else if (nearThirdOrCenter >= 0.16) {
                score -= 8
                deductions += ScoreDeduction("重心略偏", 8)
            }
        }
        if (wasReady) score += 3
        return score.coerceIn(35, 98)
    }

    private fun scoreBackground(
        clutter: Double?,
        unresolvedStep: Boolean,
        cue: DirectorCue?,
        sceneKind: PhotoSceneKind,
        deductions: MutableList<ScoreDeduction>,
    ): Int {
        // Landscape / architecture scenes have natural rich textures (waves, leaves, facades):
        // do NOT falsely penalize global gradient clutter as "messy background".
        var score = if (sceneKind == PhotoSceneKind.LANDSCAPE) {
            88
        } else if (clutter != null) {
            val raw = (94.0 - clutter * 34.0).roundToInt()
            if (clutter > 0.68) {
                deductions += ScoreDeduction(if (sceneKind == PhotoSceneKind.PORTRAIT) "人物背景略杂" else "背景略杂", 10, "下一张侧移半步避开杂乱背景")
            }
            raw
        } else {
            82
        }
        if (unresolvedStep) {
            score -= 12
            deductions += ScoreDeduction("机位遮挡未避开", 12, "下一张按提示侧移半步避开背景穿帮")
        }
        if (cue?.category == DirectorCategory.BACKGROUND) {
            score -= 6
        }
        return score.coerceIn(38, 96)
    }

    private fun scoreNaturalness(
        box: FaceBox?,
        meanLuma: Int?,
        zoomRatio: Float,
        sceneKind: PhotoSceneKind,
        subjectVsBgDiff: Int?,
        highlightClipPct: Int?,
        shadowClipPct: Int?,
        deductions: MutableList<ScoreDeduction>,
    ): Int {
        var score = 90
        if (meanLuma != null) {
            when {
                meanLuma in 68..206 -> Unit
                meanLuma < 45 -> {
                    score -= 16
                    deductions += ScoreDeduction("画面偏暗", 16, "下一张靠近光源或点按主体后上滑微提曝光")
                }
                meanLuma > 226 -> {
                    score -= 16
                    deductions += ScoreDeduction("高光偏曝", 16, "下一张点按亮部并下滑压低一点曝光")
                }
                else -> {
                    score -= 7
                    deductions += ScoreDeduction(if (meanLuma < 68) "曝光略暗" else "画面略亮", 7)
                }
            }
        }
        if (sceneKind == PhotoSceneKind.PORTRAIT && subjectVsBgDiff != null && subjectVsBgDiff <= -24) {
            score -= 10
            deductions += ScoreDeduction("逆光人脸偏暗", 10, "下一张让人物侧身 30° 迎光或点人脸提亮曝光")
        }
        if (sceneKind == PhotoSceneKind.LANDSCAPE) {
            if ((highlightClipPct ?: 0) >= 12) {
                score -= 8
                deductions += ScoreDeduction("天空高光溢出", 8, "下一张点天空略降 EV 保留云层层次")
            }
            if ((shadowClipPct ?: 0) >= 18) {
                score -= 6
                deductions += ScoreDeduction("暗部细节偏少", 6)
            }
        }
        if (zoomRatio > 3.5f || zoomRatio < 0.65f) {
            score -= 6
        }
        if (sceneKind == PhotoSceneKind.PORTRAIT && box != null && box.top < 0.06) {
            score -= 8
            deductions += ScoreDeduction("头顶略紧", 8, "下一张略微抬高镜头或退半步，给头顶留出空间")
        }
        return score.coerceIn(40, 96)
    }
}

/**
 * Per-scene independent preference weights (portrait vs. landscape/still-life) supporting
 * positive reinforcement (capture / recrop / share) and negative feedback (quick delete).
 */
internal data class ScenePreferenceSlot(
    val thirdsWeight: Float = 0f,
    val centerWeight: Float = 0f,
    val tightWeight: Float = 0f,
    val headroomWeight: Float = 0f,
    val wideZoomWeight: Float = 0f,
    val standardZoomWeight: Float = 0f,
    val teleZoomWeight: Float = 0f,
    val filterWeights: Map<String, Float> = emptyMap(),
    val totalSignals: Int = 0,
) {
    fun record(
        choice: CompositionChoice?,
        zoomRatio: Float,
        filterId: String? = null,
        weight: Float = 1f,
    ): ScenePreferenceSlot {
        val decay = 0.94f
        var t = thirdsWeight * decay
        var c = centerWeight * decay
        var ti = tightWeight * decay
        var h = headroomWeight * decay
        when (choice) {
            CompositionChoice.LEFT_THIRD, CompositionChoice.RIGHT_THIRD, CompositionChoice.DIAGONAL -> t += weight
            CompositionChoice.CENTER, CompositionChoice.LEADING_FRAME, CompositionChoice.GROUP_BALANCE -> c += weight
            CompositionChoice.TIGHT_TOP -> ti += weight
            CompositionChoice.MORE_HEADROOM, CompositionChoice.SCENIC_PORTRAIT,
            CompositionChoice.LOWER_THIRD, CompositionChoice.LOW_ANGLE_TALL -> h += weight
            else -> Unit
        }
        var wz = wideZoomWeight * decay
        var sz = standardZoomWeight * decay
        var tz = teleZoomWeight * decay
        when {
            zoomRatio < 0.9f -> wz += weight
            zoomRatio >= 1.75f -> tz += weight
            else -> sz += weight
        }
        val nextFilters = filterWeights
            .mapValues { (_, v) -> v * decay }
            .filterValues { it >= 0.15f }
            .toMutableMap()
        if (!filterId.isNullOrBlank() && filterId != FilterPreset.ORIGINAL.id) {
            nextFilters[filterId] = (nextFilters[filterId] ?: 0f) + weight
        }
        return ScenePreferenceSlot(
            thirdsWeight = t,
            centerWeight = c,
            tightWeight = ti,
            headroomWeight = h,
            wideZoomWeight = wz,
            standardZoomWeight = sz,
            teleZoomWeight = tz,
            filterWeights = nextFilters,
            totalSignals = totalSignals + 1,
        )
    }

    fun recordNegative(
        choice: CompositionChoice?,
        zoomRatio: Float,
        filterId: String? = null,
        weight: Float = 1f,
    ): ScenePreferenceSlot {
        var t = thirdsWeight
        var c = centerWeight
        var ti = tightWeight
        var h = headroomWeight
        when (choice) {
            CompositionChoice.LEFT_THIRD, CompositionChoice.RIGHT_THIRD, CompositionChoice.DIAGONAL -> t = (t - weight).coerceAtLeast(0f)
            CompositionChoice.CENTER, CompositionChoice.LEADING_FRAME, CompositionChoice.GROUP_BALANCE -> c = (c - weight).coerceAtLeast(0f)
            CompositionChoice.TIGHT_TOP -> ti = (ti - weight).coerceAtLeast(0f)
            CompositionChoice.MORE_HEADROOM, CompositionChoice.SCENIC_PORTRAIT,
            CompositionChoice.LOWER_THIRD, CompositionChoice.LOW_ANGLE_TALL -> h = (h - weight).coerceAtLeast(0f)
            else -> Unit
        }
        var wz = wideZoomWeight
        var sz = standardZoomWeight
        var tz = teleZoomWeight
        when {
            zoomRatio < 0.9f -> wz = (wz - weight).coerceAtLeast(0f)
            zoomRatio >= 1.75f -> tz = (tz - weight).coerceAtLeast(0f)
            else -> sz = (sz - weight).coerceAtLeast(0f)
        }
        val nextFilters = filterWeights.toMutableMap()
        if (!filterId.isNullOrBlank() && filterId in nextFilters) {
            val reduced = (nextFilters[filterId]!! - weight).coerceAtLeast(0f)
            if (reduced < 0.15f) nextFilters.remove(filterId) else nextFilters[filterId] = reduced
        }
        return copy(
            thirdsWeight = t,
            centerWeight = c,
            tightWeight = ti,
            headroomWeight = h,
            wideZoomWeight = wz,
            standardZoomWeight = sz,
            teleZoomWeight = tz,
            filterWeights = nextFilters,
        )
    }

    fun dominantStyleLabel(): String? {
        if (totalSignals < AestheticPreferenceProfile.MIN_SIGNALS_FOR_PRIOR) return null
        val entries = listOf(
            "三分留白构图" to thirdsWeight,
            "居中对称构图" to centerWeight,
            "紧凑特写构图" to tightWeight,
            "大留白呼吸感构图" to headroomWeight,
        ).sortedByDescending { it.second }
        val top = entries.firstOrNull() ?: return null
        val second = entries.getOrNull(1)?.second ?: 0f
        return top.takeIf { it.second >= 2.0f && it.second >= second * 1.25f }?.first
    }

    fun dominantZoomLabel(): String? {
        if (totalSignals < AestheticPreferenceProfile.MIN_SIGNALS_FOR_PRIOR) return null
        val entries = listOf(
            "广角大场景" to wideZoomWeight,
            "中长焦(2x及以上)聚焦" to teleZoomWeight,
        ).sortedByDescending { it.second }
        return entries.firstOrNull()?.takeIf { it.second >= 2.2f && it.second > standardZoomWeight * 1.15f }?.first
    }

    fun dominantFilterName(): String? {
        if (totalSignals < AestheticPreferenceProfile.MIN_SIGNALS_FOR_PRIOR) return null
        val top = filterWeights.maxByOrNull { it.value } ?: return null
        if (top.value < 2.2f) return null
        return FilterPreset.fromId(top.key).takeIf { it != FilterPreset.ORIGINAL }?.displayName
    }

    fun compactInsight(): String? {
        val parts = listOfNotNull(dominantStyleLabel(), dominantZoomLabel(), dominantFilterName())
        return if (parts.isEmpty()) null else parts.joinToString("·")
    }

    fun promptPrior(scenePrefix: String?): String? {
        val style = dominantStyleLabel()
        val zoom = dominantZoomLabel()
        val filter = dominantFilterName()
        if (style == null && zoom == null && filter == null) return null
        val body = listOfNotNull(style, zoom, filter?.let { "「$it」色调" }).joinToString("与")
        val prefix = if (scenePrefix.isNullOrBlank()) "用户近期偏好" else "用户拍${scenePrefix}时近期偏好"
        return "${prefix}${body}，同等条件下可适当倾斜。"
    }
}

internal data class AestheticPreferenceProfile(
    val portrait: ScenePreferenceSlot = ScenePreferenceSlot(),
    val scene: ScenePreferenceSlot = ScenePreferenceSlot(),
) {
    val totalSignals: Int get() = portrait.totalSignals + scene.totalSignals

    fun recordComposition(
        choice: CompositionChoice?,
        zoomRatio: Float,
        weight: Float = 1f,
        isPortrait: Boolean = false,
        filterId: String? = null,
    ): AestheticPreferenceProfile = if (isPortrait) {
        copy(portrait = portrait.record(choice, zoomRatio, filterId, weight))
    } else {
        copy(scene = scene.record(choice, zoomRatio, filterId, weight))
    }

    fun recordNegativeFeedback(
        choice: CompositionChoice?,
        zoomRatio: Float,
        isPortrait: Boolean,
        filterId: String? = null,
        weight: Float = 1f,
    ): AestheticPreferenceProfile = if (isPortrait) {
        copy(portrait = portrait.recordNegative(choice, zoomRatio, filterId, weight))
    } else {
        copy(scene = scene.recordNegative(choice, zoomRatio, filterId, weight))
    }

    fun recordRecrop(
        proposalId: String,
        weight: Float = 1.5f,
        isPortrait: Boolean = false,
    ): AestheticPreferenceProfile {
        val mapped = when (proposalId) {
            "rule_of_thirds" -> CompositionChoice.LEFT_THIRD
            "tight_focus", "half_body_closeup", "face_closeup" -> CompositionChoice.TIGHT_TOP
            "balanced_center" -> CompositionChoice.CENTER
            else -> null
        }
        val portraitTarget = isPortrait || proposalId == "half_body_closeup" || proposalId == "face_closeup"
        return recordComposition(mapped, zoomRatio = 1f, weight = weight, isPortrait = portraitTarget)
    }

    fun promptPrior(isPortrait: Boolean? = null): String? = when (isPortrait) {
        true -> portrait.promptPrior("人像")
        false -> scene.promptPrior("风景/静物")
        null -> {
            val primary = if (portrait.totalSignals > scene.totalSignals) portrait else scene
            primary.promptPrior(null)
        }
    }

    fun summaryLabel(): String {
        val p = portrait.compactInsight()
        val s = scene.compactInsight()
        return when {
            p != null && s != null -> "人像：$p；风景：$s"
            p != null -> "人像偏爱：$p"
            s != null -> "风景偏爱：$s"
            else -> "正在学习你的拍摄偏好（已记录 $totalSignals 次）"
        }
    }

    companion object {
        const val MIN_SIGNALS_FOR_PRIOR = 3
    }
}

internal data class RecentCaptureFeedbackMeta(
    val capturedAtMs: Long,
    val choice: CompositionChoice?,
    val zoomRatio: Float,
    val isPortrait: Boolean,
    val filterId: String?,
    val shareRecorded: Boolean = false,
)

internal class RecentCaptureFeedback {
    private val entries = LinkedHashMap<String, RecentCaptureFeedbackMeta>()

    @Synchronized fun remember(key: String, meta: RecentCaptureFeedbackMeta) {
        val previous = entries.remove(key)
        entries[key] = meta.copy(shareRecorded = previous?.shareRecorded == true)
        if (entries.size > 32) entries.remove(entries.keys.first())
    }

    @Synchronized fun selectedForSharing(key: String): RecentCaptureFeedbackMeta? {
        val meta = entries[key] ?: return null
        if (meta.shareRecorded) return null
        entries[key] = meta.copy(shareRecorded = true)
        return meta
    }

    @Synchronized fun remove(key: String) = entries.remove(key)
    @Synchronized fun clear() = entries.clear()
}

internal class AestheticPreferenceStore(context: Context) {
    private val prefs = context.getSharedPreferences("lumi_aesthetic_prefs", Context.MODE_PRIVATE)
    private val recentCaptures = RecentCaptureFeedback()

    fun read(): AestheticPreferenceProfile {
        val hasV2 = prefs.getBoolean("v2_migrated", false)
        if (!hasV2 && prefs.getInt("signals", 0) > 0) {
            // Migrate legacy flat v1 preferences into the scene slot cleanly.
            val legacy = ScenePreferenceSlot(
                thirdsWeight = prefs.getFloat("thirds", 0f),
                centerWeight = prefs.getFloat("center", 0f),
                tightWeight = prefs.getFloat("tight", 0f),
                headroomWeight = prefs.getFloat("headroom", 0f),
                wideZoomWeight = prefs.getFloat("wide_zoom", 0f),
                standardZoomWeight = prefs.getFloat("std_zoom", 0f),
                teleZoomWeight = prefs.getFloat("tele_zoom", 0f),
                totalSignals = prefs.getInt("signals", 0),
            )
            val migrated = AestheticPreferenceProfile(scene = legacy)
            save(migrated)
            return migrated
        }
        return AestheticPreferenceProfile(
            portrait = readSlot("p_"),
            scene = readSlot("s_"),
        )
    }

    fun save(profile: AestheticPreferenceProfile) {
        val editor = prefs.edit().putBoolean("v2_migrated", true)
        writeSlot(editor, "p_", profile.portrait)
        writeSlot(editor, "s_", profile.scene)
        editor.apply()
    }

    fun recordComposition(
        choice: CompositionChoice?,
        zoomRatio: Float,
        isPortrait: Boolean = false,
        filterId: String? = null,
        photoKey: String? = null,
        weight: Float = 1f,
    ): AestheticPreferenceProfile {
        val now = System.currentTimeMillis()
        if (!photoKey.isNullOrBlank()) {
            recentCaptures.remember(photoKey, RecentCaptureFeedbackMeta(now, choice, zoomRatio, isPortrait, filterId))
        }
        val updated = read().recordComposition(choice, zoomRatio, weight = weight, isPortrait = isPortrait, filterId = filterId)
        save(updated)
        return updated
    }

    fun recordRecrop(proposalId: String, isPortrait: Boolean = false): AestheticPreferenceProfile {
        val updated = read().recordRecrop(proposalId, isPortrait = isPortrait)
        save(updated)
        return updated
    }

    fun recordPhotoShared(photoKey: String): AestheticPreferenceProfile? {
        val meta = recentCaptures.selectedForSharing(photoKey) ?: return null
        val updated = read().recordComposition(
            choice = meta.choice,
            zoomRatio = meta.zoomRatio,
            weight = 1.2f,
            isPortrait = meta.isPortrait,
            filterId = meta.filterId,
        )
        save(updated)
        return updated
    }

    /**
     * Applies negative feedback (-1.0) if a photo is deleted within 5 minutes of capture,
     * quickly phasing out framing/zoom/filter combinations the user disliked.
     */
    fun recordPhotoDeleted(photoKey: String, nowMs: Long = System.currentTimeMillis()): AestheticPreferenceProfile? {
        val meta = recentCaptures.remove(photoKey) ?: return null
        if (nowMs - meta.capturedAtMs > DELETE_NEGATIVE_WINDOW_MS) return null
        val updated = read().recordNegativeFeedback(
            choice = meta.choice,
            zoomRatio = meta.zoomRatio,
            isPortrait = meta.isPortrait,
            filterId = meta.filterId,
            weight = 1.0f,
        )
        save(updated)
        return updated
    }

    fun clear(): AestheticPreferenceProfile {
        recentCaptures.clear()
        prefs.edit().clear().apply()
        return AestheticPreferenceProfile()
    }

    private fun readSlot(prefix: String): ScenePreferenceSlot {
        val rawFilters = prefs.getString("${prefix}filters", null).orEmpty()
        val filters = buildMap {
            rawFilters.split(";").forEach { entry ->
                val parts = entry.split("=")
                if (parts.size == 2) {
                    val v = parts[1].toFloatOrNull()
                    if (parts[0].isNotBlank() && v != null && v > 0f) put(parts[0], v)
                }
            }
        }
        return ScenePreferenceSlot(
            thirdsWeight = prefs.getFloat("${prefix}thirds", 0f),
            centerWeight = prefs.getFloat("${prefix}center", 0f),
            tightWeight = prefs.getFloat("${prefix}tight", 0f),
            headroomWeight = prefs.getFloat("${prefix}headroom", 0f),
            wideZoomWeight = prefs.getFloat("${prefix}wide_zoom", 0f),
            standardZoomWeight = prefs.getFloat("${prefix}std_zoom", 0f),
            teleZoomWeight = prefs.getFloat("${prefix}tele_zoom", 0f),
            filterWeights = filters,
            totalSignals = prefs.getInt("${prefix}signals", 0),
        )
    }

    private fun writeSlot(
        editor: android.content.SharedPreferences.Editor,
        prefix: String,
        slot: ScenePreferenceSlot,
    ) {
        val encodedFilters = slot.filterWeights.entries
            .sortedByDescending { it.value }
            .take(6)
            .joinToString(";") { (k, v) -> "$k=${String.format(Locale.ROOT, "%.2f", v)}" }
        editor
            .putFloat("${prefix}thirds", slot.thirdsWeight)
            .putFloat("${prefix}center", slot.centerWeight)
            .putFloat("${prefix}tight", slot.tightWeight)
            .putFloat("${prefix}headroom", slot.headroomWeight)
            .putFloat("${prefix}wide_zoom", slot.wideZoomWeight)
            .putFloat("${prefix}std_zoom", slot.standardZoomWeight)
            .putFloat("${prefix}tele_zoom", slot.teleZoomWeight)
            .putString("${prefix}filters", encodedFilters)
            .putInt("${prefix}signals", slot.totalSignals)
    }

    companion object {
        const val DELETE_NEGATIVE_WINDOW_MS = 5 * 60 * 1000L
    }
}
