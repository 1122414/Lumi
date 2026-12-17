package com.lumi.camera.shotplan

import android.util.Base64
import android.util.JsonReader
import android.util.JsonToken
import org.json.JSONArray
import org.json.JSONObject
import java.io.StringReader
import java.util.Locale

internal data class AiPoseOption(
    val style: String,
    val cue: String,
    val tip: String? = null,
    val silhouette: PoseSilhouette? = null,
)

internal data class AiPosePlan(
    val sceneSummary: String,
    val group: PoseSubjectGroup,
    val options: List<AiPoseOption>,
    val generatedAtMs: Long = System.currentTimeMillis(),
)

/**
 * Dedicated scene-aware AI pose director protocol (T2).
 * Inspects the live camera frame (real props, walls, windows, lighting, clothing, posture)
 * and returns 3-4 distinct, non-generic, speakable pose options with matching vector silhouettes.
 */
internal object PoseDirectorProtocol {

    // A cropped preview cannot establish footing. Keep explicit retreat or climbing directions out of pose advice.
    private val reposition = Regex(
        "后退|退后|后撤|(?:后错|退)[一二两三四五几半0-9]+步|[往向]后[走挪迈]|站高一级|" +
            "(?:走到|靠近|站到|站上|爬上|登上|坐到|坐在|坐).{0,8}(?:岩石|悬崖|岸边|水边|观景台边缘)",
    )

    private fun PoseSubjectGroup.supports(shape: PoseSilhouette): Boolean {
        val multiple = this == PoseSubjectGroup.COUPLE || this == PoseSubjectGroup.GROUP
        return (shape == PoseSilhouette.COUPLE_GROUP) == multiple
    }

    fun promptFor(
        group: PoseSubjectGroup,
        isFrontCamera: Boolean,
        avoidCues: List<String> = emptyList(),
    ): String = buildString {
        val shapes = PoseSilhouette.entries.filter { group.supports(it) }
        val silhouette = shapes.joinToString("|") { it.wireName } + if (shapes.size > 1) " 选一" else ""
        val groupRule = when (group) {
            PoseSubjectGroup.FEMALE ->
                "被拍对象为女生：重自然曲线、重心错落、手部轻互动支点，避免生硬比耶或直站。"
            PoseSubjectGroup.MALE ->
                "被拍对象为男生：重松弛感与不僵硬（看侧方不死盯镜头），避免女性化动作。"
            PoseSubjectGroup.COUPLE ->
                "被拍对象为双人：重两人之间的眼神交流、前后错位层次、轻搭肩/并肩抓拍等自然互动。"
            PoseSubjectGroup.GROUP ->
                "被拍对象为多人合影：重高低错落（前蹲后站或微侧身收肩）、向中心聚拢留背景、口令抓拍自然笑声。"
        }
        val cameraHint = if (isFrontCamera) {
            "当前为前置自拍镜头，动作需适合手持自拍构图（如手机高度、侧脸角度、单手互动）。"
        } else {
            "当前为后置他拍镜头，口令需让摄影师可以直接张嘴念给被拍者听。"
        }
        append("你是现场人像摄影导演。请仔细观察这张实时取景画面里的真实环境、支点道具、光线方向以及人物当前状态，输出紧凑 JSON，严禁输出套话。")
        append("若画面有人物带星号编号框，请只为框内选定人物设计动作，结合周围环境和道具。")
        append(groupRule)
        append(cameraHint)
        append("仅输出如下格式 JSON：")
        append("{\"scene_summary\":\"<8至16字描述当前现场环境与光线>\",\"group\":\"${group.wireName}\",\"options\":[")
        append("{\"style\":\"<2至5字风格标签>\",\"cue\":\"<12至28字具体可执行动作口令>\",\"tip\":\"<14字以内机位或光线小贴士>\",\"silhouette\":\"$silhouette\"}")
        append("]}。")
        append("只用图中明确可见且被拍者能用的物件。不要借用摄影师的器材，也不要把背景当作可倚靠的支点。看不清时改用眼神、肩颈或手部动作。")
        append("每条cue只说一句，优先指挥最关键的两处动作，控制在18个汉字左右，机位和光线只写在tip。")
        append("三套动作都保持脚步和支撑点不动，只用眼神、头肩、手势或原地转身。全身入镜可以原地换重心。机位只说角度、取景或光线。")
        append("硬性要求：1) options 必须给出 3 条互不雷同、不同风格的方案（如松弛抓拍、显瘦显高、借道具互动、氛围侧颜等）；")
        append("2) 至少 2 条 cue 必须明确结合眼前画面中真实可见的环境或道具，严禁出现“自然微笑”“放松一点”这类空泛废话，必须具体到头/肩/手/脚/视线；")
        append("3) 若画面中暂时无人（用户在提前踩点），请直接基于眼前这个真实场景给出“站/坐在这里怎么拍最好看”的 3 套方案。")
        val cleanAvoid = avoidCues.map { it.trim() }.filter { it.length >= 4 }.takeLast(6)
        if (cleanAvoid.isNotEmpty()) {
            append("4) 请勿重复以下刚给过的动作，换全新角度或全新互动：")
            append(cleanAvoid.joinToString("；"))
            append("。")
        }
    }

