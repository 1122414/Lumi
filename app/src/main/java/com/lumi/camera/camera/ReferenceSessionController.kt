package com.lumi.camera.camera

import android.content.Context
import android.net.Uri
import android.os.CancellationSignal
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import com.lumi.camera.BuildConfig
import com.lumi.camera.shotplan.AiExposureSuggestion
import com.lumi.camera.shotplan.ModelConfig
import com.lumi.camera.shotplan.ModelFailure
import com.lumi.camera.shotplan.RecommendationRequests
import com.lumi.camera.shotplan.ReferenceImageLoader
import com.lumi.camera.shotplan.ReferenceRecipe
import com.lumi.camera.shotplan.RequestToken
import com.lumi.camera.shotplan.VisionChat
import com.lumi.camera.vision.CaptureAxes
import com.lumi.camera.ui.ReferenceUiState
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.Executor
import java.util.concurrent.Future
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit

internal class ReferenceSessionController(
    private val context: Context,
    private val mainExecutor: Executor,
    private val networkExecutor: Executor,
    initialConfig: ModelConfig,
    private val onReferenceChanged: () -> Unit,
    private val onStateChanged: (ReferenceUiState) -> Unit,
    private val onMessage: (String) -> Unit,
    private val onRecipeExposure: (AiExposureSuggestion) -> Unit,
) {
    private val requests = RecommendationRequests(initialConfig)
    private val handler = Handler(Looper.getMainLooper())
    private val io = ReferenceDecodeQueue()
    private var signal: CancellationSignal? = null
    private var activeCall: VisionChat? = null
    private var sourceBitmap: android.graphics.Bitmap? = null
    private var selected: Uri? = null
    private var viewportRatio = 3f / 4f
    private var analysisJpeg: ByteArray? = null
    var compareJpeg: ByteArray? = null
        private set
    private var state = ReferenceUiState()
        set(value) { field = value; onStateChanged(value) }
    val currentRecipe: ReferenceRecipe? get() = state.recipe

    private val timeout = Runnable {
        cancel()
        state = state.copy(analyzing = false, errorMessage = "参考图读取或拆解超时，请重试。")
        onMessage("参考图读取或拆解超时，请重试。")
    }

    private fun cancel() {
        requests.cancel()
        handler.removeCallbacks(timeout)
        io.cancel()
        signal?.let { previous -> networkExecutor.execute(previous::cancel) }
        signal = null
        activeCall?.cancel()
        activeCall = null
    }

    private fun begin(): RequestToken {
        cancel()
        val token = requests.begin(SystemClock.elapsedRealtimeNanos(), timeoutNs = TimeUnit.SECONDS.toNanos(20))
        handler.postDelayed(timeout, 20_000)
        return token
    }

    private fun current(token: RequestToken): Boolean {
        if (requests.active != token) return false
        if (requests.acceptsSnapshot(token, token.startedNs, SystemClock.elapsedRealtimeNanos())) return true
        timeout.run()
        return false
    }

    private var axes = CaptureAxes()

    fun setViewport(previewRatio: Float, nextAxes: CaptureAxes) {
        if (axes != nextAxes) {
            axes = nextAxes
            state = state.copy(axes = axes)
        }
        val ratio = ReferenceImageLoader.captureRatio(previewRatio, axes)
        if (kotlin.math.abs(viewportRatio - ratio) < 0.001f) return
        viewportRatio = ratio
        selected?.let { loadImage(it, state.overlayEnabled) }
    }

    fun useConfig(config: ModelConfig) {
        requests.useConfig(config)
        if (selected == null) return
        val jpeg = analysisJpeg
        if (jpeg == null) {
            selected?.let { loadImage(it) }
        } else {
            cancel()
            state = state.copy(analyzing = false, recipe = null, errorMessage = null)
            if (configured()) retryAnalysis()
        }
    }

    private fun configured() = requests.config.validationError(BuildConfig.DEBUG) == null

    fun loadImage(uri: Uri, overlay: Boolean = false) {
        requests.referenceChanged()
        onReferenceChanged()
        val token = begin()
        val cancellation = CancellationSignal()
        signal = cancellation
        if (selected != uri) sourceBitmap = null
        val cached = sourceBitmap
        selected = uri
        val ratio = viewportRatio
        val alpha = state.overlayAlpha
        analysisJpeg = null
        compareJpeg = null
        state = ReferenceUiState(analyzing = true, axes = axes, overlayEnabled = overlay, overlayAlpha = alpha)
        io.submit {
            val loaded = runCatching { ReferenceImageLoader.load(context, uri, ratio, cancellation, cached) }.getOrNull()
            mainExecutor.execute {
                if (!current(token)) {
                    // A cached source can also be the displayed bitmap. Compose owns its lifetime.
                    return@execute
                }
                signal = null
                if (loaded == null) {
                    cancel()
                    state = ReferenceUiState(errorMessage = "无法读取参考图，请换一张图片重试。")
                    onMessage("无法读取参考图，请换一张图片。")
                    return@execute
                }
                sourceBitmap = loaded.sourceBitmap
                analysisJpeg = loaded.analysisJpeg
                compareJpeg = loaded.compactCompareJpeg
                state = ReferenceUiState(axes = axes, previewBitmap = loaded.displayBitmap, overlayEnabled = overlay,
                    overlayAlpha = alpha, analyzing = configured())
                if (configured()) analyzeRecipe(token, loaded.analysisJpeg) else cancel()
                onMessage("参考图已载入，轻点缩略图可开叠图")
            }
        }
    }

    fun retryAnalysis() {
        val jpeg = analysisJpeg ?: return
        if (!configured()) {
            onMessage("请先配置视觉模型后再拆解处方。")
            return
        }
        val token = begin()
        state = state.copy(analyzing = true, errorMessage = null)
        analyzeRecipe(token, jpeg)
    }

    private fun analyzeRecipe(token: RequestToken, jpeg: ByteArray) {
        val task = VisionChat(token.config, token.deadlineNs)
        activeCall = task
        networkExecutor.execute {
            val result = runCatching { task.analyzeReference(jpeg) }
            mainExecutor.execute reply@{
                if (!current(token) || activeCall !== task) return@reply
                activeCall = null
                cancel()
                result.onSuccess { recipe ->
                    state = state.copy(analyzing = false, recipe = recipe, errorMessage = null)
                    recipe.targetExposure?.let(onRecipeExposure)
                    onMessage("参考处方已就绪：${recipe.shotType} · 点推荐构图获取复刻与超越建议")
                }.onFailure { err ->
                    val notice = (err as? ModelFailure)?.notice ?: "参考图拆解失败，仍可使用半透明叠图和实时推荐。"
                    state = state.copy(analyzing = false, errorMessage = notice)
                }
            }
        }
    }

    fun toggleOverlay() {
        if (!state.hasReference) return
        state = state.copy(overlayEnabled = !state.overlayEnabled)
        onMessage(if (state.overlayEnabled) "已开启参考图半透明叠图" else "已关闭参考图叠图")
    }

    fun setOverlayAlpha(alpha: Float) {
        if (state.hasReference) state = state.copy(overlayAlpha = alpha.coerceIn(0.15f, 0.45f))
    }

    fun clear() {
        cancel()
        requests.referenceChanged()
        onReferenceChanged()
        selected = null
        sourceBitmap = null
        analysisJpeg = null
        compareJpeg = null
        state = ReferenceUiState()
        onMessage("已清除参考图")
    }

    fun dispose() {
        cancel()
        io.close()
    }
}


// A second worker lets a new selection start while a slow provider unwinds interruption.
// Only the newest waiting selection is kept. All submission/cancellation calls are on the UI thread.
internal class ReferenceDecodeQueue {
    private val executor = ThreadPoolExecutor(2, 2, 10, TimeUnit.SECONDS, ArrayBlockingQueue(1),
        { task -> Thread(task, "LumiReferenceIO") }).apply { allowCoreThreadTimeOut(true) }
    private var active: Future<*>? = null

    fun submit(decode: () -> Unit) {
        cancel()
        active = executor.submit(decode)
    }

    fun cancel() {
        active?.cancel(true)
        active = null
        executor.purge()
    }

    fun close() {
        cancel()
        executor.shutdownNow()
    }
}
