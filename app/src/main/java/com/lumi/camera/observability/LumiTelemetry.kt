package com.lumi.camera.observability

import android.os.SystemClock
import java.util.Locale
import kotlin.math.roundToInt

internal enum class DiscomfortTag(val id: String, val label: String) {
    WRONG_SUBJECT("wrong_subject", "选错主体"),
    BAD_BOX("bad_box", "框不准"),
    RING_DRIFT("ring_drift", "绿环飘或丢"),
    TOO_SLOW("too_slow", "等太久"),
    TIRING_OR_NOISY("tiring_or_noisy", "追环太累或打扰"),
    IMAGE_QUALITY("image_quality", "画质不如自带"),
    OTHER("other", "其他"),
}

internal data class TelemetrySnapshot(
    val coldStartToFirstFrameMs: Long?,
    val avgShutterLatencyMs: Long?,
    val avgFilterSaveMs: Long?,
    val aiTriggeredCount: Int,
    val offlineBaselineCount: Int,
    val cloudSuccessCount: Int,
    val cloudFailureCount: Int,
    val cloudLatencyP50Ms: Long?,
    val cloudLatencyP95Ms: Long?,
    val firstAdviceP50Ms: Long?,
    val firstAdviceP95Ms: Long?,
    val analysisFrameP50Ms: Long?,
    val analysisFrameP95Ms: Long?,
    val subjectReselectCount: Int,
    val trackingLostCount: Int,
    val guidanceActiveMs: Long,
    val aiAbandonedCount: Int,
    val discomfortCounts: Map<DiscomfortTag, Int>,
    val guidanceReadyCount: Int,
    val readyShutterCount: Int,
    val totalCaptures: Int,
) {
    val cloudSuccessRatePct: Int?
        get() {
            val total = cloudSuccessCount + cloudFailureCount
            return if (total == 0) null else ((cloudSuccessCount * 100.0) / total).roundToInt()
        }

    val readyConversionPct: Int?
        get() = if (guidanceReadyCount == 0) null
        else ((readyShutterCount * 100.0) / guidanceReadyCount).roundToInt().coerceAtMost(100)

    val subjectReselectRatePct: Int?
        get() = if (aiTriggeredCount == 0) null
        else ((subjectReselectCount * 100.0) / aiTriggeredCount).roundToInt().coerceAtMost(100)

    val aiAbandonRatePct: Int?
        get() = if (aiTriggeredCount == 0) null
        else ((aiAbandonedCount * 100.0) / aiTriggeredCount).roundToInt().coerceAtMost(100)

    val trackingLostPerMin: Double?
        get() = if (guidanceActiveMs < 10_000L) null
        else trackingLostCount * 60_000.0 / guidanceActiveMs

    val totalDiscomfortCount: Int
        get() = discomfortCounts.values.sum()

    fun compactSummary(): String {
        val parts = mutableListOf<String>()
        coldStartToFirstFrameMs?.let { parts += "首帧 ${it}ms" }
        firstAdviceP50Ms?.let { parts += "首建议 ${it}ms" }
        cloudLatencyP50Ms?.let { parts += "云端 P50 ${it}ms" }
        analysisFrameP95Ms?.let { parts += "分析 P95 ${it}ms" }
        subjectReselectRatePct?.let { parts += "改选率 ${it}%" }
        if (totalCaptures > 0) parts += "本次拍摄 ${totalCaptures} 张"
        readyConversionPct?.let { parts += "绿环成片率 ${it}%" }
        return if (parts.isEmpty()) "本次会话尚无拍摄打点" else parts.joinToString(" · ")
    }

    fun detailedReport(): String = buildString {
        appendLine("冷启动首帧：${coldStartToFirstFrameMs?.let { "${it} ms" } ?: "—"}")
        appendLine("分析帧耗时：P50 ${analysisFrameP50Ms?.let { "${it} ms" } ?: "—"} / P95 ${analysisFrameP95Ms?.let { "${it} ms" } ?: "—"}")
        appendLine("快门落盘均值：${avgShutterLatencyMs?.let { "${it} ms" } ?: "—"}")
        appendLine("滤镜异步渲染均值：${avgFilterSaveMs?.let { "${it} ms" } ?: "—"}")
        appendLine("AI 构图触发：${aiTriggeredCount} 次（端侧瞬时 ${offlineBaselineCount} 次）")
        appendLine("首个建议耗时：P50 ${firstAdviceP50Ms?.let { "${it} ms" } ?: "—"} / P95 ${firstAdviceP95Ms?.let { "${it} ms" } ?: "—"}")
        val cloudRate = cloudSuccessRatePct?.let { "$it%" } ?: "—"
        appendLine("云端导演：成功 $cloudSuccessCount / 失败 $cloudFailureCount（$cloudRate）")
        appendLine("云端耗时：P50 ${cloudLatencyP50Ms?.let { "${it} ms" } ?: "—"} / P95 ${cloudLatencyP95Ms?.let { "${it} ms" } ?: "—"}")
        val reselect = subjectReselectRatePct?.let { "$it%" } ?: "—"
        val abandon = aiAbandonRatePct?.let { "$it%" } ?: "—"
        val lostRate = trackingLostPerMin?.let { String.format(Locale.ROOT, "%.1f 次/分", it) } ?: "—"
        appendLine("信任质量：改选 $subjectReselectCount 次（$reselect） · 丢跟 $trackingLostCount 次（$lostRate） · 放弃 $aiAbandonedCount 次（$abandon）")
        if (totalDiscomfortCount > 0) {
            val topTags = discomfortCounts.entries
                .filter { it.value > 0 }
                .sortedByDescending { it.value }
                .joinToString(" / ") { "${it.key.label}:${it.value}" }
            appendLine("不爽标记（共 $totalDiscomfortCount 次）：$topTags")
        }
        val conv = readyConversionPct?.let { "$it%" } ?: "—"
        append(
            String.format(
                Locale.ROOT,
                "对齐转化：就绪 %d 次 · 对齐快门 %d 次（%s） · 总快门 %d",
                guidanceReadyCount,
                readyShutterCount,
                conv,
                totalCaptures,
            ),
        )
    }
}

