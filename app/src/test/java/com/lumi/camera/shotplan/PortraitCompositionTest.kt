package com.lumi.camera.shotplan

import com.lumi.camera.vision.LowerBodyEvidence
import com.lumi.camera.vision.CaptureAxes
import com.lumi.camera.camera.Crop
import com.lumi.camera.camera.Extent
import com.lumi.camera.camera.FrameGeometry
import com.lumi.camera.guidance.Lens
import com.lumi.camera.guidance.Observation
import com.lumi.camera.guidance.Pose
import com.lumi.camera.guidance.Uv
import com.lumi.camera.vision.DetectedObject
import com.lumi.camera.vision.FaceBox
import com.lumi.camera.vision.SceneFrame
import com.lumi.camera.vision.SubjectOutline
import com.lumi.camera.vision.SubjectPixels
import com.lumi.camera.vision.TrackedFace
import org.junit.Assert.*
import org.junit.Test

class PortraitCompositionTest {
    private val box = FaceBox(0.455, 0.395, 0.585, 0.780)
    private val observation = Observation(100, Pose(1.0, 0.0, 0.0, 0.0), Lens(1.0, 1.0, 0.5, 0.5), null)
    private val frame = SceneFrame(1, 100, FrameGeometry(Extent(200, 200), Crop(0, 0, 200, 200), 0),
        observation, null, null)
    private val pixels = SubjectPixels(200, 200, IntArray(200 * 200) { 0x998877 })

    private fun candidates(score: Float = 0.90f) = SubjectCandidates.build(emptyList(), emptyList(),
        detectedObjects = listOf(DetectedObject(box, "person", "人物", true, score)))

    private fun advice(preset: CompositionPreset, stops: List<Float> = listOf(1f, 2f), picks: List<SubjectCandidate> = candidates()) =
        OnDeviceCompositionAdvisor.advise(frame, picks, preset, 1f, stops)!!

    private fun backdrop(detailUntil: Int = 200, skyline: Int = 50) =
        SubjectPixels(200, 200, IntArray(40_000) {
            val x = it % 200
            val luma = when {
                it / 200 < skyline -> 206
                x < detailUntil -> 64 + x % 64
                else -> 100
            }
            (luma shl 16) or 0x8080
        })

    @Test fun landscapeBalancesHorizonAndPersonWithoutPunchingInAcrossRotations() {
        for (turn in 0..3) {
            val axes = CaptureAxes(turn)
            val scene = frame.copy(pixels = backdrop().rotated(axes.inverse), axes = axes)
            val person = axes.inverse.candidate(candidates().first())
            val plan = OnDeviceCompositionAdvisor.advise(scene, listOf(person), CompositionPreset.AUTO, 1f, listOf(1f,2f))!!
            assertEquals(CompositionChoice.SCENIC_PORTRAIT, plan.choice)
            assertNull(plan.suggestedZoom)
            val target = axes.point(plan.framing.desired(person.box, plan.choice))
            assertEquals(.52, target.x, .001)
            assertEquals(1.0/3, .25 + target.y - .5875, .01)
            assertTrue(plan.framing.safe(observation, person.box, plan.choice!!, 1.0))
        }
    }

    @Test fun seamsClutterAndHeadIntersectionsDoNotJustifyKeepingASmallPortrait() {
        for (image in listOf(backdrop(0), backdrop(85), backdrop(skyline = 76))) {
            val plan = OnDeviceCompositionAdvisor.advise(frame.copy(pixels = image), candidates(),
                CompositionPreset.AUTO, 1f, listOf(1f,2f))!!
            assertEquals(2f, plan.suggestedZoom)
        }
        val symmetry = OnDeviceCompositionAdvisor.advise(frame.copy(pixels = backdrop()), candidates(),
            CompositionPreset.SYMMETRY, 1f, listOf(1f,2f))!!
        assertEquals(CompositionChoice.CENTER, symmetry.choice)
        assertNull(symmetry.framing.anchors?.scenicCenter)
    }

    @Test fun environmentalKeepSurvivesCloudMeasurementWithoutAddingZoom() {
        val scene = frame.copy(pixels = backdrop())
        val fields = mapOf("candidate" to 1, "choice" to "keep", "reason" to "保留远景")
        val plan = (Recommendation.evaluateCandidate(fields, candidates()) as PlanResult.Accepted).value
        val outline = SubjectOutline.instantBox(observation, plan.subject, scene.pixels!!)!!
        val measured = plan.withAnchors(scene, outline, autoPortrait = true)
            .withMeasuredBounds(outline.bounds, autoPortrait = true, zoomStops = listOf(1f,2f))
        assertEquals(CompositionChoice.KEEP, measured.choice)
        assertNull(measured.suggestedZoom)
        val plain = plan.withAnchors(frame, outline, autoPortrait = true)
            .withMeasuredBounds(outline.bounds, autoPortrait = true, zoomStops = listOf(1f,2f))
        assertEquals(2f, plain.suggestedZoom)
    }

