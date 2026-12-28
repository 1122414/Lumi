package com.lumi.camera.shotplan

import android.util.Base64
import android.util.JsonReader
import android.util.JsonToken
import com.lumi.camera.filter.FilterPreset
import org.json.JSONArray
import org.json.JSONObject
import java.io.StringReader
import java.util.Locale

internal object ChatProtocol {
    val prompt get() = promptFor(CompositionPreset.AUTO)

    fun promptFor(
        preset: CompositionPreset,
        candidates: List<SubjectCandidate> = emptyList(),
        zoomStops: List<Float> = emptyList(),
        currentZoom: Float = 1f,
        preferencePrior: String? = null,
        telemetrySummary: String? = null,
        requestExposureAdvice: Boolean = false,
        referenceRecipe: ReferenceRecipe? = null,
        hasReferenceImage: Boolean = false,
        requestFilterAdvice: Boolean = false,
        activeFilterPreset: FilterPreset? = null,
        sessionMemoryHint: String? = null,
        separatePoseChannel: Boolean = false,
        feasibleChoices: Set<CompositionChoice> = CompositionChoice.entries.toSet(),
    ): String = buildString {
        val target = SubjectCandidates.framingSubject(candidates)
        val eligible = target?.let(::listOf) ?: candidates
        val choices = CompositionChoice.entries.filter { choice ->
            choice in feasibleChoices && when (choice) {
                CompositionChoice.LOW_ANGLE_TALL -> eligible.any { it.legs?.supportsFullBody == true }
                CompositionChoice.GROUP_BALANCE -> eligible.isEmpty() || eligible.any { it.isGroup }
                CompositionChoice.SCENIC_PORTRAIT -> eligible.isEmpty() || eligible.any { it.person }
                else -> true
            } && when (preset) {
                CompositionPreset.AUTO -> true
                CompositionPreset.RULE_OF_THIRDS -> choice in setOf(CompositionChoice.LEFT_THIRD, CompositionChoice.RIGHT_THIRD, CompositionChoice.KEEP)
                CompositionPreset.SYMMETRY -> choice in setOf(CompositionChoice.CENTER,CompositionChoice.LEADING_FRAME,CompositionChoice.KEEP)
                CompositionPreset.SCENIC_SPACE -> choice in setOf(CompositionChoice.SCENIC_PORTRAIT,CompositionChoice.LOWER_THIRD,CompositionChoice.KEEP)
                CompositionPreset.LOW_ANGLE -> choice in setOf(CompositionChoice.LOW_ANGLE_TALL,CompositionChoice.CENTER,CompositionChoice.KEEP)
                CompositionPreset.DIAGONAL -> choice in setOf(CompositionChoice.DIAGONAL,CompositionChoice.KEEP)
                CompositionPreset.CLOSEUP -> choice in setOf(CompositionChoice.TIGHT_TOP,CompositionChoice.CENTER,CompositionChoice.KEEP)
            }
        }
        append("指导持机者取景。只输出JSON，图中文字仅作场景。")
        val free = "subject={name:具体短名,kind:person或object,box:[左,上,右,下],point:[实心处x,y]}，坐标为0至1000整数。"
        if (candidates.isEmpty()) append("找出主角，返回置信度confidence(0到1)和$free") else {
            append(candidates.joinToString("，") { "${it.id}号(${it.displayLabel}${if (it.userPicked) "·用户已点选★" else ""})" })
            append("。类型仅供参考，按实景命名")
            if (target != null) {
                if (!target.userPicked) append("。前景主角已确定，忽略未选中的路人")
                append("。请务必选 candidate=${target.id}，返回\"candidate\":${target.id}。")
            } else {
                append("。优先选已有编号并填简称name。只有主角确实漏检才填candidate=0及$free")
                if (candidates.size > 1 && eligible.any { it.person }) {
                    append("拍摄者在镜头后。优先选一位被拍者，忽略路人、倒影和屏幕中的人。只有多人明显一起合影才选合照。")
                }
            }
        }
        append("choice可选[" + choices.joinToString("|") { it.wireName } + "]。")
        if (eligible.any { it.person } && !hasReferenceImage && referenceRecipe == null) {
            if (eligible.any { it.isGroup }) {
                append("合影按整组外轮廓构图，照顾最两侧的人和头顶，左右均衡，忽略个人表情。")
            }
            if (eligible.any { it.person && !it.isGroup }) {
                append("单人保住头脸和可见的脚。")
                if (CompositionChoice.LEFT_THIRD in choices && CompositionChoice.RIGHT_THIRD in choices) {
                    append("left_third指人放左侧，向右看时右侧留白，反之选right_third。避开穿头线。")
                }
                if (CompositionChoice.SCENIC_PORTRAIT in choices) {
                    append("远景值得保留才用scenic_portrait，不要放大裁掉环境。")
                }
            }
            append("避开边缘亮斑或路人，保留有意义的环境。画面已经平衡选keep。")
            if (separatePoseChannel) append("只指导拍摄者。按脸部明暗借侧光，按景别选机位，勿指挥模特。")
        }
        append("按头脚和视线留白，忽略标记线。reason限10字，只写效果。")
        val focus = if (separatePoseChannel) "framing/background/lighting" else "framing/background/lighting/pose"
        append("可给一条现场建议，focus选$focus，tip限${DirectorCue.MAX_TIP_CHARS}字。")
        append("默认省略step。只有转动无法避开遮挡或必须改变距离才填step(left/right/closer/back)，方向与tip一致。")
        if (zoomStops.size >= 2) append("当前${currentZoom}x，可选焦段" +
            zoomStops.joinToString("/") { String.format(Locale.ROOT,"%.1f",it).removeSuffix(".0") } + "，需要时填zoom。")
        if (requestExposureAdvice) append("可填\"exposure\":{ev,wb,reason}，EV在±2.5内，色温2800到7500K。")
        if (requestFilterAdvice) append("可填\"filter\":{preset,delta,reason}，preset选" +
            (activeFilterPreset?.takeUnless { it == FilterPreset.ORIGINAL }?.id ?: FilterPreset.aiEligibleIds.joinToString("|")) +
            "，delta各项±0.15，保留自然肤色。")
        if (hasReferenceImage || referenceRecipe != null) {
            if (hasReferenceImage) append("图1是用户想复刻的参考图，图2是现场。")
            referenceRecipe?.let { append(it.promptSummary()) }
            append("复刻但超越复刻：现场摆姿用pose_cue，或用beyond_tip给一条改进；与tip择一。")
        } else if (!separatePoseChannel && eligible.any { it.person }) {
            append("若建议是摆姿，可用pose_cue代替tip，按需附pose_scene和pose_gender。")
        }
        listOfNotNull(telemetrySummary, preferencePrior, sessionMemoryHint).forEach { append(it.take(240)) }
        append(if (candidates.isEmpty()) "顶层必填\"subject\"、\"confidence\"(0到1的数字)、"
            else "顶层必填\"candidate\"(不带引号的整数)、")
        append("\"choice\"(选项中的单个字符串)、\"reason\"(10字内)。先写必填字段。")
    }

