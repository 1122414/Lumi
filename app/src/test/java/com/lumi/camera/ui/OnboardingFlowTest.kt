package com.lumi.camera.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class OnboardingFlowTest {

    @Test fun firstLockDismissesOnlyTheWelcomeHint() {
        val first = OnboardingFlow.initial(completedOrSkipped = false, firstShotCelebrated = false)
        assertFalse(first.blocksCamera)
        assertEquals(first.onPhotoCaptured(), first.onViewfinderUsed())
        val tour = first.startGuide()
        assertTrue(tour.blocksCamera)
        assertEquals(tour, tour.onViewfinderUsed())
        val ready = tour.next().next().next().next()
        assertFalse(ready.blocksCamera)
        assertEquals(ready, ready.onViewfinderUsed())
        val celebration = ready.onPhotoCaptured()
        assertTrue(celebration.blocksCamera)
        assertEquals(celebration, celebration.onViewfinderUsed())
        assertTrue(first.onViewfinderUsed().replay().startGuide().blocksCamera)
    }

    @Test fun directShootingRetiresTheHintWithoutEnrollingInTheTour() {
        val first = OnboardingFlow.initial(completedOrSkipped = false, firstShotCelebrated = false)
        val used = first.onPhotoCaptured()
        assertEquals(OnboardingStep.NONE, used.step)
        assertTrue(used.completedOrSkipped)
        assertFalse(used.explicitlySkipped)
        assertFalse(used.awaitingFirstShot)
        assertEquals(used, used.onPhotoCaptured())
        val disk = com.lumi.camera.TestPreferences()
        OnboardingStore.save(disk.prefs, used)
        disk.restart()
        assertEquals(used, OnboardingStore.load(disk.prefs))
    }

    @Test fun persistedFlowRestoresCompletedSkippedAndCelebratedSeparately() {
        val disk = com.lumi.camera.TestPreferences()
        fun restart(flow: OnboardingFlow): OnboardingFlow {
            OnboardingStore.save(disk.prefs, flow)
            disk.restart()
            return OnboardingStore.load(disk.prefs)
        }
        val fresh = OnboardingStore.load(disk.prefs)
        val waiting = restart(fresh.startGuide().next().next().next().next())
        assertTrue(waiting.awaitingFirstShot)
        assertFalse(waiting.explicitlySkipped)
        val first = waiting.onPhotoCaptured()
        assertEquals(OnboardingStep.FIRST_SHOT_COMPLETE, first.step)
        assertEquals(OnboardingStep.NONE, restart(first).onPhotoCaptured().step)
        val skipped = restart(fresh.skip())
        assertTrue(skipped.explicitlySkipped)
        assertEquals(skipped, skipped.onPhotoCaptured())
    }

    @Test fun firstLaunchRequiresConsentBeforeEitherNetworkAction() = kotlinx.coroutines.runBlocking {
        val calls = mutableListOf<String>()
        suspend fun enter(open: Boolean) = startConsentedNetwork(open, { calls += "model" }, { calls += "github" })
        enter(true)
        assertTrue(calls.isEmpty())
        enter(false)
        assertEquals(listOf("model", "github"), calls)
        for (trigger in listOf("手动点击 AI 构图", "长按选主体", "换主角", "主动模式", "停稳",
            "载入参考图", "参考图可随取景帧一并发送", "看现场", "拍后点击 AI 点评")) {
            assertTrue(CLOUD_PHOTO_DISCLOSURE.contains(trigger))
        }
    }

    @Test
    fun freshInstallStartsAtWelcomeAndPersistsAfterSkip() {
        val fresh = OnboardingFlow.initial(completedOrSkipped = false, firstShotCelebrated = false)
        assertEquals(OnboardingStep.WELCOME, fresh.step)
        assertTrue(fresh.isOverlayVisible)
        assertFalse(fresh.completedOrSkipped)

        val skipped = fresh.skip()
        assertEquals(OnboardingStep.NONE, skipped.step)
        assertFalse(skipped.isOverlayVisible)
        assertTrue(skipped.completedOrSkipped)
        assertFalse(skipped.awaitingFirstShot)

        // Photo after skipping must not trigger first-shot celebration.
        val afterShot = skipped.onPhotoCaptured()
        assertEquals(OnboardingStep.NONE, afterShot.step)

        // Relaunching with persisted flags stays silent.
        val relaunched = OnboardingFlow.initial(
            completedOrSkipped = skipped.completedOrSkipped,
            firstShotCelebrated = skipped.firstShotCelebrated,
        )
        assertEquals(OnboardingStep.NONE, relaunched.step)
        assertFalse(relaunched.isOverlayVisible)
    }

    @Test
    fun fullTourSupportsForwardBackwardAndFirstShotCelebrationOnce() {
        var flow = OnboardingFlow.initial(completedOrSkipped = false, firstShotCelebrated = false)
        flow = flow.startGuide()
        assertEquals(OnboardingStep.AI_GUIDANCE, flow.step)
        assertEquals(OnboardingTarget.AI_GUIDANCE, flow.step.target)
        assertEquals(1, flow.step.stepIndex)

        flow = flow.next()
        assertEquals(OnboardingStep.COMPOSITION_MODES, flow.step)
        assertEquals(OnboardingTarget.COMPOSITION_MODES, flow.step.target)

        flow = flow.previous()
        assertEquals(OnboardingStep.AI_GUIDANCE, flow.step)

        flow = flow.previous()
        assertEquals(OnboardingStep.WELCOME, flow.step)

        flow = flow.startGuide().next().next().next()
        assertEquals(OnboardingStep.SHUTTER_AND_AUTO, flow.step)
        assertEquals(OnboardingTarget.SHUTTER, flow.step.target)
        assertEquals(4, flow.step.stepIndex)

        // Completing the tour arms the one-time first-shot celebration.
        flow = flow.next()
        assertEquals(OnboardingStep.NONE, flow.step)
        assertTrue(flow.completedOrSkipped)
        assertTrue(flow.awaitingFirstShot)
        assertFalse(flow.firstShotCelebrated)

        // First captured photo opens FIRST_SHOT_COMPLETE once.
        flow = flow.onPhotoCaptured()
        assertEquals(OnboardingStep.FIRST_SHOT_COMPLETE, flow.step)
        assertTrue(flow.firstShotCelebrated)
        assertFalse(flow.awaitingFirstShot)

        flow = flow.dismissFirstShot()
        assertEquals(OnboardingStep.NONE, flow.step)

        // Second photo does not re-open FIRST_SHOT_COMPLETE.
        val secondShot = flow.onPhotoCaptured()
        assertEquals(OnboardingStep.NONE, secondShot.step)
    }

    @Test
    fun replayFromSettingsShowsWelcomeWithoutRetriggeringFirstShotCelebration() {
        val existing = OnboardingFlow.initial(completedOrSkipped = true, firstShotCelebrated = true)
        val replayed = existing.replay()
        assertEquals(OnboardingStep.WELCOME, replayed.step)
        assertTrue(replayed.isOverlayVisible)

        val finishedAgain = replayed.startGuide().next().next().next().next()
        assertEquals(OnboardingStep.NONE, finishedAgain.step)
        assertFalse(finishedAgain.awaitingFirstShot)
        assertEquals(OnboardingStep.NONE, finishedAgain.onPhotoCaptured().step)
    }
}