    fun request(
        model: String,
        jpeg: ByteArray,
        group: PoseSubjectGroup,
        isFrontCamera: Boolean,
        avoidCues: List<String> = emptyList(),
        includeReasoningControl: Boolean = true,
    ): ByteArray {
        val url = "data:image/jpeg;base64," + Base64.encodeToString(jpeg, Base64.NO_WRAP)
        val content = JSONArray()
            .put(JSONObject().put("type", "text").put("text", promptFor(group, isFrontCamera, avoidCues)))
            .put(JSONObject().put("type", "image_url").put("image_url", JSONObject().put("url", url)))
        val messages = JSONArray().put(JSONObject().put("role", "user").put("content", content))
        val body = JSONObject().put("model", model).put("messages", messages).put("stream", false)
        if (includeReasoningControl && ChatProtocol.disablesReasoning(model)) {
            body.put("reasoning_effort", "none").put("max_tokens", 420)
        }
        return body.toString().toByteArray(Charsets.UTF_8)
    }

    fun response(body: String, fallbackGroup: PoseSubjectGroup): AiPosePlan? {
        val choice = JSONObject(body).getJSONArray("choices").getJSONObject(0)
        val finish = choice.optString("finish_reason", "stop").trim().lowercase(Locale.ROOT)
        if (finish !in setOf("stop", "length", "null", "")) return null
        val message = choice.getJSONObject("message")
        val refusal = if (message.isNull("refusal")) "" else message.optString("refusal", "")
        if (refusal.isNotBlank()) return null
        val raw = ChatProtocol.extractMessageText(message) ?: return null
        val payload = ChatProtocol.extractJsonPayload(raw)
        if (payload.length > 6144) return null
        val content = Recommendation.checkedJsonTokens(payload, allowWideFieldComma = finish == "stop") ?: return null
        val fields = runCatching {
            JsonReader(StringReader(content)).use { reader ->
                readObject(reader, 0).takeIf { reader.peek() == JsonToken.END_DOCUMENT }
            }
        }.getOrNull() ?: return null
        return parseFields(fields, fallbackGroup)
    }

    internal fun parseFields(
        fields: Map<String, Any?>,
        fallbackGroup: PoseSubjectGroup,
    ): AiPosePlan? {
        val group = fallbackGroup
        val responseGroup = PoseSubjectGroup.parse(fields["group"])
        if (responseGroup != null && responseGroup != group) return null
        val sceneSummary = cleanText(fields["scene_summary"] ?: fields["sceneSummary"], 24)
            ?.takeUnless(reposition::containsMatchIn) ?: "实时场景定制"
        val options = parseOptionsList(
            fields["options"] ?: fields["pose_options"],
            group,
            missingOutline = PoseSilhouette.COUPLE_GROUP.takeIf { responseGroup == group },
        )
        if (options.isEmpty()) return null
        return AiPosePlan(
            sceneSummary = sceneSummary,
            group = group,
            options = options,
        )
    }

    internal fun parseOptionsList(
        raw: Any?,
        fallbackGroup: PoseSubjectGroup,
        missingOutline: PoseSilhouette? = null,
    ): List<AiPoseOption> {
        val list = raw as? List<*> ?: return emptyList()
        val seenCues = HashSet<String>()
        val result = mutableListOf<AiPoseOption>()
        for (entry in list) {
            val map = entry as? Map<*, *> ?: continue
            val cue = cleanText(map["cue"], 42) ?: continue
            if (cue.length < 4 || reposition.containsMatchIn(cue) || !seenCues.add(cue)) continue
            val style = cleanText(map["style"], 8)?.takeUnless(reposition::containsMatchIn)
                ?: defaultStyleName(result.size)
            val tip = cleanText(map["tip"], 26)?.takeUnless(reposition::containsMatchIn)
            // A confirmed group has just one outline. An explicit null or invalid type still means no guide.
            val requested = if ("silhouette" in map) PoseSilhouette.parse(map["silhouette"]) else missingOutline
            val sil = requested?.takeIf { fallbackGroup.supports(it) }
            result += AiPoseOption(style = style, cue = cue, tip = tip, silhouette = sil)
            if (result.size >= 4) break
        }
        return result
    }

    private fun defaultStyleName(index: Int): String = when (index) {
        0 -> "自然抓拍"
        1 -> "显瘦显高"
        2 -> "氛围情绪"
        else -> "互动变体"
    }

    private fun cleanText(raw: Any?, maxLen: Int): String? {
        val text = (raw as? String)?.trim() ?: return null
        if (text.isEmpty() || text.any { it.isISOControl() || it == '\u2028' || it == '\u2029' }) return null
        return text.take(maxLen)
    }

    private fun readValue(reader: JsonReader, depth: Int): Any? {
        if (depth > 8) throw IllegalArgumentException("JSON too deep")
        return when (reader.peek()) {
            JsonToken.BEGIN_OBJECT -> readObject(reader, depth + 1)
            JsonToken.BEGIN_ARRAY -> readArray(reader, depth + 1)
            JsonToken.STRING -> reader.nextString()
            JsonToken.NUMBER -> reader.nextDouble()
            JsonToken.BOOLEAN -> reader.nextBoolean()
            JsonToken.NULL -> {
                reader.nextNull()
                null
            }
            else -> throw IllegalArgumentException("Unexpected token")
        }
    }

    private fun readObject(reader: JsonReader, depth: Int): Map<String, Any?> {
        val map = LinkedHashMap<String, Any?>()
        reader.beginObject()
        while (reader.hasNext()) {
            if (map.size >= 32) throw IllegalArgumentException("Too many keys")
            val key = reader.nextName()
            require(key !in map) { "Duplicate pose field" }
            map[key] = readValue(reader, depth)
        }
        reader.endObject()
        return map
    }

    private fun readArray(reader: JsonReader, depth: Int): List<Any?> {
        val list = mutableListOf<Any?>()
        reader.beginArray()
        while (reader.hasNext()) {
            if (list.size >= 16) throw IllegalArgumentException("Array too long")
            list += readValue(reader, depth)
        }
        reader.endArray()
        return list
    }
}