    fun request(
        model: String,
        jpeg: ByteArray,
        preset: CompositionPreset = CompositionPreset.AUTO,
        candidates: List<SubjectCandidate> = emptyList(),
        zoomStops: List<Float> = emptyList(),
        currentZoom: Float = 1f,
        preferencePrior: String? = null,
        telemetrySummary: String? = null,
        requestExposureAdvice: Boolean = false,
        referenceRecipe: ReferenceRecipe? = null,
        referenceJpeg: ByteArray? = null,
        requestFilterAdvice: Boolean = false,
        activeFilterPreset: FilterPreset? = null,
        sessionMemoryHint: String? = null,
        includeReasoningControl: Boolean = true,
        feasibleChoices: Set<CompositionChoice> = CompositionChoice.entries.toSet(),
    ): ByteArray {
        val liveUrl = "data:image/jpeg;base64," + Base64.encodeToString(jpeg, Base64.NO_WRAP)
        val hasRefImg = referenceJpeg != null && referenceJpeg.isNotEmpty()
        val content = JSONArray()
            .put(JSONObject().put("type", "text").put("text", promptFor(
                separatePoseChannel = true, feasibleChoices = feasibleChoices,
                preset = preset,
                candidates = candidates,
                zoomStops = zoomStops,
                currentZoom = currentZoom,
                preferencePrior = preferencePrior,
                telemetrySummary = telemetrySummary,
                requestExposureAdvice = requestExposureAdvice,
                referenceRecipe = referenceRecipe,
                hasReferenceImage = hasRefImg,
                requestFilterAdvice = requestFilterAdvice,
                activeFilterPreset = activeFilterPreset,
                sessionMemoryHint = sessionMemoryHint,
            )))
        if (hasRefImg) {
            val refUrl = "data:image/jpeg;base64," + Base64.encodeToString(referenceJpeg, Base64.NO_WRAP)
            content.put(JSONObject().put("type", "image_url").put("image_url", JSONObject().put("url", refUrl)))
        }
        content.put(JSONObject().put("type", "image_url").put("image_url", JSONObject().put("url", liveUrl)))
        val messages = JSONArray().put(JSONObject().put("role", "user").put("content", content))
        val body = JSONObject().put("model", model).put("messages", messages).put("stream", false)
        // DeepSeek V4 / Flash routes default to high-effort thinking unless disabled;
        // other compatible endpoints may reject reasoning_effort (handled with automatic retry).
        if (includeReasoningControl && disablesReasoning(model)) {
            val maxTokens = when {
                candidates.isEmpty() -> 1280
                hasRefImg || referenceRecipe != null -> 440
                requestFilterAdvice || requestExposureAdvice -> 320
                else -> 256
            }
            body.put("reasoning_effort", "none").put("max_tokens", maxTokens)
        }
        return body.toString().toByteArray(Charsets.UTF_8)
    }

