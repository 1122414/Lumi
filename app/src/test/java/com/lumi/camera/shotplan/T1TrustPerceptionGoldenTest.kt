package com.lumi.camera.shotplan

import com.lumi.camera.guidance.Lens
import com.lumi.camera.guidance.Observation
import com.lumi.camera.guidance.Pose
import com.lumi.camera.guidance.PoseGuidance
import com.lumi.camera.guidance.Uv
import com.lumi.camera.observability.DiscomfortTag
import com.lumi.camera.observability.LumiTelemetry
import com.lumi.camera.vision.CocoLabels
import com.lumi.camera.vision.DetectedObject
import com.lumi.camera.vision.FaceBox
import com.lumi.camera.vision.SceneFrame
import com.lumi.camera.camera.Crop
import com.lumi.camera.camera.Extent
import com.lumi.camera.camera.FrameGeometry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.cos
import kotlin.math.sin

class T1TrustPerceptionGoldenTest {

    @Test
    fun phase0TelemetryTracksTrustMetricsAndDiscomfortTags() {
        LumiTelemetry.reset()
        LumiTelemetry.recordAiTriggered(launchedOfflineBaseline = true)
        LumiTelemetry.recordAiTriggered(launchedOfflineBaseline = true)
        LumiTelemetry.recordFirstAdviceLatency(120L)
        LumiTelemetry.recordFirstAdviceLatency(240L)
        LumiTelemetry.recordAnalysisFrameLatency(22L)
        LumiTelemetry.recordAnalysisFrameLatency(38L)
        LumiTelemetry.recordSubjectReselected()
        LumiTelemetry.recordTrackingLost()
        LumiTelemetry.addGuidanceActiveDuration(60_000L)
        LumiTelemetry.recordDiscomfort(DiscomfortTag.WRONG_SUBJECT)
        LumiTelemetry.recordDiscomfort(DiscomfortTag.IMAGE_QUALITY)

        val snap = LumiTelemetry.snapshot()
        assertEquals(50, snap.subjectReselectRatePct)
        assertEquals(1.0, snap.trackingLostPerMin!!, 0.05)
        assertEquals(2, snap.totalDiscomfortCount)
        assertTrue(snap.firstAdviceP50Ms!! <= 240L)
        assertTrue(snap.analysisFrameP95Ms!! <= 45L)
        val report = snap.detailedReport()
        assertTrue(report.contains("选错主体:1"))
        assertTrue(report.contains("画质不如自带:1"))
        assertTrue(report.contains("分析帧耗时"))
    }

    @Test
    fun phase1DetectsFacelessBackViewPersonAndChineseCocoObjects() {
        val backPerson = DetectedObject(
            box = FaceBox(0.30, 0.15, 0.65, 0.90),
            categoryEn = "person",
            labelZh = CocoLabels.toZh("person"),
            isPerson = true,
            score = 0.82f,
        )
        val cat = DetectedObject(
            box = FaceBox(0.68, 0.55, 0.92, 0.85),
            categoryEn = "cat",
            labelZh = CocoLabels.toZh("cat"),
            isPerson = false,
            score = 0.77f,
        )
        // Unlabeled ML Kit box overlapping the cat should be deduped in favor of labeled "猫".
        val mlkitOverlap = FaceBox(0.69, 0.56, 0.91, 0.84)

        val candidates = SubjectCandidates.build(
            faces = emptyList(),
            objects = listOf(mlkitOverlap),
            detectedObjects = listOf(backPerson, cat),
        )

        assertEquals(2, candidates.size)
        assertEquals("人物", candidates[0].label)
        assertTrue(candidates[0].person)
        assertEquals(0.90, candidates[0].box.bottom, 0.01)
        assertEquals("猫", candidates[1].label)
        assertFalse(candidates[1].person)
    }

    @Test
    fun phase1AssociatesFaceToRealBodyBoxAndRefinesWithPose() {
        val face = FaceBox(0.42, 0.18, 0.54, 0.30)
        val mpBody = DetectedObject(
            box = FaceBox(0.32, 0.14, 0.64, 0.88),
            categoryEn = "person",
            labelZh = "人物",
            isPerson = true,
            score = 0.88f,
        )
        val poseBody = FaceBox(0.34, 0.12, 0.62, 0.92)

        val candidates = SubjectCandidates.build(
            faces = listOf(face),
            objects = emptyList(),
            detectedObjects = listOf(mpBody),
            poseBodyBox = poseBody,
        )

        assertEquals(1, candidates.size)
        assertEquals("人物", candidates[0].label)
        assertEquals(0.92, candidates[0].box.bottom, 0.01)
    }

    @Test
    fun phase1CandidateZeroCloudCorrectionAndGuardrailFallback() {
        val c1 = SubjectCandidate(
            id = 1,
            label = "杯子",
            person = false,
            box = FaceBox(0.10, 0.50, 0.30, 0.80),
            seed = Uv(0.20, 0.65),
        )
        // Valid candidate=0 correction pointing to a real subject missed by on-device detector.
        val validCorrection = mapOf(
            "candidate" to 0,
            "subject" to mapOf(
                "name" to "小猫",
                "kind" to "object",
                "box" to listOf(550, 400, 820, 760),
                "point" to listOf(680, 580),
            ),
            "choice" to "right_third",
            "reason" to "小猫右三分留白",
            "confidence" to 0.9,
        )
        val accepted = Recommendation.evaluateCandidate(validCorrection, listOf(c1))
        assertTrue(accepted is PlanResult.Accepted)
        val rec = (accepted as PlanResult.Accepted).value
        assertNull(rec.candidateId)
        assertEquals("小猫", rec.subject.name)

        // Hallucinated full-frame free box (area > 0.92) must fall back to candidate #1.
        val hallucinated = mapOf(
            "candidate" to 0,
            "subject" to mapOf(
                "name" to "整张图",
                "kind" to "object",
                "box" to listOf(5, 5, 995, 995),
                "point" to listOf(500, 500),
            ),
            "choice" to "center",
            "reason" to "居中平衡",
            "confidence" to 0.8,
        )
        val guarded = Recommendation.evaluateCandidate(hallucinated, listOf(c1))
        assertTrue(guarded is PlanResult.Accepted)
        assertEquals(1, (guarded as PlanResult.Accepted).value.candidateId)
    }

