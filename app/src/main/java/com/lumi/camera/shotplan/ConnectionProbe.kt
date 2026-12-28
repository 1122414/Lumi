package com.lumi.camera.shotplan

import android.content.res.Resources
import android.os.SystemClock
import com.lumi.camera.R
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.asExecutor
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.coroutines.resume

internal data class ProbeResult(
    val result: ConnectionResult,
    val httpCode: Int?,
    val elapsedMs: Long,
    val detail: String? = null,
) {
    val text get() = if (!detail.isNullOrBlank() && result != ConnectionResult.SUCCESS) {
        "$detail · ${elapsedMs} ms"
    } else {
        result.label + (httpCode?.let { "（HTTP $it）" } ?: "") + " · ${elapsedMs} ms"
    }
}

internal suspend fun testConnection(config: ModelConfig, resources: Resources): ProbeResult {
    val start = SystemClock.elapsedRealtimeNanos()
    val call = VisionChat(config, start + 20_000_000_000L)
    val worker = Dispatchers.IO.asExecutor()
    val response = withTimeoutOrNull(20_000L) {
        suspendCancellableCoroutine<Triple<ConnectionResult, Int?, String?>> { continuation ->
            continuation.invokeOnCancellation { call.cancel() }
            worker.execute {
                val outcome = try {
                    val image = resources.openRawResource(R.raw.model_probe).use { it.readBytes() }
                    if (WorkBuddyVision.supports(config.model)) {
                        val reply = call.postJson(WorkBuddyVision.request(config.model, image, WorkBuddyVision.PROBE))
                        val match = runCatching { WorkBuddyVision.matchesProbe(reply) }.getOrDefault(false)
                        if (match) Triple(ConnectionResult.SUCCESS, null, null)
                        else Triple(ConnectionResult.FORMAT, null, "已连通，但模型未认出测试图里的红苹果")
                    } else Triple(ConnectionResult.fromReply(call.send(image)), null, null)
                } catch (e: Exception) {
                    val mf = e as? ModelFailure
                    Triple(ConnectionResult.fromFailure(e), mf?.httpCode, mf?.notice)
                }
                continuation.resume(outcome)
            }
        }
    } ?: Triple(ConnectionResult.UNREACHABLE, null, null)
    return ProbeResult(response.first, response.second, (SystemClock.elapsedRealtimeNanos() - start) / 1_000_000, response.third)
}