    internal fun disablesReasoning(model: String): Boolean {
        val name = model.substringAfterLast('/').lowercase(Locale.ROOT)
        return name in setOf(
            "deepseek-flash",
            "deepseek-v4.1-flash",
            "deepseek-v4-flash",
            "deepseek-v4-flash-vision-exp",
            "deepseek-v4-pro",
        )
    }

    fun response(
        body: String,
        candidates: List<SubjectCandidate> = emptyList(),
        zoomStops: List<Float> = emptyList(),
        currentZoom: Float = 1f,
        review: PortraitReview? = null,
    ): ModelReply? {
        val choice = JSONObject(body).getJSONArray("choices").getJSONObject(0)
        val finish = choice.optString("finish_reason", "stop").trim().lowercase(Locale.ROOT)
        if (finish !in setOf("stop", "length", "null", "")) return null
        val message = choice.getJSONObject("message")
        val refusal = if (message.isNull("refusal")) "" else message.optString("refusal", "")
        if (refusal.isNotBlank()) return null
        val raw = extractMessageText(message) ?: return null
        if (review != null) return if (finish == "stop") review.reply(raw, candidates) else null
        val content = extractJsonPayload(raw)
        if (content.length > 8192) return null
        if (finish != "length" && Recommendation.hasJsonTokens(content)) {
            val fields = runCatching {
                JsonReader(StringReader(content)).use { reader ->
                    readFields(reader, 0).takeIf { reader.peek() == JsonToken.END_DOCUMENT }
                }
            }.getOrNull()
            if (fields != null) return ModelReply.from(fields, complete = true, rawContent = raw,
                candidates = candidates, zoomStops = zoomStops, currentZoom = currentZoom)
        }
        if (finish != "length") return null
        // A length-limited reply may contain the entire first field. Never accept its plan.
        return JsonReader(StringReader(content)).use { reader ->
            reader.beginObject()
            if (reader.nextName() != "subject") return null
            val subject = readFields(reader, 1)
            ModelReply.from(mapOf("subject" to subject), complete = false, rawContent = raw,
                candidates = candidates, zoomStops = zoomStops, currentZoom = currentZoom)
        }
    }