    @Test
    fun phase2SoftTimeoutIs4500Ms() {
        val requests = RecommendationRequests()
        val token = requests.begin(1_000_000_000L)
        assertEquals(4_500_000_000L, token.deadlineNs - token.startedNs)
    }

    @Test
    fun phase2ReadyStateHysteresisPreventsBoundaryFlicker() {
        val identity = Pose(1.0, 0.0, 0.0, 0.0)
        val lens = Lens(1.0, 1.0, 0.5, 0.5)
        val target = Observation(0L, identity, lens, null)
        val guidance = PoseGuidance(target)

        // Hold steady at 0 deg with realistic 100ms frame steps for > 600ms to enter ready.
        var last = guidance.update(identity, lens, 100_000_000L)
        for (tMs in 200L..900L step 100L) {
            last = guidance.update(identity, lens, tMs * 1_000_000L)
        }
        assertTrue(last.ready)

        // Drift to 2.4 deg (between READY_ANGLE_DEG=2.0 and READY_EXIT_ANGLE_DEG=3.0) -> stays ready!
        val rad24 = Math.toRadians(2.4) / 2.0
        val pose24 = Pose(cos(rad24), 0.0, sin(rad24), 0.0)
        val stillReady = guidance.update(pose24, lens, 1_000_000_000L)
        assertTrue(stillReady.ready)

        // Drift to 3.6 deg (> READY_EXIT_ANGLE_DEG=3.0) -> cleanly exits ready.
        val rad36 = Math.toRadians(3.6) / 2.0
        val pose36 = Pose(cos(rad36), 0.0, sin(rad36), 0.0)
        val exited = guidance.update(pose36, lens, 1_100_000_000L)
        assertFalse(exited.ready)
    }

    @Test
    fun phase3SuppressesLowConfidenceNoiseInsteadOfFabricatingRing() {
        val noise = SubjectCandidate(
            id = 1,
            label = "物体",
            person = false,
            box = FaceBox(0.3, 0.3, 0.6, 0.6),
            seed = Uv(0.45, 0.45),
            confidence = 0.25f,
        )
        val geom = FrameGeometry(Extent(640, 480), Crop(0, 0, 640, 480), 90, false)
        val obs = Observation(0L, Pose(1.0, 0.0, 0.0, 0.0), Lens(1.0, 1.0, 0.5, 0.5), null)
        val frame = SceneFrame(1L, 0L, geom, obs, null, null)

        val advice = OnDeviceCompositionAdvisor.advise(
            frame = frame,
            candidates = listOf(noise),
            preset = CompositionPreset.AUTO,
            currentZoom = 1f,
            zoomStops = listOf(1f, 2f),
            tapUv = null,
        )
        assertNull(advice)
    }

    @Test
    fun oversizedMonitorBackgroundIsFilteredSoForegroundCartoonObjectWins() {
        // Reproduces 10:42:02 & 10:42:17 device logs where an 88%-area "屏幕" box drowned out the foreground subject.
        val fullScreenMonitor = DetectedObject(
            box = FaceBox(0.0, 0.012, 0.983, 0.910),
            categoryEn = "tv",
            labelZh = CocoLabels.toZh("tv"),
            isPerson = false,
            score = 0.72f,
        )
        val mediumMonitor = DetectedObject(
            box = FaceBox(0.10, 0.10, 0.75, 0.75), // area = 0.4225 <= 0.58, still background surface -> priority 0
            categoryEn = "tv",
            labelZh = CocoLabels.toZh("tv"),
            isPerson = false,
            score = 0.80f,
        )
        val cartoonGirl = FaceBox(0.245, 0.397, 0.653, 0.609)

        val candidates1 = SubjectCandidates.build(
            faces = emptyList(),
            objects = listOf(cartoonGirl),
            detectedObjects = listOf(fullScreenMonitor),
        )
        assertEquals(1, candidates1.size)
        assertEquals("物体", candidates1[0].label)
        assertEquals(0.245, candidates1[0].box.left, 0.01)

        val candidates2 = SubjectCandidates.build(
            faces = emptyList(),
            objects = listOf(cartoonGirl),
            detectedObjects = listOf(mediumMonitor),
        )
        // Even a smaller monitor (priority 0) must rank below the foreground subject (priority 1).
        assertEquals("物体", candidates2[0].label)
        assertEquals("屏幕", candidates2[1].label)
    }

    @Test
    fun fallbackPromptContainsNoCopyableHardcodedBoxCoordinates() {
        assertFalse(ChatProtocol.prompt.contains("[180,230,490,810]"))
        assertFalse(ChatProtocol.prompt.contains("\"玩偶\""))
    }
}
