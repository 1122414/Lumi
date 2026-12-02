package com.lumi.camera.shotplan

import android.os.SystemClock
import com.lumi.camera.BuildConfig
import com.lumi.camera.filter.FilterPreset
import com.lumi.camera.observability.LumiCrashGuard
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.net.HttpURLConnection
import java.net.Proxy
import java.util.Locale
import java.util.concurrent.Executor
import java.util.concurrent.atomic.AtomicReference

internal class VisionChat(private val config: ModelConfig, private val deadlineNs: Long) {
    companion object {
        const val TIMEOUT_NOTICE = "推荐超时（20 秒），可以重新推荐。"

        private val jsonErrorFieldRegex = Regex(""""(?:message|detail)"\s*:\s*"((?:[^"\\]|\\.)+)"""")

        internal fun extractErrorMessage(errorBody: String?): String? {
            if (errorBody.isNullOrBlank()) return null
            val trimmed = errorBody.trim()
            val extracted = runCatching {
                val root = JSONObject(trimmed)
                val errObj = root.optJSONObject("error")
                optNonNull(errObj, "message")
                    ?: optNonNull(root, "message")
                    ?: optNonNull(root, "detail")
            }.getOrNull()
                ?: jsonErrorFieldRegex.find(trimmed)?.groupValues?.getOrNull(1)
                    ?.replace("\\\"", "\"")?.replace("\\n", " ")
                ?: trimmed.lineSequence().firstOrNull()?.take(180)
            return extracted?.trim()?.takeIf { it.isNotEmpty() }?.let {
                LumiCrashGuard.sanitize(it).take(160)
            }
        }

        private fun optNonNull(obj: JSONObject?, key: String): String? {
            if (obj == null || obj.isNull(key)) return null
            return obj.optString(key, "").takeIf { it.isNotBlank() }
        }

        internal fun isUnsupportedReasoningParam(code: Int, detail: String?): Boolean {
            if (code !in setOf(400, 422) || detail.isNullOrBlank()) return false
            val low = detail.lowercase(Locale.ROOT)
            return "reasoning_effort" in low ||
                (("unknown" in low || "unrecognized" in low || "extra" in low) && "reasoning" in low)
        }

        internal fun classifyHttpError(code: Int, errorBody: String?, modelName: String = ""): Pair<ConnectionResult, String> {
            val detail = extractErrorMessage(errorBody)
            val low = detail?.lowercase(Locale.ROOT).orEmpty()
            val modelLow = modelName.lowercase(Locale.ROOT)
            val mentionsNoVision = ("image_url" in low && ("unknown variant" in low || "unsupported" in low || "not support" in low || "invalid" !in low && "too large" !in low && "parse" !in low && "download" !in low && "fetch" !in low)) ||
                "does not support image" in low ||
                ("vision" in low && ("not support" in low || "unsupported" in low || "unable" in low)) ||
                ("multimodal" in low && ("not support" in low || "unsupported" in low)) ||
                ("unknown variant" in low && ("image" in low || "content" in low)) ||
                ("expected a string" in low && "content" in low) ||
                (("deepseek-chat" in modelLow || "deepseek-reasoner" in modelLow || "deepseek-r1" in modelLow || "deepseek-v3" in modelLow) && code == 400)
            if (mentionsNoVision) {
                return ConnectionResult.FORMAT to
                    "当前模型不支持图片识别（如 DeepSeek 文本模型），请换用视觉模型（如 Gemini / Qwen-VL / GPT-4o / 豆包视觉）。"
            }
            val modelMissing = "model_not_found" in low || ("model" in low && ("does not exist" in low || "not found" in low))
            if (modelMissing || (code == 404 && modelName.isNotBlank() && ("model" in low || low.isBlank()))) {
                return ConnectionResult.FORMAT to "未找到模型「$modelName」（HTTP $code），请检查模型名拼写。"
            }
            if (code == 404) {
                return ConnectionResult.SERVICE to "接口地址未找到（HTTP 404），请检查接口地址与模型名配置。"
            }
            if (code == 429 || "insufficient_quota" in low || ("balance" in low && "insufficient" in low)) {
                return ConnectionResult.SERVICE to "接口额度不足或请求过于频繁（HTTP $code），请稍后再试。"
            }
            val kind = ConnectionResult.httpFailure(code)
            val notice = if (!detail.isNullOrBlank() && code in setOf(400, 401, 403, 422)) {
                "服务返回 HTTP $code：${detail.take(80)}"
            } else {
                "推荐服务返回 HTTP $code，可以重新推荐。"
            }
            return kind to notice
        }
    }

    private val connection = AtomicReference<HttpURLConnection?>()
    @Volatile private var cancelled = false

    fun cancel(worker: Executor) {
        cancelled = true
        connection.getAndSet(null)?.let { conn ->
            runCatching { worker.execute(conn::disconnect) }
                .onFailure { runCatching { conn.disconnect() } }
        }
    }

    fun remainingMs(): Int {
        val remaining = deadlineNs - SystemClock.elapsedRealtimeNanos()
        if (cancelled || remaining <= 0) throw ModelFailure(ConnectionResult.UNREACHABLE, TIMEOUT_NOTICE)
        return ((remaining + 999_999L) / 1_000_000L).toInt()
    }

    fun send(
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
    ): ModelReply {
        remainingMs()
        val payload = ChatProtocol.request(
            config.model, jpeg, preset, candidates, zoomStops, currentZoom,
            preferencePrior, telemetrySummary, requestExposureAdvice, referenceRecipe, referenceJpeg,
            requestFilterAdvice, activeFilterPreset, sessionMemoryHint,
            includeReasoningControl = true,
        )
        val body = postJsonWithReasoningFallback(payload) {
            ChatProtocol.request(
                config.model, jpeg, preset, candidates, zoomStops, currentZoom,
                preferencePrior, telemetrySummary, requestExposureAdvice, referenceRecipe, referenceJpeg,
                requestFilterAdvice, activeFilterPreset, sessionMemoryHint,
                includeReasoningControl = false,
            )
        }
        return try { ChatProtocol.response(body, candidates, zoomStops, currentZoom) } catch (_: Exception) { null }
            ?: throw ModelFailure(ConnectionResult.FORMAT, "模型返回格式暂无法识别，请重试或换用视觉模型。", rawReply = body.take(1500))
    }

    fun analyzeReference(referenceJpeg: ByteArray): ReferenceRecipe {
        remainingMs()
        val payload = ReferenceRecipeProtocol.request(config.model, referenceJpeg, includeReasoningControl = true)
        val body = postJsonWithReasoningFallback(payload) {
            ReferenceRecipeProtocol.request(config.model, referenceJpeg, includeReasoningControl = false)
        }
        return try { ReferenceRecipeProtocol.response(body) } catch (_: Exception) { null }
            ?: throw ModelFailure(ConnectionResult.FORMAT, "参考图未能解析出拍摄处方，可直接用半透明叠图参考。", rawReply = body.take(1500))
    }

    fun critiquePhoto(photoJpeg: ByteArray): PhotoCritique {
        remainingMs()
        val payload = PhotoCritiqueProtocol.request(config.model, photoJpeg, includeReasoningControl = true)
        val body = postJsonWithReasoningFallback(payload) {
            PhotoCritiqueProtocol.request(config.model, photoJpeg, includeReasoningControl = false)
        }
        return try { PhotoCritiqueProtocol.response(body) } catch (_: Exception) { null }
            ?: throw ModelFailure(ConnectionResult.FORMAT, "未能解析 AI 点评内容，请稍后重试。", rawReply = body.take(1500))
    }

    private fun postJsonWithReasoningFallback(
        initialPayload: ByteArray,
        retryWithoutReasoning: () -> ByteArray,
    ): String {
        return try {
            postJson(initialPayload)
        } catch (e: ModelFailure) {
            val code = e.httpCode
            if (code != null && ChatProtocol.disablesReasoning(config.model) &&
                isUnsupportedReasoningParam(code, e.rawReply)
            ) {
                postJson(retryWithoutReasoning())
            } else {
                throw e
            }
        }
    }

    private fun postJson(payload: ByteArray): String {
        val url = checkNotNull(chatEndpoint(config.address, BuildConfig.DEBUG))
        val conn = (if (url.protocol == "http") url.openConnection(Proxy.NO_PROXY) else url.openConnection()) as HttpURLConnection
        connection.set(conn)
        var keepAlive = false
        try {
            conn.connectTimeout = remainingMs()
            conn.readTimeout = remainingMs()
            conn.requestMethod = "POST"
            conn.doOutput = true
            conn.instanceFollowRedirects = false
            conn.useCaches = false
            conn.setRequestProperty("Content-Type", "application/json; charset=utf-8")
            conn.setRequestProperty("Connection", "keep-alive")
            conn.setRequestProperty("X-Lumi-Client", "android/${BuildConfig.VERSION_NAME}")
            if (config.apiKey.isNotBlank()) {
                conn.setRequestProperty("Authorization", "Bearer " + config.apiKey)
            }
            conn.setFixedLengthStreamingMode(payload.size)
            conn.outputStream.use { it.write(payload) }
            conn.readTimeout = remainingMs()
            val code = conn.responseCode
            if (code !in 200..299) {
                val errBody = runCatching {
                    conn.errorStream?.use { stream ->
                        val out = ByteArrayOutputStream()
                        val buf = ByteArray(1024)
                        while (out.size() < 8192) {
                            val n = stream.read(buf)
                            if (n < 0) break
                            if (n == 0) continue
                            out.write(buf, 0, n.coerceAtMost(8192 - out.size()))
                        }
                        out.toString("UTF-8")
                    }
                }.getOrNull()
                val (kind, notice) = classifyHttpError(code, errBody, config.model)
                throw ModelFailure(kind, config.safeText(notice), code, rawReply = errBody)
            }
            val body = conn.inputStream.use { input ->
                val out = ByteArrayOutputStream()
                val buf = ByteArray(4096)
                while (true) {
                    remainingMs()
                    val n = input.read(buf)
                    if (n < 0) break
                    if (out.size() + n > 65_536) throw ModelFailure(ConnectionResult.FORMAT, "推荐返回内容过大。")
                    out.write(buf, 0, n)
                }
                out.toString("UTF-8")
            }
            // Fully reading and closing inputStream lets Android's HttpURLConnection pool reuse the TLS socket.
            keepAlive = !cancelled
            return body
        } finally {
            connection.compareAndSet(conn, null)
            if (!keepAlive) conn.disconnect()
        }
    }
}
