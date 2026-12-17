package com.lumi.camera.vision

import com.lumi.camera.camera.Crop
import com.lumi.camera.camera.Extent
import com.lumi.camera.camera.FrameGeometry
import com.lumi.camera.camera.captureReadiness
import com.lumi.camera.camera.subjectLostInView
import com.lumi.camera.guidance.*
import com.lumi.camera.shotplan.*
import org.junit.Assert.*
import org.junit.Test

class Round7Wave1TrackingTest {
    private val lens = Lens(1.0, 1.0, .5, .5)
    private val source = Observation(0L, Pose(1.0, 0.0, 0.0, 0.0), lens, null)
    private val geometry = FrameGeometry(Extent(128, 128), Crop(0, 0, 128, 128), 0)
    private val frame = SceneFrame(0L, 0L, geometry, source, null, null)
    private val wall = SubjectPixels(128, 128, IntArray(128 * 128) { 0x808080 })
    private val cup = DetectedObject(FaceBox(.30, .35, .50, .65), "cup", "杯子", false, .92f)
    private val picked = SubjectCandidates.build(emptyList(), emptyList(), detectedObjects = listOf(cup)).single()
    private fun frameAt(ns: Long) = frame.copy(sequence = ns, capturedNs = ns, observation = source.copy(timeNs = ns))

    @Test fun c1OneSecondOldButtonSwitchesFromUniqueCurrentDetectionWithin250ms() {
        val selection = CandidateSelection(picked, source, emptySet(), geometry)
        val fresh = frameAt(1_000_000_000L)
        val detections = listOf(cup.copy(box = FaceBox(.32,.35,.52,.65)))
        val newChoices = SubjectCandidates.build(emptyList(), emptyList(), detectedObjects = detections,
            forReconfirmation = true)
        val resolved = selection.resolve(fresh, newChoices, fresh.capturedNs)!!
        var guideId = 7
        assertTrue(selection.confirm(fresh, listOf(resolved.copy(userPicked = true)), fresh.capturedNs + 250_000_000L) {
            guideId = 8
            true
        })
        assertEquals(8, guideId)
    }

    @Test fun c1StaleMissingAndIndistinguishableDetectionsPreserveGuideId() {
        val selection = CandidateSelection(picked, source, emptySet(), geometry)
        val fresh = frameAt(1_000_000_000L)
        val second = cup.copy(box = FaceBox(.31,.35,.51,.65))
        val ambiguous = SubjectCandidates.build(emptyList(), emptyList(), detectedObjects = listOf(cup, second),
            forReconfirmation = true)
        assertEquals(2, ambiguous.size)
        var guideId = 7
        var switches = 0
        fun trySelection(scene: SceneFrame, choices: List<SubjectCandidate>, now: Long) =
            selection.confirm(scene, choices.map { it.copy(userPicked = true) }, now) {
                switches++
                guideId = 8
                true
            }
        assertFalse(trySelection(fresh, ambiguous, fresh.capturedNs))
        assertFalse(trySelection(fresh, emptyList(), fresh.capturedNs))
        assertFalse(trySelection(fresh, listOf(picked), fresh.capturedNs + 250_000_001L))
        assertFalse(trySelection(frame, listOf(picked), fresh.capturedNs))
        assertEquals(7, guideId)
        assertEquals(0, switches)
    }

    private val a = TrackedFace(11, FaceBox(.32,.18,.42,.28))
    private val b = TrackedFace(22, FaceBox(.48,.18,.56,.25))
    private val bodies = listOf(FaceBox(.12,.10,.70,.95), FaceBox(.36,.12,.65,.80))
    private fun people(faces: List<TrackedFace>, boxes: List<FaceBox>, tap: Uv, probe: (Uv) -> ForegroundMask?) =
        SubjectCandidates.build(faces.map { it.box }, emptyList(), tap,
            boxes.map { DetectedObject(it, "person", "人物", true, .95f) }, trackedFaces = faces, probe = probe)
            .single { it.userPicked }

    @Test fun c2UniqueFaceWinsOverSmallerBodyRegardlessOfOrderAndMirror() {
        for (mirror in listOf(false, true)) for (reverse in listOf(false, true)) {
            fun mapped(box: FaceBox) = if (mirror) FaceBox(1-box.right, box.top, 1-box.left, box.bottom) else box
            val faces = listOf(a, b).map { it.copy(box = mapped(it.box)) }
            val boxes = bodies.map(::mapped)
            val tap = Uv(if (mirror) .63 else .37, .22)
            val target = people(if (reverse) faces.reversed() else faces, if (reverse) boxes.reversed() else boxes,
                tap) { error("unique face should bypass segmentation") }
            assertEquals(11, target.associatedTrackingId)
        }
        assertEquals(11, people(listOf(a), listOf(bodies.first()), Uv(.25,.7)) { error("single hit") }.associatedTrackingId)
    }

