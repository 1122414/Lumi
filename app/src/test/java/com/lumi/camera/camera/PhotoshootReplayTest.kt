package com.lumi.camera.camera

import com.lumi.camera.guidance.Lens
import com.lumi.camera.guidance.Observation
import com.lumi.camera.guidance.Pose
import com.lumi.camera.guidance.PoseGuide
import com.lumi.camera.guidance.RotationGuidance
import com.lumi.camera.guidance.Uv
import com.lumi.camera.shotplan.CompositionChoice
import com.lumi.camera.shotplan.CompositionPreset
import com.lumi.camera.shotplan.OnDeviceCompositionAdvisor
import com.lumi.camera.shotplan.PlanResult
import com.lumi.camera.shotplan.ProactivityMode
import com.lumi.camera.shotplan.Recommendation
import com.lumi.camera.shotplan.RememberedComposition
import com.lumi.camera.shotplan.SubjectCandidate
import com.lumi.camera.shotplan.SubjectCandidates
import com.lumi.camera.shotplan.closeupFallback
import com.lumi.camera.ui.resolveGuidanceBanner
import com.lumi.camera.vision.CaptureAxes
import com.lumi.camera.vision.DetectedObject
import com.lumi.camera.vision.FaceBox
import com.lumi.camera.vision.LowerBodyEvidence
import com.lumi.camera.vision.SceneFrame
import com.lumi.camera.vision.SubjectOutline
import com.lumi.camera.vision.SubjectPixels
import com.lumi.camera.vision.TrackedFace
import com.lumi.camera.vision.TrackedShift
import org.junit.Assert.*
import org.junit.Test

class PhotoshootReplayTest {
    @Test fun pendingShotWaitsForResultButDoesNotConsumeARetry() {
        val guide = GuideShutter(1)
        var resolve: ((Boolean) -> Unit)? = null
        var current = true
        var saved = 0
        fun request() = guide.reserve(true, { current }) { resolve = it }!!
        request()(false) { saved++ }
        assertFalse(guide.reserved)
        val stale = request()
        current = false
        stale(true) { saved++ }
        assertFalse(guide.reserved)
        assertNull(resolve)
        current = true
        request()(true) { saved++ }
        assertTrue(guide.reserved)
        assertFalse(guide.fired)
        assertFalse(guide.claim(true))
        assertFalse(GuideShutter(2).reserved)
        resolve!!(false)
        assertFalse(guide.reserved)
        assertFalse(guide.fired)
        request()(true) { saved++ }
        resolve!!(true)
        assertFalse(guide.reserved)
        assertTrue(guide.fired)
        assertFalse(guide.claim(true))
        assertEquals(1, saved)
    }

