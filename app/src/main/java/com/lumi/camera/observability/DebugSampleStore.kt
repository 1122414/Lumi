package com.lumi.camera.observability

import android.content.Context
import android.util.Log
import com.lumi.camera.BuildConfig
import com.lumi.camera.shotplan.SelectedSubject
import com.lumi.camera.shotplan.SubjectCandidate
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors

internal data class DebugSample(val jpeg: ByteArray? = null, val candidates: List<SubjectCandidate> = emptyList(),
    val selected: SelectedSubject? = null, val cloudReply: String? = null, val cloudLatencyMs: Long? = null,
    val firstAdviceMs: Long? = null)

// One serial executor orders auto samples and user tags even while an earlier JPEG is encoding.
internal class DebugSampleQueue(private val serial: java.util.concurrent.Executor) {
    private var latest = DebugSample()
    fun reset() = serial.execute { latest = DebugSample() }
    fun submit(sample: DebugSample, encode: (() -> ByteArray)?, write: (DebugSample) -> Unit) {
        val snapshot = sample.copy(jpeg = sample.jpeg?.copyOf(), candidates = sample.candidates.toList())
        serial.execute {
            val complete = if (encode == null) snapshot else snapshot.copy(jpeg = runCatching(encode).getOrNull())
            latest = complete
            write(complete)
        }
    }

    fun tag(write: (DebugSample) -> Unit) = serial.execute { write(latest) }
}

/**
 * Debug-only local sample capture store for Phase 0 golden-set & discomfort triage.
 * Writes JPEG + JSON pairs to app-private `filesDir/debug_samples/` for `adb pull`.
 * Strictly no-op in release builds.
 */
internal object DebugSampleStore {
    private const val DIR_NAME = "debug_samples"
    private const val MAX_SAMPLES = 150
    private val ioExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "lumi-debug-sample").apply { isDaemon = true }
    }

    private val samples = DebugSampleQueue(ioExecutor)
    fun beginScene() { if (BuildConfig.DEBUG) samples.reset() }

    fun saveAutoSample(
        context: Context,
        jpeg: ByteArray? = null,
        candidates: List<SubjectCandidate>,
        selected: SelectedSubject?,
        cloudReply: String? = null,
        cloudLatencyMs: Long? = null,
        firstAdviceMs: Long? = null,
        encode: (() -> ByteArray)? = null,
    ) {
        if (!BuildConfig.DEBUG) return
        val app = context.applicationContext
        val sample = DebugSample(jpeg, candidates, selected,
            cloudReply?.let { LumiCrashGuard.sanitize(it).take(1200) }, cloudLatencyMs, firstAdviceMs)
        val telemetry = LumiTelemetry.snapshot()
        samples.submit(sample, encode) { writeSample(app, "auto", null, it, telemetry) }
    }

    fun saveDiscomfortSample(context: Context, tag: DiscomfortTag) {
        LumiTelemetry.recordDiscomfort(tag)
        if (!BuildConfig.DEBUG) return
        val app = context.applicationContext
        val telemetry = LumiTelemetry.snapshot()
        samples.tag { sample ->
            writeSample(app, "discomfort_${tag.id}", tag, sample, telemetry)
        }
    }

    fun sampleCount(context: Context): Int {
        if (!BuildConfig.DEBUG) return 0
        val dir = File(context.applicationContext.filesDir, DIR_NAME)
        return dir.listFiles { f -> f.name.endsWith(".json") }?.size ?: 0
    }

    private fun writeSample(
        context: Context,
        prefix: String,
        tag: DiscomfortTag?,
        sample: DebugSample,
        telemetry: TelemetrySnapshot,
    ) {
        val (jpeg, candidates, selected, cloudReply, cloudLatencyMs, firstAdviceMs) = sample
        runCatching {
            val dir = File(context.filesDir, DIR_NAME).apply { mkdirs() }
            val stamp = SimpleDateFormat("yyyyMMdd_HHmmss_SSS", Locale.ROOT).format(Date())
            val baseName = "${stamp}_${prefix}_${java.util.UUID.randomUUID()}"
            var imageName: String? = null
            if (jpeg != null && jpeg.isNotEmpty()) {
                imageName = "$baseName.jpg"
                File(dir, imageName).writeBytes(jpeg)
            }
            val meta = JSONObject().apply {
                put("timestampMs", System.currentTimeMillis())
                put("tag", tag?.id ?: "auto")
                put("tagLabel", tag?.label ?: "自动采样")
                if (imageName != null) put("imageFile", imageName)
                put("candidates", JSONArray().apply {
                    for (c in candidates) {
                        put(JSONObject().apply {
                            put("id", c.id)
                            put("label", c.label)
                            put("person", c.person)
                            put("userPicked", c.userPicked)
                            put("box", JSONArray(listOf(c.box.left, c.box.top, c.box.right, c.box.bottom)))
                            put("seed", JSONArray(listOf(c.seed.x, c.seed.y)))
                        })
                    }
                })
                if (selected != null) {
                    put("selected", JSONObject().apply {
                        put("name", selected.name)
                        put("person", selected.person)
                        put("box", JSONArray(listOf(selected.bounds.left, selected.bounds.top, selected.bounds.right, selected.bounds.bottom)))
                        selected.seed?.let { put("seed", JSONArray(listOf(it.x, it.y))) }
                    })
                }
                if (!cloudReply.isNullOrBlank()) put("cloudReply", cloudReply)
                if (cloudLatencyMs != null) put("cloudLatencyMs", cloudLatencyMs)
                if (firstAdviceMs != null) put("firstAdviceMs", firstAdviceMs)
                put("telemetrySummary", telemetry.compactSummary())
            }
            File(dir, "$baseName.json").writeText(meta.toString(2))
            pruneOldSamples(dir)
        }.onFailure {
            Log.w("LumiCamera", "Failed to save debug sample", it)
        }
    }

    private fun pruneOldSamples(dir: File) {
        val jsons = dir.listFiles { f -> f.name.endsWith(".json") }
            ?.sortedByDescending { it.lastModified() }
            ?: return
        if (jsons.size <= MAX_SAMPLES) return
        for (old in jsons.drop(MAX_SAMPLES)) {
            val stem = old.name.removeSuffix(".json")
            old.delete()
            File(dir, "$stem.jpg").delete()
        }
    }
}
