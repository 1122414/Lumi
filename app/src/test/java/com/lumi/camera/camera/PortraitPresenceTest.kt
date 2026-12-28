package com.lumi.camera.camera

import com.lumi.camera.guidance.Lens
import com.lumi.camera.guidance.Observation
import com.lumi.camera.guidance.Pose
import com.lumi.camera.guidance.RotationGuidance
import com.lumi.camera.guidance.Uv
import com.lumi.camera.shotplan.RememberedComposition
import com.lumi.camera.shotplan.SelectedSubject
import com.lumi.camera.vision.FaceBox
import com.lumi.camera.vision.SubjectOutline
import com.lumi.camera.vision.SubjectPixels
import com.lumi.camera.vision.SubjectTracker
import com.lumi.camera.vision.TrackedShift
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PortraitPresenceTest {
    private val lens = Lens(1.1, 0.85, 0.5, 0.5)
    private val source = Observation(0, Pose(1.0, 0.0, 0.0, 0.0), lens, null)
    private val body = FaceBox(.20, .20, .80, .80)

    @Test fun aLocallyVerifiedFaceOnlySupportsItsLiveOverlayAndCannotResumeALostSubject() {
        val visual = TrackedShift(0.0, 0.0, lens, 10L, matched = true, displayOnly = true,
            displayFace = FaceBox(.31, .33, .44, .46))
        assertTrue(visual.supportsPortrait(10L, true, false, emptyList(), body))
        assertFalse(visual.confirmed || visual.faceConfirmed)
        assertFalse(visual.supportsPortrait(10L, true, true, emptyList(), body))
        assertFalse(visual.supportsPortrait(10L + RotationGuidance.FRESH_NS + 1, true, false, emptyList(), body))
        assertFalse(visual.supportsPortrait(10L, true, false, emptyList(), FaceBox(.55, .6, .9, .9)))
        assertFalse(visual.copy(displayOnly = false).supportsPortrait(10L, true, false, emptyList(), body))
    }
    private val near = listOf(FaceBox(.22, .25, .36, .40))
    private val shift = TrackedShift(0.0, 0.0, lens, 10, matched = true)

    private fun scene(bias: Int = 0, wall: Boolean = false) = SubjectPixels(120, 160, IntArray(120 * 160) {
        val y = if (wall) 110 else 40 + (it % 120) / 2 + (it / 120) / 2
        ((y + bias) shl 16) or 0x8477
    })

    @Test fun onlyTheFirstUnconfirmedInFrameProjectionWaits() {
        assertTrue(waitingForOutlineMatch(true, null, null))
        assertTrue(waitingForOutlineMatch(true, null, shift.copy(matched = false)))
        assertFalse(waitingForOutlineMatch(true, null, shift))
        assertFalse(waitingForOutlineMatch(true, 25, null))
        assertFalse(waitingForOutlineMatch(false, null, null))
    }

    @Test fun aFreshPoseCannotReviveAnUnconfirmedPersonOrObject() {
        val lastMatch = 1_000_000_000L
        val lastVisible = lastMatch + 2 * RotationGuidance.FRESH_NS
        assertFalse(outlineMatchExpired(true, lastMatch, lastVisible))
        assertTrue(outlineMatchExpired(true, lastMatch, lastVisible + 1))
        val resumed = lastVisible + 900_000_000L
        assertTrue(outlineMatchExpired(true, lastMatch, resumed))
        assertFalse(outlineMatchExpired(false, lastMatch, resumed))
        assertFalse(outlineMatchExpired(true, resumed, resumed))
        assertTrue(outlineMatchExpired(true, resumed + 1, resumed))
    }

    @Test fun hideUnconfirmedOutlineBeforeAbandoningRecovery() {
        val start = 1_000_000_000L
        val expires = start + 2 * RotationGuidance.FRESH_NS
        assertFalse(outlineExpired(start, expires - 1))
        assertTrue(outlineExpired(start, expires))
        assertTrue(outlineExpired(start, expires + 1_000_000_000L))
        assertFalse(outlineExpired(null, expires + 1_000_000_000L))
    }

    @Test fun similarColourWallCannotKeepABoxAliveWhileExposureAndReturnStillWork() {
        val portrait = SelectedSubject.fromBox("人物", true, body, Uv(.5, .5))
        val original = scene()
        val outline = SubjectOutline.instantBox(source, portrait, original)!!
        val tracker = SubjectTracker.from(outline, original)!!
        val brighter = tracker.track(source.copy(timeNs = 50_000_000), scene(bias = 12))
        assertTrue(brighter.supportsPortrait(brighter.timeNs, false, false, emptyList(), null))
        val wall = scene(wall = true)
        for (i in 2..40) {
            val now = i * 50_000_000L
            val estimate = tracker.track(source.copy(timeNs = now), wall)
            assertTrue("reproduces colour-only match", estimate.matched)
            assertFalse(estimate.supportsPortrait(now, false, false, emptyList(), null))
            assertFalse(estimate.supportsPortrait(now, true, false, emptyList(), null))
        }
        val back = tracker.track(source.copy(timeNs = 2_050_000_000), original)
        assertTrue(back.supportsPortrait(back.timeNs, false, true, emptyList(), null))
    }

    @Test fun texturedAccessoryCannotMatchAFeaturelessSurfaceAndCanReturn() {
        val selected = SelectedSubject.fromBox("物体", false, body, Uv(.5, .5))
        val original = scene()
        val tracker = SubjectTracker.from(SubjectOutline.instantBox(source, selected, original)!!, original)!!
        assertTrue(tracker.track(source.copy(timeNs = 50_000_000), scene(bias = 12)).matched)
        val wall = scene(wall = true)
        val noise = SubjectPixels(120, 160, IntArray(120 * 160) { ((109 + it % 3) shl 16) or 0x8477 })
        for (i in 2..40) {
            val image = if (i % 2 == 0) wall else noise
            assertFalse(tracker.track(source.copy(timeNs = i * 50_000_000L), image).matched)
        }
        assertTrue(tracker.track(source.copy(timeNs = 2_050_000_000), original).matched)
    }

    @Test fun anObjectWithOnlyChromaTextureCanStillBeTracked() {
        val selected = SelectedSubject.fromBox("物体", false, body, Uv(.5, .5))
        val pixels = SubjectPixels(120, 160, IntArray(120 * 160) {
            0x808000 or (60 + (it % 120) / 2 + (it / 120) / 2)
        })
        val tracker = SubjectTracker.from(SubjectOutline.instantBox(source, selected, pixels)!!, pixels)!!
        assertTrue(tracker.track(source.copy(timeNs = 50_000_000), pixels).matched)
    }

    @Test fun onlyAFaceInTheTrackedRegionCanBridgeATurnAndItNeverConfirmsIdentity() {
        val weak = shift.copy(templateConsistent = false)
        val distant = listOf(FaceBox(.83, .2, .96, .36))
        assertTrue(weak.supportsPortrait(10, true, false, near, body))
        assertFalse(weak.faceConfirmed)
        assertFalse(weak.supportsPortrait(10, true, false, distant, body))
        assertFalse(weak.supportsPortrait(10, true, false, near, null))
        assertFalse(weak.supportsPortrait(10, false, false, near, body))
        assertFalse(weak.supportsPortrait(10, true, true, near, body))
        assertFalse(shift.supportsPortrait(10, true, true, near, body))
    }

    @Test fun backgroundDominatingAnEdgePortraitCannotStandInForTheMissingFace() {
        val edge = FaceBox(.14, .11, .99, .99)
        val face = FaceBox(.70, .14, .98, .46)
        assertTrue(shift.supportsPortrait(10, true, false, listOf(face), edge))
        assertFalse(shift.supportsPortrait(10, true, false, emptyList(), null))
        assertFalse(shift.supportsPortrait(10, true, false, listOf(FaceBox(.0, .3, .1, .4)), edge))
        assertTrue(shift.supportsPortrait(10, false, false, emptyList(), null))
    }

    @Test fun aLostFaceCannotBeResumedByAnAnonymousOrDifferentPerson() {
        assertFalse(canResumeFaceLock(null, listOf(9)))
        assertFalse(canResumeFaceLock(RememberedComposition.SINGLE_FACE_NO_ID, listOf(null)))
        assertFalse(canResumeFaceLock(7, listOf(9)))
        assertTrue(canResumeFaceLock(7, listOf(9, 7)))
        val group = RememberedComposition.GROUP_FACE_ID
        assertFalse(canResumeFaceLock(group, listOf(7, 9)))
        assertFalse(canResumeFaceLock(group, listOf(7, 9), setOf(7, 8)))
        assertTrue(canResumeFaceLock(group, listOf(8, 7, 9), setOf(7, 8)))
    }

    @Test fun personWalkingPastEitherMarginCannotDisableLossInAStationaryView() {
        val anchor = Uv(.617, .449)
        for (pastEdge in listOf(Uv(.996, .46), Uv(-.01, .46), Uv(.43, .02), Uv(.43, 1.01))) {
            assertTrue(subjectExpectedInView(pastEdge, anchor))
        }
    }

    @Test fun panningAwayStillAllowsDirectionGuidanceAndKeepsTheOriginalObjectMargin() {
        val offscreen = Uv(1.13, .5)
        assertFalse(subjectExpectedInView(offscreen, Uv(1.1, .5)))
        assertFalse(subjectExpectedInView(null, null))
        assertFalse(subjectExpectedInView(Uv(.96, .5), null))
        assertTrue(subjectExpectedInView(Uv(.95, .05), null))
        assertTrue(subjectExpectedInView(Uv.CENTER, offscreen))
    }

    @Test fun staleFutureAndUnmatchedEvidenceCannotResetTheLossTimer() {
        val boundary = shift.timeNs + RotationGuidance.FRESH_NS
        assertTrue(shift.supportsPortrait(boundary, false, false, emptyList(), null))
        assertFalse(shift.supportsPortrait(boundary + 1, true, false, near, body))
        assertFalse(shift.supportsPortrait(9, true, false, near, body))
        assertFalse(shift.copy(matched = false).supportsPortrait(10, true, false, near, body))
    }
}