    @Test fun c2OverlappingBodiesNeedUnambiguousForegroundWhenNoFaceIsHit() {
        val tap = Uv(.49,.60)
        assertTrue(people(listOf(a,b), bodies, tap) { null }.syntheticTap)
        val box = bodies.last()
        val owner = people(listOf(a,b), bodies, tap) { seed ->
            ForegroundMask.at(100, 100, ByteArray(10000) { i ->
                if ((i % 100 + .5)/100 in box.left..box.right && (i / 100 + .5)/100 in box.top..box.bottom) 0 else -1
            }, seed)
        }
        assertEquals(22, owner.associatedTrackingId)
    }

    private fun outline(box: FaceBox) = SubjectOutline.instantBox(source,
        SelectedSubject.fromBox("杯子", false, box, box.center), wall)!!

    @Test fun c3SameCandidateRebasesMovedCenterAndSeedsNewTracker() {
        val old = outline(cup.box)
        val next = outline(FaceBox(.34,.35,.52,.65))
        val live = source.copy(timeNs = 1_000_000_000L)
        val shift = TrackedShift(.58 - old.bounds.center.x, 0.0, lens, live.timeNs, true, 1.10)
        val transferred = reanchorShift(2, 2, old, next, live, shift, live.timeNs)!!
        val tracker = SubjectTracker.forGuidance(next, wall, false, "杯子")
        tracker.seed(transferred)
        val after = tracker.track(live, wall)
        assertEquals(.58, next.bounds.center.x + after.dx, .02)
        assertEquals(1.10, after.scale, .001)
        assertEquals(shift.timeNs, after.timeNs)
    }

    @Test fun c3AnotherCandidateWaitsForItsOwnFirstCurrentMatch() {
        val live = frameAt(1_000_000_000)
        val old = outline(cup.box)
        val next = outline(FaceBox(.70,.40,.90,.70))
        val shift = TrackedShift(.18, 0.0, lens, live.capturedNs, true)
        assertNull(reanchorShift(1, 2, old, next, live.observation, shift, live.capturedNs))
        assertNull(reanchorShift(1, 1, old, next, live.observation, shift, live.capturedNs + 250_000_001L))
        val pending = TrackingSubject(live.subjectGeneration, SubjectTracker.forGuidance(next, wall, false, "杯子"))
        val incoming = live.copy(refinement = pending)
        assertNull(incoming.currentRefinement(pending))
        assertNull(incoming.copy(refinementShift = shift.copy(matched = false)).currentRefinement(pending))
        assertNull(incoming.copy(refinementShift = shift.copy(timeNs = 0)).currentRefinement(pending))
        val own = shift.copy(dx = -.02)
        val measured = incoming.copy(refinementShift = own)
        assertNull(measured.currentRefinement(pending.copy()))
        assertEquals(.78, next.bounds.center.x + measured.currentRefinement(pending)!!.dx, .01)
    }

    @Test fun c4UniformTemplateUsesLowFrequencyDetectionAndTimesOutWithoutReady() {
        val outline = outline(cup.box)
        assertNull(SubjectTracker.from(outline, wall, false, "杯子"))
        val recovery = SubjectTracker.forGuidance(outline, wall, false, "杯子")
        assertTrue(recovery.needsDetection)
        assertTrue(CompositionAnalyzer.RELOCATION_INTERVAL_NS in 1L..1_000_000_000L)
        for (i in 0..25) {
            val current = source.copy(timeNs = i * 60_000_000L)
            val shift = recovery.track(current, wall)
            val verified = recovery.reconfirmWithDetections(current, emptyList(), shift)
            assertFalse(verified.matched)
            assertFalse(captureReadiness(PoseGuide(Uv.CENTER, true), current.timeNs,
                verified.takeIf { it.matched }?.timeNs, null, null, null, false).ready)
            assertEquals(i >= 20, subjectLostInView(true, 0, current.timeNs))
        }
    }

    @Test fun c4FreshUniqueDetectionRecoversOnSameTrackerAndExpiresWithoutRenewal() {
        val outline = outline(cup.box)
        val recovery = SubjectTracker.forGuidance(outline, wall, false, "杯子")
        val current = source.copy(timeNs = 2_000_000_000L)
        val estimate = recovery.track(current, wall)
        val moved = cup.copy(box = FaceBox(.35,.35,.55,.65))
        assertFalse(recovery.reconfirmWithDetections(current, listOf(moved, moved), estimate).matched)
        val restored = recovery.reconfirmWithDetections(current, listOf(moved), estimate)
        assertTrue(restored.matched)
        assertEquals(.45, outline.bounds.center.x + restored.dx, .01)
        assertTrue(captureReadiness(PoseGuide(Uv.CENTER, true), current.timeNs, restored.timeNs, null, null, null, false).ready)
        assertFalse(recovery.track(current.copy(timeNs = current.timeNs + 250_000_001L), wall).matched)
    }
}
