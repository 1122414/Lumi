package com.lumi.camera.shotplan

import java.util.Locale

internal data class SessionShotRecord(
    val capturedAtMs: Long,
    val subjectName: String?,
    val choice: CompositionChoice?,
    val zoomRatio: Float,
    val wasReady: Boolean,
    val rollDeg: Double?,
    val lightTag: String?,
    val tipGiven: String?,
    val poseCue: String? = null,
)

// Keeps short-term memory of recent shots within the active shooting session so the AI director
// can give progressive "better than the previous shot" follow-up advice instead of repeating itself.
internal class SessionShotMemory(
    private val maxItems: Int = 3,
    private val expiryMs: Long = 180_000L,
    private val now: () -> Long = android.os.SystemClock::elapsedRealtime,
) {
    private val records = ArrayDeque<SessionShotRecord>()

    fun record(shot: SessionShotRecord) {
        prune(shot.capturedAtMs)
        records.addLast(shot)
        while (records.size > maxItems) records.removeFirst()
    }

    fun clear() {
        records.clear()
    }

    fun recentCount(nowMs: Long = now()): Int {
        prune(nowMs)
        return records.size
    }

    fun promptSummary(nowMs: Long = now()): String? {
        prune(nowMs)
        val last = records.lastOrNull() ?: return null
        val ageSec = ((nowMs - last.capturedAtMs) / 1000L).coerceAtLeast(1L)
        val zoomText = String.format(Locale.ROOT, "%.1f×", last.zoomRatio).removeSuffix(".0×").let {
            if (it.endsWith("×")) it else "${it}×"
        }
        val subjectPart = last.subjectName?.takeIf { it.isNotBlank() } ?: "同场景"
        val choicePart = last.choice?.label ?: "自然构图"
        val statusPart = buildList {
            add(if (last.wasReady) "上次构图已对齐" else "上次未完全对齐")
            if (last.rollDeg != null && kotlin.math.abs(last.rollDeg) > 3.5) add("画面略歪")
            last.lightTag?.takeIf { it.isNotBlank() }?.let { add("光线:$it") }
        }.joinToString("，")
        val countHint = if (records.size >= 2) "（本组已连拍${records.size}张）" else ""

        val recentTips = records.mapNotNull { it.tipGiven?.trim()?.takeIf(String::isNotEmpty) }.distinct().takeLast(2)
        val recentPoses = records.mapNotNull { it.poseCue?.trim()?.takeIf(String::isNotEmpty) }.distinct().takeLast(2)
        val dedupPart = buildString {
            if (recentTips.isNotEmpty() || recentPoses.isNotEmpty()) {
                append("上次已给")
                if (recentTips.isNotEmpty()) append("建议「${recentTips.joinToString(" / ")}」")
                if (recentTips.isNotEmpty() && recentPoses.isNotEmpty()) append("与")
                if (recentPoses.isNotEmpty()) append("动作「${recentPoses.joinToString(" / ")}」")
                append("，本次请勿重复，优先建议进阶变化（如切换 2× 半身特写、换侧逆光角度或换下一组动作）。")
            } else {
                append("如仍在拍同一场景，请避免机械重复，优先建议更进阶的景别/构图变化、表情神态或光影升级，帮助用户拍出比上一张更出片的一张。")
            }
        }
        return "【连拍迭代记忆】${ageSec}秒前刚拍过「$subjectPart·$choicePart」（$zoomText，$statusPart）$countHint。$dedupPart"
    }

    private fun prune(nowMs: Long) {
        while (records.isNotEmpty() && nowMs - records.first().capturedAtMs > expiryMs) {
            records.removeFirst()
        }
    }
}


// Main-thread shutter and completion order. A lens switch starts a fresh memory epoch.
internal class ShotOrder {
    data class Shot(val sequence: Long, val lensGeneration: Long)
    private var serial = 0L
    private var lens = 0L
    private var reviewed = 0L
    fun shutter() = Shot(++serial, lens)
    fun switchLens() { lens++ }
    fun accept(shot: Shot): Boolean {
        if (shot.lensGeneration != lens || shot.sequence <= reviewed) return false
        reviewed = shot.sequence
        return true
    }
}