    @Test fun meteringAndPoseMayBridgeOnlyAnUnobservedFrameOfTheSameConfirmedLock() {
        val face = FaceBox(.3, .2, .6, .5)
        val obs = Observation(100L, Pose(1.0, .0, .0, .0), Lens(1.0, 1.0, .5, .5), null)
        val geometry = FrameGeometry(Extent(240, 320), Crop(0, 0, 240, 320), 0)
        val seen = SceneFrame(1, 100, geometry, obs, face, null, trackedFaces = listOf(TrackedFace(7, face)),
            subjectGeneration = 4, sampledFaces = true)
        val gap = SceneFrame(2, 200, geometry, null, null, null, subjectGeneration = 4)
        val confirmed = TrackedShift(.0, .0, obs.lens, 100, matched = true, faceConfirmed = true)
        val expiry = 100 + RotationGuidance.FRESH_NS
        assertSame(seen, gap.confirmedFaceBeforeGap(seen, confirmed, 4, expiry))
        assertNull(gap.confirmedFaceBeforeGap(seen, confirmed.copy(displayOnly = true), 4, 200))
        assertNull(gap.confirmedFaceBeforeGap(seen.copy(capturedNs = 101), confirmed, 4, 200))
        assertNull(gap.confirmedFaceBeforeGap(seen.copy(sampledFaces = false), confirmed, 4, 200))
        assertNull(gap.copy(capturedNs = 99).confirmedFaceBeforeGap(seen, confirmed, 4, 200))
        assertNull(gap.copy(capturedNs = expiry).confirmedFaceBeforeGap(seen, confirmed, 4, expiry + 1))
        assertSame(seen, gap.poseFrameForDisplay(seen, confirmed, 4, expiry))
        assertNull(gap.poseFrameForDisplay(seen, confirmed, 4, expiry + 1))
        assertNull(gap.poseFrameForDisplay(seen, confirmed.copy(faceConfirmed = false), 4, 200))
        assertNull(gap.poseFrameForDisplay(seen, confirmed.copy(timeNs = 150), 4, 200))
        assertNull(gap.poseFrameForDisplay(seen, null, 4, 200))
        assertNull(gap.poseFrameForDisplay(seen, confirmed, 5, 200))
        assertNull(gap.copy(subjectGeneration = 5).poseFrameForDisplay(seen, confirmed, 5, 200))
        assertNull(gap.copy(axes = CaptureAxes(1)).poseFrameForDisplay(seen, confirmed, 4, 200))
        assertNull(gap.copy(geometry = geometry.copy(mirrored = true)).poseFrameForDisplay(seen, confirmed, 4, 200))
        val empty = gap.copy(observation = obs.copy(timeNs = 200), sampledFaces = true)
        assertSame(empty, empty.poseFrameForDisplay(seen, confirmed, 4, 200))
        assertNull(empty.confirmedFaceBeforeGap(seen, confirmed, 4, 200))
        assertNull(empty.copy(sampledFaces = false).confirmedFaceBeforeGap(seen, confirmed, 4, 200))
        assertNull(gap.copy(sampledFaces = true).poseFrameForDisplay(seen, confirmed, 4, 200))
    }

    @Test fun aCloseupCanUseItsOwnFaceWhenTheBodyMaskFillsTheFrame() {
        val body = FaceBox(.004, .012, .992, .981)
        val face = FaceBox(.16, .12, .83, .63)
        val obs = Observation(100, Pose(1.0, .0, .0, .0), Lens(1.0, 1.0, .5, .5), null)
        val pixels = SubjectPixels(240, 320, IntArray(240 * 320) { it * 53 })
        val frame = SceneFrame(1, 100, FrameGeometry(Extent(240, 320), Crop(0, 0, 240, 320), 0),
            obs, face, null, pixels, faces = listOf(face), trackedFaces = listOf(TrackedFace(7, face)))
        val person = SubjectCandidate(1, "人物", true, body, Uv(.5, .37), detectedBody = true,
            associatedFace = face, associatedTrackingId = 7)
        val advice = OnDeviceCompositionAdvisor.advise(frame, listOf(person), CompositionPreset.AUTO, 1f, listOf(1f))!!
        assertNull(SubjectOutline.instantBox(obs, advice.subject, pixels))
        assertNull(advice.closeupFallback(frame, missingOutline = false))
        val expanded = person.copy(detectedBody = false, box = SubjectCandidates.expandFaceToUpperBody(face))
        assertEquals(face, advice.copy(candidate = expanded).closeupFallback(frame, missingOutline = true)?.subject?.bounds)
        val unconfirmed = person.copy(detectedBody = false)
        assertNull(advice.copy(candidate = unconfirmed).closeupFallback(frame, missingOutline = true))
        val fallback = advice.closeupFallback(frame, missingOutline = true)!!
        assertEquals(face, fallback.subject.bounds)
        assertEquals(face, fallback.framing.required(face))
        assertNull(advice.copy(isOfflineBaseline = false).closeupFallback(frame, missingOutline = true))
        val outline = SubjectOutline.instantBox(obs, fallback.subject, pixels)!!
        val plan = RememberedComposition.recommended(frame, fallback, outline) as PlanResult.Accepted
        assertEquals(7, plan.value.backgroundSource.subject?.id)
        assertTrue(outline.containsAtCapture(Uv(.5, .3)))
        assertFalse(outline.containsAtCapture(Uv(.04, .5)))
        for (other in listOf(person.copy(associatedTrackingId = 8), person.copy(associatedTrackingId = null),
            person.copy(legs = LowerBodyEvidence(true, true, .1)),
            person.copy(confidence = .2f), person.copy(isGroup = true), person.copy(syntheticTap = true))) {
            assertNull(advice.copy(candidate = other).closeupFallback(frame, missingOutline = true))
        }
        assertNull(advice.closeupFallback(frame.copy(trackedFaces = emptyList()), missingOutline = true))
        assertNull(advice.closeupFallback(frame.copy(
            trackedFaces = frame.trackedFaces + TrackedFace(9, face)), missingOutline = true))
        for (other in listOf(face.copy(left = 0.0), FaceBox(.4, .3, .5, .4))) {
            assertNull(advice.copy(candidate = person.copy(associatedFace = other)).closeupFallback(frame.copy(
                faces = listOf(other), trackedFaces = listOf(TrackedFace(7, other))), missingOutline = true))
        }
    }