    @Test fun environmentalGazeUsesTheMirroredViewAndDoesNotAdoptAGroup() {
        val face = FaceBox(.49, .40, .55, .48)
        val person = candidates().first().copy(associatedFace = face, headEulerAngleY = 30f)
        val scene = frame.copy(pixels = backdrop(), faces = listOf(face))
        assertTrue(portraitBackdrop(scene, person, box)!!.x < .5)
        assertTrue(portraitBackdrop(scene.copy(geometry = frame.geometry.copy(mirrored = true)), person, box)!!.x > .5)
        assertNull(portraitBackdrop(scene, person.copy(isGroup = true), box))
        assertNull(portraitBackdrop(scene.copy(faces = emptyList()), person, box))
    }

    @Test fun smallLowPortraitUsesSafeZoomAndReducesHeadroom() {
        val plan = advice(CompositionPreset.AUTO, listOf(1f, 3f, 2f))
        assertEquals(2f, plan.suggestedZoom)
        val desiredTop = box.top - (plan.aimPoint.y - 0.5)
        assertTrue("Initial headroom $desiredTop", desiredTop < box.top)
        val height = (box.bottom - box.top) * 2
        val zoomed = CompositionChoice.desiredCenterFor(box, plan.choice, (box.right - box.left) * 2, height)
        assertTrue(zoomed.y - height / 2 in 0.05..box.top)
        assertTrue(zoomed.y + height / 2 <= 0.95)
        assertNull(advice(CompositionPreset.AUTO, listOf(1f, 3f)).suggestedZoom)
        assertNull(advice(CompositionPreset.AUTO, listOf(1f)).suggestedZoom)
    }

    @Test fun explicitScenicKeepsTheOriginalFraming() {
        val plan = advice(CompositionPreset.SCENIC_SPACE)
        assertEquals(CompositionChoice.SCENIC_PORTRAIT, plan.choice)
        assertEquals(0.4475, box.top - (plan.aimPoint.y - 0.5), 1e-6)
        assertNull(plan.suggestedZoom)

        val auto = advice(CompositionPreset.AUTO)
        val outline = SubjectOutline.instantBox(observation, auto.subject, pixels)
        val lock = (RememberedComposition.recommended(frame, auto, outline) as PlanResult.Accepted).value
        val scenic = lock.withPreset(PresetSelection(CompositionPreset.SCENIC_SPACE), observation.pose, observation.lens, null)
        assertEquals(CompositionChoice.SCENIC_PORTRAIT, scenic.choice)
        assertNull(scenic.suggestedZoom)
        assertEquals(2f, scenic.withPreset(PresetSelection(), observation.pose, observation.lens, null).suggestedZoom)
    }

    @Test fun measuredCloudTargetCannotIncreaseHeadroomInAuto() {
        val fields = mapOf("candidate" to 1, "choice" to "lower_third", "reason" to "留出天空")
        val plan = (Recommendation.evaluateCandidate(fields, candidates()) as PlanResult.Accepted).value
        val corrected = plan.withMeasuredBounds(box, autoPortrait = true, zoomStops = listOf(1f, 2f))
        assertEquals(CompositionChoice.CENTER, corrected.choice)
        assertEquals(2f, corrected.suggestedZoom)
        assertTrue(corrected.aimPoint.y >= 0.5)
        assertEquals(CompositionChoice.LOWER_THIRD, plan.withMeasuredBounds(box).choice)
    }

    @Test fun leadingFrameKeepsItsCaptureTargetOnAStationaryFrame() {
        for ((left, top) in listOf(0.4 to 0.25, 0.4 to 0.40, 0.2 to 0.48)) {
            val b = FaceBox(left, top, left + 0.2, top + 0.35)
            val selected = SelectedSubject.fromBox("杯子", false, b, Uv(left + 0.1, top + 0.15))
            val outline = SubjectOutline.instantBox(observation, selected, pixels)!!
            val aim = CompositionChoice.aimPointFor(outline.bounds, CompositionChoice.LEADING_FRAME)
            if (left == 0.4) assertEquals(Uv.CENTER, aim) else assertNotEquals(Uv.CENTER, aim)
            val plan = Recommendation.offline(aim, "对称", selected, CompositionChoice.LEADING_FRAME)
            val lock = (RememberedComposition.recommended(frame, plan, outline) as PlanResult.Accepted).value
            assertEquals(0.0, lock.observation.pose.degreesTo(lock.targetFor(observation.pose, observation.lens, null).pose), 1e-5)
        }
    }

