package com.lumi.camera.shotplan

import com.lumi.camera.guidance.RotationGuidance
import com.lumi.camera.guidance.Uv
import com.lumi.camera.vision.RequestSegmentation
import com.lumi.camera.vision.PressMotion

internal data class RequestToken(val id: Long, val startedNs: Long, val deadlineNs: Long, val config: ModelConfig, val tapUv: Uv? = null, val selection: CandidateSelection? = null,
    val referenceVersion: Long = 0, val configVersion: Long = 0, val portraitReview: PortraitReview? = null) {
    val segmentation = RequestSegmentation()

    fun waitMs(nowNs: Long, limitMs: Long): Long =
        ((deadlineNs - nowNs) / 1_000_000L).coerceIn(0L, limitMs)
}

internal class PendingRecommendationFrame {
    private var waiting: RequestToken? = null
    private var claimed = false
    private var motion: PressMotion? = null
    @Synchronized fun await(token: RequestToken?, press: PressMotion? = null) {
        waiting = token
        claimed = false
        motion = press?.takeIf { token?.tapUv != null }
    }
    @Synchronized fun takeMotion(token: RequestToken): PressMotion? {
        if (waiting != token || !claimed) return null
        return motion.also { motion = null }
    }
    @Synchronized fun retry(token: RequestToken) { if (waiting == token) claimed = false }
    @Synchronized fun forCapture(capturedNs: Long) = waiting?.takeIf { !claimed && capturedNs in it.startedNs until it.deadlineNs }
    @Synchronized fun claim(token: RequestToken, capturedNs: Long, nowNs: Long): Boolean {
        if (forCapture(capturedNs) != token || nowNs >= token.deadlineNs ||
            nowNs - capturedNs !in 0..RotationGuidance.FRESH_NS) return false
        claimed = true
        return true
    }
}

// Owned by the camera session's main thread. A completed or cancelled token is single-use.
internal class RecommendationRequests(initialConfig: ModelConfig = ModelConfig()) {
    var config = initialConfig
        private set

    private var referenceVersion = 0L
    private var configVersion = 0L

    fun referenceChanged() {
        cancel()
        referenceVersion++
    }

    fun useConfig(value: ModelConfig) {
        cancel()
        configVersion++
        config = value
    }

    private var serial = 0L
    var active: RequestToken? = null
        private set

    fun begin(
        nowNs: Long,
        tapUv: Uv? = null,
        timeoutNs: Long = SOFT_TIMEOUT_NS,
        selection: CandidateSelection? = null,
    ) = RequestToken(++serial, nowNs, nowNs + timeoutNs, config, tapUv, selection, referenceVersion, configVersion).also { active = it }
    fun cancel() { active = null }

    // The longer budget starts only after a usable local guide exists. A pending camera
    // frame, a replacement request or a general cloud plan never inherits this window.
    fun reviewPortrait(token: RequestToken, review: PortraitReview, nowNs: Long): RequestToken? {
        if (active != token || token.portraitReview != null || nowNs !in token.startedNs until token.deadlineNs) return null
        return token.copy(deadlineNs = token.startedNs + PortraitReview.TIMEOUT_NS, portraitReview = review)
            .also { active = it }
    }

    // Frame freshness was checked by the analyzer at claim. Its static advice remains
    // usable through the request deadline; capture readiness checks live evidence separately.
    fun acceptsSnapshot(token: RequestToken, capturedNs: Long, nowNs: Long): Boolean =
        active == token && capturedNs in token.startedNs..nowNs && nowNs < token.deadlineNs

    enum class Completion { ACCEPT, EXPIRED, OBSOLETE }
    fun finish(token: RequestToken, nowNs: Long): Completion {
        if (token != active) return Completion.OBSOLETE
        active = null
        return if (nowNs >= token.deadlineNs) Completion.EXPIRED else Completion.ACCEPT
    }

    companion object {
        // Product-grade soft timeout (4.5s): on-device baseline appears in <300ms;
        // cloud refinement silently yields if it exceeds 4.5s instead of blocking for 20s.
        const val SOFT_TIMEOUT_NS = 4_500_000_000L
    }
}