    @Test fun onlyAnIdentifiedWideFaceCanOverrideAPoseThatCutsThroughIt() {
        val face = FaceBox(.16, .12, .83, .63)
        val frame = SceneFrame(1, 100, FrameGeometry(Extent(240, 320), Crop(0, 0, 240, 320), 0),
            null, face, null, faces = listOf(face), trackedFaces = listOf(TrackedFace(7, face)))
        val person = SubjectCandidate(1, "人物", true, FaceBox(.18, .23, .99, .90), Uv(.5, .37),
            detectedBody = true, associatedFace = face, associatedTrackingId = 7)
        val pose = Recommendation(Uv.CENTER, .9, true, "保持", person.toSelectedSubject(),
            choice = CompositionChoice.KEEP, candidate = person, isOfflineBaseline = true)
        val result = pose.closeupFallback(frame, missingOutline = false)!!
        assertEquals(face, result.subject.bounds)
        assertEquals(face, result.framing.required(face))
        assertNull(pose.closeupFallback(frame, missingOutline = true))
        assertNull(pose.copy(choice = CompositionChoice.CENTER).closeupFallback(frame, missingOutline = false))
        for (other in listOf(person.copy(userPicked = true), person.copy(confidence = .1f),
            person.copy(box = FaceBox(.55, .18, .98, .96)), person.copy(associatedTrackingId = 8))) {
            assertNull(pose.copy(candidate = other).closeupFallback(frame, missingOutline = false))
        }
        val narrow = FaceBox(.31, .12, .72, .65)
        val window = frame.copy(faces = listOf(narrow), trackedFaces = listOf(TrackedFace(7, narrow)))
        val near = pose.copy(candidate = person.copy(associatedFace = narrow))
        assertNull(near.closeupFallback(window, missingOutline = false))
        val rotated = window.copy(axes = CaptureAxes(1))
        val corrected = near.closeupFallback(rotated, missingOutline = false)!!
        assertEquals(narrow, corrected.subject.bounds)
        assertEquals(rotated.axes.box(narrow), corrected.framing.anchors?.face)
    }