/**
 * Lightweight, privacy-safe in-memory North Star telemetry recorder.
 * Never records image pixels, user PII, or API credentials.
 */
internal object LumiTelemetry {
    private const val MAX_SAMPLES = 64
    private val lock = Any()

    private var processStartElapsedMs: Long? = null
    private var coldStartToFirstFrameMs: Long? = null

    private val shutterLatencies = ArrayDeque<Long>()
    private val filterSaveLatencies = ArrayDeque<Long>()
    private val cloudLatencies = ArrayDeque<Long>()
    private val firstAdviceLatencies = ArrayDeque<Long>()
    private val analysisFrameLatencies = ArrayDeque<Long>()

    private var aiTriggeredCount = 0
    private var offlineBaselineCount = 0
    private var cloudSuccessCount = 0
    private var cloudFailureCount = 0
    private var subjectReselectCount = 0
    private var trackingLostCount = 0
    private var guidanceActiveMs = 0L
    private var aiAbandonedCount = 0
    private val discomfortCounts = mutableMapOf<DiscomfortTag, Int>()
    private var guidanceReadyCount = 0
    private var readyShutterCount = 0
    private var totalCaptures = 0

    fun markProcessStart(nowElapsedMs: Long = SystemClock.elapsedRealtime()) = synchronized(lock) {
        if (processStartElapsedMs == null) {
            processStartElapsedMs = nowElapsedMs
        }
    }

    fun markFirstViewfinderFrame(nowElapsedMs: Long = SystemClock.elapsedRealtime()) = synchronized(lock) {
        if (coldStartToFirstFrameMs == null) {
            val start = processStartElapsedMs ?: return@synchronized
            val delta = (nowElapsedMs - start).coerceAtLeast(0L)
            if (delta in 0..30_000L) {
                coldStartToFirstFrameMs = delta
            }
        }
    }

    fun recordAiTriggered(launchedOfflineBaseline: Boolean) = synchronized(lock) {
        aiTriggeredCount++
        if (launchedOfflineBaseline) offlineBaselineCount++
    }

    fun recordFirstAdviceLatency(latencyMs: Long) = synchronized(lock) {
        if (latencyMs in 0..30_000L) {
            addBounded(firstAdviceLatencies, latencyMs)
        }
    }

    fun recordAnalysisFrameLatency(latencyMs: Long) = synchronized(lock) {
        if (latencyMs in 0..5_000L) {
            addBounded(analysisFrameLatencies, latencyMs)
        }
    }

    fun recordSubjectReselected() = synchronized(lock) {
        subjectReselectCount++
    }