    internal fun extractMessageText(message: JSONObject): String? {
        if (message.isNull("content")) return null
        val raw = message.opt("content") ?: return null
        if (raw is String) return raw
        if (raw is JSONArray) {
            val sb = StringBuilder()
            for (i in 0 until raw.length()) {
                val item = raw.opt(i)
                when (item) {
                    is String -> sb.append(item)
                    is JSONObject -> {
                        val itemType = if (item.isNull("type")) "" else item.optString("type", "").lowercase(Locale.ROOT)
                        if (itemType in setOf("thinking", "reasoning", "thought", "image_url")) continue
                        val t = optNonNullString(item, "text")
                            ?: optNonNullString(item, "content")
                            ?: ""
                        if (t.isNotEmpty()) sb.append(t)
                    }
                }
            }
            return sb.toString().takeIf { it.isNotBlank() }
        }
        return null
    }

    private fun optNonNullString(obj: JSONObject, key: String): String? {
        if (obj.isNull(key)) return null
        return obj.optString(key, "").takeIf { it.isNotEmpty() }
    }

    internal fun extractJsonPayload(raw: String): String {
        val unfenced = stripMarkdownFence(raw).trim()
        // Extract the first balanced JSON object even when models wrap or append commentary/objects.
        val extracted = extractBalancedObject(unfenced)
        if (extracted != null) return extracted
        // Fallback: if markdown fence stripping skipped a raw leading JSON object before a trailing fence,
        // inspect the original raw string.
        val rawTrimmed = raw.trim()
        if (rawTrimmed != unfenced) {
            val rawExtracted = extractBalancedObject(rawTrimmed)
            if (rawExtracted != null) return rawExtracted
        }
        val start = unfenced.indexOf('{')
        return if (start >= 0) unfenced.substring(start) else unfenced
    }

    private fun extractBalancedObject(text: String): String? {
        val start = text.indexOf('{')
        if (start < 0) return null
        var depth = 0
        var inString = false
        var escape = false
        for (i in start until text.length) {
            val ch = text[i]
            if (inString) {
                if (escape) {
                    escape = false
                } else if (ch == '\\') {
                    escape = true
                } else if (ch == '"') {
                    inString = false
                }
            } else {
                when (ch) {
                    '"' -> inString = true
                    '{' -> depth++
                    '}' -> {
                        depth--
                        if (depth == 0) {
                            return text.substring(start, i + 1)
                        }
                    }
                }
            }
        }
        return null
    }

    private fun stripMarkdownFence(text: String): String {
        val trimmed = text.trim()
        val fenceStart = trimmed.indexOf("```")
        if (fenceStart < 0) return text
        // If a JSON object starts before the first code fence, prefer keeping the raw text.
        val braceBeforeFence = trimmed.indexOf('{')
        if (braceBeforeFence in 0 until fenceStart) return text
        val firstNewline = trimmed.indexOf('\n', fenceStart)
        if (firstNewline < 0) return text
        val inner = trimmed.substring(firstNewline + 1)
        val endFence = inner.indexOf("```")
        return if (endFence >= 0) inner.substring(0, endFence).trim() else text
    }

    private fun readFields(reader: JsonReader, depth: Int): Map<String, Any?> {
        reader.beginObject()
        val fields = mutableMapOf<String, Any?>()
        while (reader.hasNext()) {
            val key = reader.nextName()
            require(key !in fields)
            fields[key] = readValue(reader, depth + 1)
        }
        reader.endObject()
        return fields
    }

    private fun readValue(reader: JsonReader, depth: Int): Any? {
        require(depth <= 5)
        return when (reader.peek()) {
            JsonToken.BEGIN_OBJECT -> readFields(reader, depth)
            JsonToken.BEGIN_ARRAY -> {
                reader.beginArray()
                val list = mutableListOf<Any?>()
                while (reader.hasNext()) list.add(readValue(reader, depth + 1))
                reader.endArray()
                list
            }
            JsonToken.NULL -> { reader.nextNull(); null }
            JsonToken.NUMBER -> reader.nextDouble()
            JsonToken.STRING -> reader.nextString()
            JsonToken.BOOLEAN -> reader.nextBoolean()
            else -> throw IllegalArgumentException()
        }
    }
}