    @Test fun facelessDetectedBodyKeepsCandidateIdentityThroughOfflinePlan() {
        val plan = advice(CompositionPreset.AUTO)
        assertEquals(candidates().single().id, plan.candidateId)
        val outline = SubjectOutline.instantBox(observation, plan.subject, pixels)
        val lock = (RememberedComposition.recommended(frame, plan, outline) as PlanResult.Accepted).value
        assertEquals(RememberedComposition.BODY_OUTLINE_ID, lock.backgroundSource.subject!!.id)
        assertEquals(plan.candidateId, plan.withMeasuredBounds(outline!!.bounds).candidateId)
        assertTrue(lock.outline!!.person)
    }

    @Test fun selectedPersonKeepsTheirFaceWhenAnotherFaceOverlapsTheBodyBox() {
        val ownFace = FaceBox(0.45, 0.24, 0.55, 0.35)
        val bystander = FaceBox(0.32, 0.40, 0.55, 0.62)
        val people = listOf(ownFace, bystander)
        val body = DetectedObject(FaceBox(0.30, 0.18, 0.68, 0.84), "person", "人物", true, 0.9f)
        val picks = SubjectCandidates.build(people, emptyList(), Uv(0.50, 0.29), listOf(body))
        val source = frame.copy(faces = people, trackedFaces = listOf(TrackedFace(7, ownFace), TrackedFace(8, bystander)))
        val plan = OnDeviceCompositionAdvisor.advise(source, picks, CompositionPreset.AUTO, 1f, listOf(1f, 2f))!!
        val outline = SubjectOutline.instantBox(observation, plan.subject, pixels)
        val lock = (RememberedComposition.recommended(source, plan, outline) as PlanResult.Accepted).value
        assertEquals(7, lock.backgroundSource.subject!!.id)
        assertEquals(ownFace, plan.candidate!!.associatedFace)
        assertTrue(lock.groupFaceIds.isEmpty())
        assertEquals(listOf(ownFace), lock.meteringFaces(observation, source.trackedFaces))
        assertTrue(lock.meteringFaces(observation, listOf(TrackedFace(8, bystander))).isEmpty())
    }

    @Test fun slowDetectorSnapshotProducesAnOfflinePlanBeforeDeadline() {
        for (latency in listOf(251_000_000L, 500_000_000L)) {
            val requests = RecommendationRequests()
            val token = requests.begin(observation.timeNs)
            val pending = PendingRecommendationFrame()
            pending.await(token)
            assertTrue(pending.claim(token, frame.capturedNs, frame.capturedNs))
            val finished = frame.capturedNs + latency
            assertTrue(requests.acceptsSnapshot(token, frame.capturedNs, finished))
            val advice = advice(CompositionPreset.AUTO)
            val target = (RememberedComposition.recommended(frame, advice,
                SubjectOutline.instantBox(observation, advice.subject, pixels)) as PlanResult.Accepted).value
            assertTrue(target.isOfflineBaseline)
            assertNull(target.readinessEvidence(finished, null))
        }
    }

    @Test fun explicitCandidateRejectsLowConfidenceAndWrongIdsEvenWhenTheCloudIsCertain() {
        val tapped = candidates().single().copy(id = 1, userPicked = true)
        val people = listOf(tapped, tapped.copy(id = 3, userPicked = false))
        fun eval(id: Int, confidence: Double) = Recommendation.evaluateCandidate(
            mapOf("candidate" to id, "choice" to "keep", "reason" to "人物居中", "confidence" to confidence), people)
        assertTrue(eval(1, 0.20) is PlanResult.Rejected)
        assertTrue(eval(3, 0.20) is PlanResult.Rejected)
        assertTrue(eval(3, 0.98) is PlanResult.Rejected)
        assertTrue(eval(1, 0.98) is PlanResult.Accepted)
    }

