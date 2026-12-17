package com.lumi.camera.shotplan

import com.lumi.camera.guidance.Uv
import com.lumi.camera.vision.FaceBox
import com.lumi.camera.vision.TrackedFace
import java.util.concurrent.atomic.AtomicLong

internal data class PoseSelection(val generation: Long = 0, val memberIds: Set<Int> = emptySet(),
    val trackedGeneration: Long? = null) {
    fun markers(faces: List<TrackedFace>, frameGeneration: Long = 0, trackedBox: FaceBox? = null): List<SubjectCandidate>? {
        val boxes = when {
            memberIds.isNotEmpty() -> memberIds.sorted().map { id -> faces.singleOrNull { it.id == id }?.box ?: return null }
            trackedGeneration == null -> emptyList()
            trackedGeneration == frameGeneration && trackedBox != null -> listOf(trackedBox)
            else -> return null
        }
        return boxes.mapIndexed { index, box ->
            SubjectCandidate(index + 1, "主角", true, box,
                Uv((box.left + box.right) / 2, (box.top + box.bottom) / 2), userPicked = true)
        }
    }
}

internal data class SelectedPosePlan(val plan: AiPosePlan, val selection: PoseSelection, val front: Boolean) {
    fun forScene(group: PoseSubjectGroup, selection: PoseSelection, front: Boolean): AiPosePlan? =
        plan.takeIf { it.group == group && this.selection == selection && this.front == front }
}

internal class PoseSceneRequest(val group: PoseSubjectGroup, val front: Boolean, val startedNs: Long,
    val selection: PoseSelection = PoseSelection()) {
    val id = sequence.incrementAndGet()
    val deadlineNs = startedNs + RecommendationRequests.SOFT_TIMEOUT_NS

    fun matches(latest: PoseSceneRequest?, currentGroup: PoseSubjectGroup, currentFront: Boolean,
        currentSelection: PoseSelection = PoseSelection()) =
        id == latest?.id && group == currentGroup && front == currentFront && selection == currentSelection

    private companion object { val sequence = AtomicLong() }
}

// The analyzer owns this slot through frame acquisition, encoding and the network response.
// Terminal transitions detach the entry before notifying its owner.
internal class PoseRequestSlot(private val nowNs: () -> Long) {
    private class Entry(val request: PoseSceneRequest, val send: (ByteArray) -> Unit,
        val complete: (Result<AiPosePlan>) -> Unit, var claimed: Boolean = false)

    private var active: Entry? = null
    private var closed = false

    @Synchronized fun begin(request: PoseSceneRequest, send: (ByteArray) -> Unit, complete: (Result<AiPosePlan>) -> Unit) {
        cancel("现场摆姿请求已被替换")
        if (closed) complete(Result.failure(IllegalStateException("相机分析器已关闭")))
        else active = Entry(request, send, complete)
    }

    @Synchronized fun needsFaces(): Boolean =
        active?.let { !it.claimed && it.request.selection.memberIds.isNotEmpty() } == true

    fun offerFrame(capturedNs: Long, encode: (PoseSceneRequest) -> ByteArray?) {
        val entry = synchronized(this) {
            val next = active ?: return
            if (next.claimed || capturedNs < next.request.startedNs) return
            next.claimed = true
            next
        }
        try {
            if (!canContinue(entry.request)) return
            val jpeg = encode(entry.request)
            if (jpeg == null) {
                synchronized(this) { if (active === entry) entry.claimed = false }
                return
            }
            check(jpeg.isNotEmpty()) { "现场图像编码为空，请重试" }
            if (canContinue(entry.request)) entry.send(jpeg)
        } catch (e: Throwable) {
            finish(entry.request, Result.failure(e))
        }
    }

    @Synchronized fun canContinue(request: PoseSceneRequest): Boolean {
        if (active?.request !== request) return false
        if (nowNs() < request.deadlineNs) return true
        cancel("现场摆姿请求超时，请重试")
        return false
    }

    @Synchronized fun finish(request: PoseSceneRequest, result: Result<AiPosePlan>) {
        val entry = active ?: return
        if (entry.request !== request) return
        active = null
        entry.complete(if (nowNs() >= request.deadlineNs) Result.failure(IllegalStateException("现场摆姿请求超时，请重试")) else result)
    }

    @Synchronized fun cancel(reason: String) {
        val entry = active ?: return
        active = null
        entry.complete(Result.failure(IllegalStateException(reason)))
    }

    @Synchronized fun close() {
        closed = true
        cancel("相机分析器已关闭")
    }
}