    @Test fun aProfileNearTheHandNeedsIndependentEvidenceBeforeChangingTheDefault() {
        val face = FaceBox(.48, .12, .70, .28)
        val hand = FaceBox(.09, .49, .31, .65)
        val person = DetectedObject(FaceBox(.22, .05, .93, .99), "person", "人物", true, .94f)
        val profile = TrackedFace(9, hand, -58f)
        fun candidates(other: TrackedFace, bodies: List<DetectedObject> = listOf(person)) =
            SubjectCandidates.build(listOf(face, other.box), emptyList(), detectedObjects = bodies,
                trackedFaces = listOf(TrackedFace(7, face, 29f), other))
        val group = candidates(profile)
        assertTrue(group.first().isGroup)
        val ranked = SubjectCandidates.verifyPortraitGroup(group) { listOf(FaceBox(.5, .12, .68, .28)) }
        assertEquals(7, ranked.first().associatedTrackingId)
        assertEquals(group.first().members, ranked[1].members)
        assertEquals(listOf(1, 2, 3), ranked.map { it.id })
        for (result in listOf(null, emptyList(), listOf(hand), listOf(face, hand))) {
            assertSame(group, SubjectCandidates.verifyPortraitGroup(group) { result })
        }
        val edge = candidates(TrackedFace(9, FaceBox(.86, .16, 1.0, .29), 76f))
        assertEquals(7, SubjectCandidates.verifyPortraitGroup(edge) { listOf(face) }.first().associatedTrackingId)
        val otherBody = DetectedObject(FaceBox(.01, .39, .35, .95), "person", "人物", true, .84f)
        val manual = group.map { it.copy(userPicked = it.associatedTrackingId == 9) }
        for (definite in listOf(manual, candidates(profile, listOf(person, otherBody)),
            candidates(profile.copy(headEulerAngleY = 15f)), candidates(profile.copy(box = FaceBox(.03, .12, .2, .28))),
            candidates(profile, emptyList()))) {
            assertSame(definite, SubjectCandidates.verifyPortraitGroup(definite) { error("unexpected verification") })
        }
    }

    @Test fun aMissingFrameCanOnlyBridgeProjectionAndCannotReleaseTheShutter() {
        val lens = Lens(1.1, .85, .5, .5)
        val face = TrackedShift(.01, .02, lens, 5L, matched = true, faceConfirmed = true)
        val last = face.timeNs + RotationGuidance.FRESH_NS
        val noFace = Observation(last, Pose(1.0, .0, .0, .0), lens, null)
        assertTrue(face.bridgeMissingObservation(null, last))
        assertFalse(face.bridgeMissingObservation(null, last + 1))
        assertFalse(face.bridgeMissingObservation(null, 4))
        assertFalse(face.bridgeMissingObservation(noFace, last))
        assertFalse(face.copy(matched = false).bridgeMissingObservation(null, last))
        assertFalse(face.copy(faceConfirmed = false).bridgeMissingObservation(null, last))
        val guide = PoseGuide(Uv.CENTER, ready = true)
        assertFalse(captureReadiness(guide, last, null, null, null, null, true, false).ready)
        assertFalse(captureReadiness(guide, last, face.timeNs, null, null, null, true, false).ready)
        assertTrue(captureReadiness(guide, last, last, null, null, null, true, true).ready)
    }

    @Test fun explainOnlyTheGroupThatCannotCompleteAutomaticCapture() {
        val frame = Viewfinder(hasTarget = true, ring = Point(100f, 100f), incompleteGroup = true,
            alignedHint = "已对齐 · 正在确认主体")
        fun banner(f: Viewfinder = frame, auto: Boolean = true, status: String? = null) =
            resolveGuidanceBanner(f, true, false, status, auto, false, ProactivityMode.PROACTIVE)
        assertEquals("合照未认全，暂不能自动拍", banner()?.text)
        assertEquals("手动拍合照，或长按选一人", banner()?.subtitle)
        assertEquals(frame.alignedHint, banner(auto = false)?.text)
        assertEquals(frame.alignedHint, banner(frame.copy(incompleteGroup = false))?.text)
        val lost = "未检测到主体，移回画面或长按重选"
        assertEquals(lost, banner(frame.copy(subjectLost = true, ring = null), status = lost)?.text)
    }

    @Test fun weakObjectCategoriesKeepTheirTrackingKeyButDoNotClaimAnAnimal() {
        val dim = SubjectCandidate(1, "猫", false, FaceBox(.09, .24, .97, .98), Uv.CENTER, confidence = .40625f)
        val strong = dim.copy(id = 2, confidence = .92f)
        assertEquals("猫", dim.label)
        assertEquals("前景主体", dim.toSelectedSubject().name)
        assertEquals("猫", strong.toSelectedSubject().name)
        assertEquals(listOf("前景主体", "猫"), buildSubjectChoiceChips(listOf(dim, strong), 1).map { it.label })
        assertEquals("待确认", dim.copy(label = "待确认", syntheticTap = true).displayLabel)
        assertEquals("人物", dim.copy(label = "人物", person = true).displayLabel)
    }
}
