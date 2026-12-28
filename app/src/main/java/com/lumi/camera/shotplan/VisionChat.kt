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
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.coroutines.resume
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.Executor
import com.lumi.camera.network.HttpCancellation
import java.io.IOException
import java.net.URL
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.TimeUnit

internal class VisionChat(
    private val config: ModelConfig,
    private val deadlineNs: Long,
    private val clockNs: () -> Long = SystemClock::elapsedRealtimeNanos,
    private val open: (URL) -> HttpURLConnection = { url ->
        (if (url.protocol == "http") url.openConnection(Proxy.NO_PROXY) else url.openConnection()) as HttpURLConnection
    },
) {
    companion object {
        private val deadlines = ScheduledThreadPoolExecutor(1) { task ->
            Thread(task, "Lumi-model-deadline").apply { isDaemon = true }
        }.apply { removeOnCancelPolicy = true }

        const val TIMEOUT_NOTICE = "云端响应超时，已保持端侧构图或可重试。"

        /**
         * Pre-warms DNS + TCP/TLS connection to the configured endpoint when the camera resumes,
         * shaving 200-400ms off the first AI composition request.
         */
        fun warmup(config: ModelConfig, executor: Executor) {
            val url = chatEndpoint(config.address, BuildConfig.DEBUG) ?: return
            runCatching {
                executor.execute {
                    var conn: HttpURLConnection? = null
                    try {
                        conn = (if (url.protocol == "http") url.openConnection(Proxy.NO_PROXY) else url.openConnection()) as HttpURLConnection
                        conn.apply {
                            requestMethod = "HEAD"
                            connectTimeout = 2_000
                            readTimeout = 2_000
                            useCaches = false
                            instanceFollowRedirects = false
                        }
                        conn.connect()
                    } catch (_: Throwable) {
                        // Best-effort warmup only.
                    } finally {
                        runCatching { conn?.disconnect() }
                    }
                }
            }
        }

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

    private val cancellation = HttpCancellation()

    fun cancel() = cancellation.cancel()

    /** The caller's coroutine owns the HTTP call, including time spent in the worker queue. */
    suspend fun <T> executeCancellable(worker: Executor, action: () -> T): Result<T> {
        val budget = (deadlineNs - clockNs()).coerceAtLeast(0)
        return withTimeoutOrNull((budget + 999_999L) / 1_000_000L) {
            suspendCancellableCoroutine { pending ->
                pending.invokeOnCancellation { cancel() }
                try {
                    worker.execute {
                        if (pending.isActive) pending.resume(runCatching { remainingMs(); action() })
                    }
                } catch (e: RejectedExecutionException) {
                    pending.resume(Result.failure(e))
                }
            }
        } ?: Result.failure(IOException("云端请求已超时，请重试"))
    }

    fun remainingMs(): Int {
        val remaining = deadlineNs - clockNs()
        if (cancellation.isCancelled || remaining <= 0) throw ModelFailure(ConnectionResult.UNREACHABLE, TIMEOUT_NOTICE)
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
        feasibleChoices: Set<CompositionChoice> = CompositionChoice.entries.toSet(),
        review: PortraitReview? = null,
    ): ModelReply {
        remainingMs()
        if (review != null) {
            val body = postJson(review.request(config.model, jpeg))
            return try { ChatProtocol.response(body, candidates, review = review) } catch (_: Exception) { null }
                ?: throw ModelFailure(ConnectionResult.FORMAT, "未能确认人物朝向，继续使用当前构图。")
        }
        val payload = ChatProtocol.request(
            config.model, jpeg, preset, candidates, zoomStops, currentZoom,
            preferencePrior, telemetrySummary, requestExposureAdvice, referenceRecipe, referenceJpeg,
            requestFilterAdvice, activeFilterPreset, sessionMemoryHint,
            includeReasoningControl = true, feasibleChoices = feasibleChoices,
        )
        val body = postJsonWithReasoningFallback(payload) {
            ChatProtocol.request(
                config.model, jpeg, preset, candidates, zoomStops, currentZoom,
                preferencePrior, telemetrySummary, requestExposureAdvice, referenceRecipe, referenceJpeg,
                requestFilterAdvice, activeFilterPreset, sessionMemoryHint,
                includeReasoningControl = false, feasibleChoices = feasibleChoices,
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

    fun suggestPoses(
        jpeg: ByteArray,
        group: PoseSubjectGroup,
        isFrontCamera: Boolean,
        avoidCues: List<String> = emptyList(),
    ): AiPosePlan {
        remainingMs()
        val payload = PoseDirectorProtocol.request(
            config.model, jpeg, group, isFrontCamera, avoidCues, includeReasoningControl = true,
        )
        val body = postJsonWithReasoningFallback(payload) {
            PoseDirectorProtocol.request(
                config.model, jpeg, group, isFrontCamera, avoidCues, includeReasoningControl = false,
            )
        }
        return try { PoseDirectorProtocol.response(body, group) } catch (_: Exception) { null }
            ?: throw ModelFailure(ConnectionResult.FORMAT, "未能解析现场摆姿建议，已保留离线摆姿参考。", rawReply = body.take(1500))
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

    internal fun postJson(payload: ByteArray): String {
        val url = checkNotNull(chatEndpoint(config.address, BuildConfig.DEBUG))
        remainingMs()
        val conn = open(url)
        val timeout = deadlines.schedule(::cancel, (deadlineNs - clockNs()).coerceAtLeast(0), TimeUnit.NANOSECONDS)
        var keepAlive = false
        try {
            cancellation.attach(conn)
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
            conn.outputStream.use { remainingMs(); it.write(payload) }
            conn.readTimeout = remainingMs()
            val code = conn.responseCode
            if (code !in 200..299) {
                val errBody = try {
                    conn.errorStream?.use { stream ->
                        val out = ByteArrayOutputStream()
                        val buf = ByteArray(1024)
                        while (out.size() < 8192) {
                            conn.readTimeout = remainingMs()
                            val n = stream.read(buf)
                            if (n < 0) break
                            if (n == 0) continue
                            out.write(buf, 0, n.coerceAtMost(8192 - out.size()))
                        }
                        out.toString("UTF-8")
                    }
                } catch (_: IOException) { null }
                remainingMs()
                val (kind, notice) = classifyHttpError(code, errBody, config.model)
                throw ModelFailure(kind, config.safeText(notice), code, rawReply = errBody)
            }
            val body = conn.inputStream.use { input ->
                val out = ByteArrayOutputStream()
                val buf = ByteArray(4096)
                while (true) {
                    conn.readTimeout = remainingMs()
                    val n = input.read(buf)
                    if (n < 0) break
                    if (out.size() + n > 65_536) throw ModelFailure(ConnectionResult.FORMAT, "推荐返回内容过大。")
                    out.write(buf, 0, n)
                }
                out.toString("UTF-8")
            }
            // Fully reading and closing inputStream lets Android's HttpURLConnection pool reuse the TLS socket.
            remainingMs()
            keepAlive = true
            return body
        } catch (e: IOException) {
            remainingMs()
            throw e
        } finally {
            timeout.cancel(false)
            cancellation.detach(conn)
            if (!keepAlive) conn.disconnect()
        }
    }
}
