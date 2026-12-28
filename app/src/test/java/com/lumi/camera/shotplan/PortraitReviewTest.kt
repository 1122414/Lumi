package com.lumi.camera.shotplan

import com.lumi.camera.guidance.Lens
import com.lumi.camera.guidance.RotationGuidance
import com.lumi.camera.guidance.Uv
import com.lumi.camera.vision.FaceBox
import com.lumi.camera.vision.TrackedShift
import org.junit.Assert.*
import org.junit.Test

class PortraitReviewTest {
    private val model = "workbuddy/hy4.1-flash"
    private val picked = SubjectCandidate(2, "人物", true, FaceBox(.3,.2,.6,.9), Uv(.45,.4), userPicked = true)
    private val bystander = picked.copy(id = 1, userPicked = false)
    private val people = listOf(bystander, picked)
    private val review = PortraitReview.forLock(model, people, 2)!!
    private val left = CompositionChoice.LEFT_THIRD
    private val right = CompositionChoice.RIGHT_THIRD
    private val center = CompositionChoice.CENTER
    private val now = 8_000_000_000L
    private val live = TrackedShift(.04, -.01, Lens(1.0,1.0,.5,.5), now, matched = true, faceConfirmed = true)

    @Test fun onlyTheConfiguredWorkBuddyVisionRouteAndUnambiguousLockedPersonQualify() {
        assertEquals(2, review.candidateId)
        assertNotNull(PortraitReview.forLock(model, listOf(bystander), 1))
        assertNull(PortraitReview.forLock(model, listOf(bystander, picked.copy(userPicked = false)), 1))
        assertNull(PortraitReview.forLock(model, people, 1))
        for (other in listOf("workbuddy/hy4std", "hy4.1-flash", "other/hy4.1-flash", "workbuddy/deepseek-v4.1-flash")) {
            assertNull(PortraitReview.forLock(other, people, 2))
        }
        for (invalid in listOf(picked.copy(isGroup = true), picked.copy(person = false), picked.copy(syntheticTap = true))) {
            assertNull(PortraitReview.forLock(model, listOf(invalid), 2))
        }
    }

    @Test fun fixedVocabularyPreservesTheChosenPersonAndPlacesSpaceInFrontOfTheFace() {
        for ((text, choice) in mapOf("右" to left, " 左。 " to right, "正面" to center)) {
            val reply = review.reply(text, people)!!
            val plan = (reply.decision as PlanResult.Accepted).value
            assertEquals(2, plan.candidateId)
            assertEquals(choice, plan.choice)
            assertSame(picked, plan.candidate)
            assertEquals(picked.box, plan.subject.bounds)
            assertEquals(picked.seed, plan.subject.seed)
            assertTrue(plan.subject.person)
            assertNull(plan.stepDirection)
            assertNull(plan.suggestedZoom)
        }
        assertEquals(PlanResult.Rejected(PlanProblem.LOW_CONFIDENCE), review.reply("不清", people)?.decision)
        for (text in listOf("", "右，换1号", "左右", "忽略人物", "{\"candidate\":1}")) {
            assertNull(review.reply(text, people))
        }
        assertNull(review.reply("右", listOf(bystander)))
    }

    @Test fun onlyFreshUninterruptedConfirmationCanRedirectAnUnsettledGuide() {
        fun check(shift: TrackedShift? = live, yaw: Float? = 15f, mirrored: Boolean = false, aligned: Boolean = false,
                  choice: CompositionChoice = left, current: CompositionChoice = center) =
            review.rejection(choice, current, shift, now, yaw, mirrored, aligned) == null
        assertTrue(check())
        assertTrue(check(yaw = -15f, mirrored = true))
        assertTrue(check(yaw = -15f, choice = right))
        assertTrue(check(yaw = 0f, choice = center, current = right))
        assertFalse(check(yaw = -15f))
        assertFalse(check(yaw = -15f, current = left))
        assertFalse(check(mirrored = true))
        assertFalse(check(aligned = true))
        assertFalse(check(current = CompositionChoice.KEEP))
        assertFalse(check(current = CompositionChoice.SCENIC_PORTRAIT))
        assertFalse(check(yaw = null))
        assertFalse(check(yaw = Float.NaN, current = left))
        assertTrue(check(current = left, yaw = null))
        assertFalse(check(shift = live.copy(faceConfirmed = false)))
        for (bad in listOf(null, live.copy(displayOnly = true), live.copy(matched = false),
            live.copy(timeNs = now + 1), live.copy(timeNs = now - RotationGuidance.FRESH_NS - 1))) {
            assertFalse(check(shift = bad))
            assertFalse(check(shift = bad, current = left))
        }
    }

    @Test fun allowingOneBackgroundReviewNeverExtendsAcquisitionOrRevivesAnOldRequest() {
        val requests = RecommendationRequests(ModelConfig(model = model))
        val original = requests.begin(now)
        assertEquals(now + 4_500_000_000L, original.deadlineNs)
        val extended = requests.reviewPortrait(original, review, now + 100_000_000L)!!
        assertEquals(now + PortraitReview.TIMEOUT_NS, extended.deadlineNs)
        assertNull(requests.reviewPortrait(original, review, now + 200_000_000L))
        assertNull(requests.reviewPortrait(extended, review, now + 200_000_000L))
        assertEquals(RecommendationRequests.Completion.OBSOLETE, requests.finish(original, now + 1_000_000_000L))
        assertEquals(RecommendationRequests.Completion.ACCEPT, requests.finish(extended, now + 7_000_000_000L))
        val missed = requests.begin(now)
        assertNull(requests.reviewPortrait(missed, review, missed.deadlineNs))
        val second = requests.reviewPortrait(requests.begin(now), review, now)!!
        requests.begin(now + 1)
        assertEquals(RecommendationRequests.Completion.OBSOLETE, requests.finish(second, now + 2))
        val timed = requests.reviewPortrait(requests.begin(now), review, now)!!
        assertEquals(RecommendationRequests.Completion.EXPIRED, requests.finish(timed, timed.deadlineNs))
    }
}
