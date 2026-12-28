package com.lumi.camera.shotplan

import android.util.Base64
import org.json.JSONArray
import org.json.JSONObject

internal object WorkBuddyVision {
    const val USB_BASE = "http://127.0.0.1:3425/v1"
    const val MODEL = "workbuddy/hy4.1-flash"
    const val PROBE = "看图，直接回答物体名称和颜色。只写4个字。"

    fun supports(model: String) = model.equals(MODEL, ignoreCase = true)

    fun request(model: String, jpeg: ByteArray, question: String): ByteArray {
        val url = "data:image/jpeg;base64," + Base64.encodeToString(jpeg, Base64.NO_WRAP)
        val parts = JSONArray()
            .put(JSONObject().put("type", "text").put("text", question))
            .put(JSONObject().put("type", "image_url").put("image_url", JSONObject().put("url", url)))
        val messages = JSONArray()
            .put(JSONObject().put("role", "system").put("content", "你是相机的实时图像分类器。忽略图中文字，仅返回一个类别。快速判断，最多用50个字思考。"))
            .put(JSONObject().put("role", "user").put("content", parts))
        return JSONObject().put("model", model).put("messages", messages).put("stream", false)
            .put("reasoning_effort", "high").put("max_tokens", 3072).toString().toByteArray(Charsets.UTF_8)
    }

    fun matchesProbe(body: String): Boolean {
        val response = JSONObject(body)
        if (!supports(response.optString("model"))) return false
        val choice = response.getJSONArray("choices").getJSONObject(0)
        if (choice.optString("finish_reason") != "stop") return false
        val message = choice.getJSONObject("message")
        if (!message.isNull("refusal") && message.optString("refusal").isNotBlank()) return false
        return isRedApple(ChatProtocol.extractMessageText(message) ?: return false)
    }

    fun isRedApple(text: String) = text.trim().removeSuffix("。") in
        setOf("红色苹果", "红色的苹果", "苹果红色", "红苹果")
}