    fun recordTrackingLost() = synchronized(lock) {
        trackingLostCount++
    }

    fun addGuidanceActiveDuration(durationMs: Long) = synchronized(lock) {
        if (durationMs in 1..600_000L) {
            guidanceActiveMs += durationMs
        }
    }

    fun recordAiAbandoned() = synchronized(lock) {
        aiAbandonedCount++
    }

    fun recordDiscomfort(tag: DiscomfortTag) = synchronized(lock) {
        discomfortCounts[tag] = (discomfortCounts[tag] ?: 0) + 1
    }

    fun recordCloudOutcome(succeeded: Boolean, latencyMs: Long? = null) = synchronized(lock) {
        if (succeeded) {
            cloudSuccessCount++
            if (latencyMs != null && latencyMs in 0..60_000L) {
                addBounded(cloudLatencies, latencyMs)
            }
        } else {
            cloudFailureCount++
        }
    }

    fun recordGuidanceReady() = synchronized(lock) {
        guidanceReadyCount++
    }

    fun recordCapture(wasReady: Boolean, shutterLatencyMs: Long? = null, filterSaveMs: Long? = null) = synchronized(lock) {
        totalCaptures++
        if (wasReady) readyShutterCount++
        if (shutterLatencyMs != null && shutterLatencyMs in 0..30_000L) {
            addBounded(shutterLatencies, shutterLatencyMs)
        }
        if (filterSaveMs != null && filterSaveMs in 0..30_000L) {
            addBounded(filterSaveLatencies, filterSaveMs)
        }
    }

    fun snapshot(): TelemetrySnapshot = synchronized(lock) {
        TelemetrySnapshot(
            coldStartToFirstFrameMs = coldStartToFirstFrameMs,
            avgShutterLatencyMs = shutterLatencies.averageOrNull(),
            avgFilterSaveMs = filterSaveLatencies.averageOrNull(),
            aiTriggeredCount = aiTriggeredCount,
            offlineBaselineCount = offlineBaselineCount,
            cloudSuccessCount = cloudSuccessCount,
            cloudFailureCount = cloudFailureCount,
            cloudLatencyP50Ms = percentile(cloudLatencies, 0.50),
            cloudLatencyP95Ms = percentile(cloudLatencies, 0.95),
            firstAdviceP50Ms = percentile(firstAdviceLatencies, 0.50),
            firstAdviceP95Ms = percentile(firstAdviceLatencies, 0.95),
            analysisFrameP50Ms = percentile(analysisFrameLatencies, 0.50),
            analysisFrameP95Ms = percentile(analysisFrameLatencies, 0.95),
            subjectReselectCount = subjectReselectCount,
            trackingLostCount = trackingLostCount,
            guidanceActiveMs = guidanceActiveMs,
            aiAbandonedCount = aiAbandonedCount,
            discomfortCounts = discomfortCounts.toMap(),
            guidanceReadyCount = guidanceReadyCount,
            readyShutterCount = readyShutterCount,
            totalCaptures = totalCaptures,
        )
    }

    fun reset() = synchronized(lock) {
        processStartElapsedMs = null
        coldStartToFirstFrameMs = null
        shutterLatencies.clear()
        filterSaveLatencies.clear()
        cloudLatencies.clear()
        firstAdviceLatencies.clear()
        analysisFrameLatencies.clear()
        aiTriggeredCount = 0
        offlineBaselineCount = 0
        cloudSuccessCount = 0
        cloudFailureCount = 0
        subjectReselectCount = 0
        trackingLostCount = 0
        guidanceActiveMs = 0L
        aiAbandonedCount = 0
        discomfortCounts.clear()
        guidanceReadyCount = 0
        readyShutterCount = 0
        totalCaptures = 0
    }

    private fun addBounded(queue: ArrayDeque<Long>, value: Long) {
        if (queue.size >= MAX_SAMPLES) queue.removeFirst()
        queue.addLast(value)
    }

    private fun ArrayDeque<Long>.averageOrNull(): Long? =
        if (isEmpty()) null else (sum().toDouble() / size).roundToInt().toLong()

    private fun percentile(samples: ArrayDeque<Long>, p: Double): Long? {
        if (samples.isEmpty()) return null
        val sorted = samples.sorted()
        val idx = ((sorted.size - 1) * p).roundToInt().coerceIn(0, sorted.lastIndex)
        return sorted[idx]
    }
}