    @Test fun freshPassReidentifiesPersonByFaceIdAndRejectsOldObjectSeed() {
        val face = FaceBox(0.20, 0.3, 0.30, 0.4)
        val first = frame.copy(trackedFaces = listOf(TrackedFace(7, face)))
        val candidate = SubjectCandidates.build(listOf(face), emptyList()).single()
        val selection = CandidateSelection(candidate, observation, CandidateSelection.memberIds(candidate, first), frame.geometry)
        val moved = FaceBox(0.6, 0.3, 0.7, 0.4)
        val current = first.copy(observation = observation.copy(timeNs = observation.timeNs + 4_000_000_000L),
            trackedFaces = listOf(TrackedFace(7, moved), TrackedFace(9, face)))
        val choices = SubjectCandidates.build(listOf(face, moved), emptyList())
        assertEquals(moved, selection.resolve(current, choices)?.associatedFace)
        assertNull(selection.resolve(current.copy(trackedFaces = listOf(TrackedFace(9, face))), choices))
        val obj = candidate.copy(person = false, label = "花瓶")
        val objectSelection = CandidateSelection(obj, observation, emptySet(), frame.geometry)
        assertNull(objectSelection.resolve(current, listOf(obj)))
        assertNull(objectSelection.resolve(first.copy(observation = observation.copy(
            pose = com.lumi.camera.guidance.Pose(0.0, 0.0, 1.0, 0.0))), listOf(obj)))
    }

    @Test fun lowAngleRequiresVisibleKneesAndAnklesWithRoomBelowThem() {
        val face = FaceBox(0.42, 0.20, 0.52, 0.30)
        val body = FaceBox(0.3, 0.18, 0.6, 0.88)
        val scene = frame.copy(faces = listOf(face), box = face, trackedFaces = listOf(TrackedFace(7, face)))
        fun plan(legs: LowerBodyEvidence?) = OnDeviceCompositionAdvisor.advise(scene,
            SubjectCandidates.build(listOf(face), emptyList(), poseBodyBox = body.takeIf { legs != null }, legs = legs),
            CompositionPreset.LOW_ANGLE, 1f, emptyList())!!
        assertEquals(CompositionChoice.CENTER, plan(null).choice)
        for (evidence in listOf(LowerBodyEvidence(true, false, 0.10),
            LowerBodyEvidence(false, true, 0.10), LowerBodyEvidence(true, true, 0.01))) {
            assertEquals(CompositionChoice.CENTER, plan(evidence).choice)
        }
        assertEquals(CompositionChoice.LOW_ANGLE_TALL, plan(LowerBodyEvidence(true, true, 0.10)).choice)
        val crossed = scene.copy(lumaStats = com.lumi.camera.camera.LumaStats(140, 0, 0,
            headLine = com.lumi.camera.vision.HeadLine.CHECK))
        val horizon = OnDeviceCompositionAdvisor.advise(crossed, SubjectCandidates.build(listOf(face), emptyList()),
            CompositionPreset.SCENIC_SPACE, 1f, emptyList())!!
        assertEquals(DirectorCue.HEAD_HORIZON, horizon.directorCue)
        val half = plan(null)
        val lock = (RememberedComposition.recommended(scene, half,
            SubjectOutline.instantBox(observation, half.subject, pixels)) as PlanResult.Accepted).value
        assertEquals(CompositionChoice.CENTER, lock.withPreset(PresetSelection(CompositionPreset.LOW_ANGLE),
            observation.pose, observation.lens, null).choice)
    }

    @Test fun missingOutlineWeakDetectionAndUnconfirmedPersonRemainRejected() {
        val valid = advice(CompositionPreset.AUTO)
        val outline = SubjectOutline.instantBox(observation, valid.subject, pixels)
        assertEquals(PlanResult.Rejected(PlanProblem.UNCONFIRMED_OUTLINE), RememberedComposition.recommended(frame, valid, null))
        val weak = advice(CompositionPreset.AUTO, picks = candidates(0.40f))
        val unsupported = advice(CompositionPreset.AUTO, picks = listOf(candidates().single().copy(detectedBody = false)))
        val unrelated = SelectedSubject.fromBox("路人", true, FaceBox(0.15, 0.10, 0.3, 0.70), Uv(0.2, 0.3))
        val wrongOutline = SubjectOutline.instantBox(observation, unrelated, pixels)
        val rejected = PlanResult.Rejected(PlanProblem.UNCONFIRMED_FACE)
        assertEquals(rejected, RememberedComposition.recommended(frame, weak, outline))
        assertEquals(rejected, RememberedComposition.recommended(frame, unsupported, outline))
        assertEquals(rejected, RememberedComposition.recommended(frame, valid, wrongOutline))
        assertNull(OnDeviceCompositionAdvisor.advise(frame, emptyList(), CompositionPreset.AUTO, 1f, emptyList()))
    }
}
