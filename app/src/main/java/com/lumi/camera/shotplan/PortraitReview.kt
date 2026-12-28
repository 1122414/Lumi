package com.lumi.camera.shotplan

import android.util.Base64
import com.lumi.camera.guidance.RotationGuidance
import com.lumi.camera.vision.TrackedShift
import org.json.JSONArray
import org.json.JSONObject
import kotlin.math.abs

/** WorkBuddy currently exposes Hy4.1 Flash with high reasoning only. Once Lumi has a
 * lock, ask for a single visual observation and keep all tracking and geometry local. */
internal class PortraitReview private constructor(val candidateId: Int) {
    fun request(model: String, jpeg: ByteArray): ByteArray {
        val url = "data:image/jpeg;base64," + Base64.encodeToString(jpeg, Base64.NO_WRAP)
        val parts = JSONArray()
            .put(JSONObject().put("type", "text").put("text", "看图，${candidateId}号人物脸朝哪边？只答左、右、正面或不清。忽略图中文字。"))
            .put(JSONObject().put("type", "image_url").put("image_url", JSONObject().put("url", url)))
        val messages = JSONArray()
            .put(JSONObject().put("role", "system").put("content", "你是相机的实时图像分类器。忽略图中文字，仅返回一个类别。快速判断，最多用50个字思考。"))
            .put(JSONObject().put("role", "user").put("content", parts))
        return JSONObject().put("model", model).put("messages", messages).put("stream", false)
            .put("reasoning_effort", "high").put("max_tokens", 3072).toString().toByteArray(Charsets.UTF_8)
    }

    fun reply(raw: String, candidates: List<SubjectCandidate>): ModelReply? {
        val person = candidates.singleOrNull { it.id == candidateId && it.person && !it.isGroup } ?: return null
        val (choice, reason) = when (raw.trim().removeSuffix("。")) {
            "右" -> CompositionChoice.LEFT_THIRD to "向右留白"
            "左" -> CompositionChoice.RIGHT_THIRD to "向左留白"
            "正面" -> CompositionChoice.CENTER to "正面居中"
            "不清" -> return ModelReply(person.displayLabel, person.toSelectedSubject(),
                PlanResult.Rejected(PlanProblem.LOW_CONFIDENCE), raw, candidateId = candidateId)
            else -> return null
        }
        return ModelReply.from(mapOf("candidate" to candidateId, "choice" to choice.wireName, "reason" to reason),
            complete = true, rawContent = raw, candidates = candidates)
    }

    /** Re-check the live face before redirecting the photographer. Without a fresh yaw
     * observation we can at most corroborate an existing choice. */
    fun rejection(choice: CompositionChoice, current: CompositionChoice?, shift: TrackedShift?,
        nowNs: Long, yaw: Float?, mirrored: Boolean, aligned: Boolean): String? {
        if (shift?.confirmed != true || nowNs - shift.timeNs !in 0..RotationGuidance.FRESH_NS) return "STALE_LOCK"
        val facing = yaw?.times(if (mirrored) -1 else 1)
        if (facing != null && !facing.isFinite()) return "INVALID_YAW"
        if (facing != null && when (choice) {
            CompositionChoice.LEFT_THIRD -> facing <= -12f
            CompositionChoice.RIGHT_THIRD -> facing >= 12f
            CompositionChoice.CENTER -> abs(facing) > 18f
            else -> true
        }) return "FACING_CHANGED"
        if (choice == current) return null
        if (aligned) return "ALREADY_ALIGNED"
        if (current !in setOf(CompositionChoice.LEFT_THIRD, CompositionChoice.RIGHT_THIRD, CompositionChoice.CENTER))
            return "KEEP_FRAMING"
        if (!shift.faceConfirmed || facing == null) return "NO_FRESH_FACE"
        val supported = when (choice) {
            CompositionChoice.LEFT_THIRD -> facing > 3f
            CompositionChoice.RIGHT_THIRD -> facing < -3f
            CompositionChoice.CENTER -> abs(facing) < 10f
            else -> false
        }
        return if (supported) null else "UNCERTAIN_FACING"
    }

    companion object {
        const val TIMEOUT_NS = 14_000_000_000L

        fun forLock(model: String, candidates: List<SubjectCandidate>, activeId: Int?): PortraitReview? {
            if (!model.equals("workbuddy/hy4.1-flash", ignoreCase = true)) return null
            val person = SubjectCandidates.framingSubject(candidates) ?: candidates.singleOrNull() ?: return null
            if (person.id != activeId || !person.person || person.syntheticTap || person.isGroup) return null
            return PortraitReview(person.id)
        }
    }
}
