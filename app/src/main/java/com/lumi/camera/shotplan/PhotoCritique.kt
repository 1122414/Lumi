package com.lumi.camera.shotplan

import android.graphics.Bitmap
import android.util.Base64
import android.util.JsonReader
import android.util.JsonToken
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.StringReader
import java.util.Locale
import kotlin.math.max
import kotlin.math.roundToInt

/**
 * On-demand 3-part photographer critique returned only when the user explicitly taps
 * "AI 点评这张" in post-shot review. Zero daily token cost during normal shooting.
 */
internal data class PhotoCritique(
    val highlight: String,
    val regret: String,
    val nextShotPlan: String,
)

internal object PhotoCritiqueProtocol {
    val prompt: String = """
        你是专业旅行摄影导师，请对用户刚拍的这张成片给出真诚、具体、不套话的 3 句点评，仅输出紧凑 JSON：
        {"highlight":"人物在左三分线留白舒展，窗侧光打亮了轮廓很有层次","regret":"地平线略微右倾，右下角路人杂物稍微分散视线","next_shot":"下一张先拉平水平线并切到 2x 避开右下角杂物，画面会更高级"}
        要求：
        - highlight：26字以内，指出这张照片最值得肯定的 1 个真实亮点（构图/光线/神态/色彩）。
        - regret：26字以内，指出最影响出片感的 1 个具体遗憾（若几乎完美可写“整体完成度很高，仅细节可微调”）。
        - next_shot：28字以内，给出可执行的一步改进建议（可直接用于精裁或拍下一张）。
    """.trimIndent()

    fun encodeForCritique(bitmap: Bitmap, maxEdge: Int = 512, quality: Int = 78): ByteArray {
        val longest = max(bitmap.width, bitmap.height)
        val scaled = if (longest > maxEdge) {
            val ratio = maxEdge.toFloat() / longest.toFloat()
            val w = (bitmap.width * ratio).roundToInt().coerceAtLeast(1)
            val h = (bitmap.height * ratio).roundToInt().coerceAtLeast(1)
            Bitmap.createScaledBitmap(bitmap, w, h, true)
        } else {
            bitmap
        }
        return try {
            ByteArrayOutputStream().use { out ->
                scaled.compress(Bitmap.CompressFormat.JPEG, quality, out)
                out.toByteArray()
            }
        } finally {
            if (scaled !== bitmap && !scaled.isRecycled) scaled.recycle()
        }
    }

    fun request(model: String, jpeg: ByteArray, includeReasoningControl: Boolean = true): ByteArray {
        val url = "data:image/jpeg;base64," + Base64.encodeToString(jpeg, Base64.NO_WRAP)
        val content = JSONArray()
            .put(JSONObject().put("type", "text").put("text", prompt))
            .put(JSONObject().put("type", "image_url").put("image_url", JSONObject().put("url", url)))
        val messages = JSONArray().put(JSONObject().put("role", "user").put("content", content))
        val body = JSONObject().put("model", model).put("messages", messages).put("stream", false)
        if (includeReasoningControl && ChatProtocol.disablesReasoning(model)) {
            body.put("reasoning_effort", "none").put("max_tokens", 280)
        }
        return body.toString().toByteArray(Charsets.UTF_8)
    }

    fun response(body: String): PhotoCritique? {
        val choice = JSONObject(body).getJSONArray("choices").getJSONObject(0)
        val finish = choice.optString("finish_reason", "stop").trim().lowercase(Locale.ROOT)
        if (finish !in setOf("stop", "length", "null", "")) return null
        val message = choice.getJSONObject("message")
        val refusal = if (message.isNull("refusal")) "" else message.optString("refusal", "")
        if (refusal.isNotBlank()) return null
        val raw = ChatProtocol.extractMessageText(message) ?: return null
        val content = ChatProtocol.extractJsonPayload(raw)
        if (content.length > 4096 || !Recommendation.hasJsonTokens(content)) return null
        val fields = runCatching {
            JsonReader(StringReader(content)).use { reader ->
                readObject(reader, 0).takeIf { reader.peek() == JsonToken.END_DOCUMENT }
            }
        }.getOrNull() ?: return null
        return parseFields(fields)
    }

    internal fun parseFields(fields: Map<String, Any?>): PhotoCritique? {
        val highlight = cleanField(fields["highlight"], 42) ?: return null
        val regret = cleanField(fields["regret"], 42) ?: return null
        val nextShot = cleanField(fields["next_shot"] ?: fields["nextShot"], 46) ?: return null
        return PhotoCritique(
            highlight = highlight,
            regret = regret,
            nextShotPlan = nextShot,
        )
    }

    private fun cleanField(raw: Any?, maxChars: Int): String? {
        val s = (raw as? String)?.trim().orEmpty()
        if (s.isEmpty() || s.length > 140) return null
        if (s.any { it.isISOControl() || it == '\u2028' || it == '\u2029' }) return null
        return if (s.codePointCount(0, s.length) <= maxChars) {
            s
        } else {
            val end = s.offsetByCodePoints(0, maxChars - 1)
            s.substring(0, end) + "…"
        }
    }

    private fun readObject(reader: JsonReader, depth: Int): Map<String, Any?> {
        require(depth <= 4)
        reader.beginObject()
        val map = mutableMapOf<String, Any?>()
        while (reader.hasNext()) {
            val k = reader.nextName()
            map[k] = readValue(reader, depth + 1)
        }
        reader.endObject()
        return map
    }

    private fun readValue(reader: JsonReader, depth: Int): Any? {
        require(depth <= 4)
        return when (reader.peek()) {
            JsonToken.BEGIN_OBJECT -> readObject(reader, depth)
            JsonToken.BEGIN_ARRAY -> {
                reader.beginArray()
                val list = mutableListOf<Any?>()
                while (reader.hasNext()) list += readValue(reader, depth + 1)
                reader.endArray()
                list
            }
            JsonToken.STRING -> reader.nextString()
            JsonToken.BOOLEAN -> reader.nextBoolean()
            JsonToken.NUMBER -> reader.nextDouble()
            JsonToken.NULL -> { reader.nextNull(); null }
            else -> error("unexpected token")
        }
    }
}
