package com.lumi.camera.shotplan

import org.junit.Assert.*
import org.junit.Test

class PoseSceneRequestTest {
    private var now = 100L
    private val slot = PoseRequestSlot { now }
    private val group = PoseSubjectGroup.COUPLE
    private val plan = AiPosePlan("双人", group, emptyList())
    private fun request() = PoseSceneRequest(group, false, now)

    @Test fun replacementAndLensCloseEachFinishOnceEvenWithLateNetworkSuccess() {
        val a = request()
        val b = request()
        val first = mutableListOf<Result<AiPosePlan>>()
        val second = mutableListOf<Result<AiPosePlan>>()
        var sent = 0
        slot.begin(a, { sent++ }, first::add)
        slot.offerFrame(now - 1) { error("frame predates click") }
        slot.offerFrame(now) { byteArrayOf(1) }
        slot.offerFrame(now) { error("already claimed") }
        assertEquals(1, sent)
        slot.begin(b, { sent++ }, second::add)
        slot.finish(a, Result.success(plan))
        slot.close()
        slot.offerFrame(now) { error("old lens") }
        slot.finish(b, Result.success(plan))
        assertTrue(first.single().isFailure)
        assertTrue(second.single().isFailure)
        val closed = mutableListOf<Result<AiPosePlan>>()
        slot.begin(request(), { fail() }, closed::add)
        assertTrue(closed.single().isFailure)
        assertFalse(a.matches(b, group, false))
        assertFalse(b.matches(b, PoseSubjectGroup.FEMALE, false))
        assertFalse(b.matches(b, group, true))
        assertTrue(b.matches(b, group, false))
    }

    @Test fun conversionJpegAndDispatchFailuresEndTheRequest() {
        for (failure in listOf("toBitmap", "jpeg", "empty", "dispatch")) {
            val token = request()
            val results = mutableListOf<Result<AiPosePlan>>()
            slot.begin(token, { error("dispatch") }, results::add)
            slot.offerFrame(now) {
                when (failure) {
                    "empty" -> byteArrayOf()
                    "dispatch" -> byteArrayOf(1)
                    else -> error(failure)
                }
            }
            slot.finish(token, Result.success(plan))
            assertTrue(results.single().isFailure)
        }
    }

    @Test fun deadlineIncludesWaitingEncodingAndQueuedNetworkResponse() {
        for (stage in listOf("noFrame", "encoding", "network", "onTime")) {
            val token = request()
            assertEquals(4_500_000_000L, token.deadlineNs - now)
            val results = mutableListOf<Result<AiPosePlan>>()
            var sends = 0
            slot.begin(token, { sends++ }, results::add)
            if (stage != "noFrame") {
                slot.offerFrame(now) {
                    if (stage == "encoding") now = token.deadlineNs
                    byteArrayOf(1)
                }
            }
            now = if (stage == "onTime") token.deadlineNs - 1 else token.deadlineNs
            if (stage == "noFrame") assertFalse(slot.canContinue(token))
            slot.finish(token, Result.success(plan))
            slot.cancel("late cancellation")
            assertEquals(stage == "onTime", results.single().isSuccess)
            assertEquals(if (stage == "network" || stage == "onTime") 1 else 0, sends)
        }
    }

    @Test fun closingDuringEncodingNeverStartsNetwork() {
        val results = mutableListOf<Result<AiPosePlan>>()
        slot.begin(request(), { fail("sent after close") }, results::add)
        slot.offerFrame(now) { slot.close(); byteArrayOf(1) }
        assertTrue(results.single().isFailure)
    }
}
