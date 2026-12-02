package com.lumi.camera.shotplan

import com.lumi.camera.guidance.Uv
import com.lumi.camera.vision.FaceBox
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PoseCatalogTest {
    private val personCandidate = SubjectCandidate(
        id = 1,
        label = "人物",
        person = true,
        box = FaceBox(0.35, 0.22, 0.65, 0.80),
        seed = Uv(0.50, 0.45),
    )

    private val objectCandidate = SubjectCandidate(
        id = 1,
        label = "咖啡杯",
        person = false,
        box = FaceBox(0.35, 0.30, 0.65, 0.70),
        seed = Uv(0.50, 0.50),
    )

    @Test
    fun allGroupsAndScenesReturnValidPosesAndCycleWithWrapAround() {
        for (group in PoseSubjectGroup.entries) {
            for (scene in PoseScene.entries) {
                val list = PoseCatalog.posesFor(group, scene)
                assertTrue("Expected non-empty poses for $group / $scene", list.isNotEmpty())
                val first = PoseCatalog.pick(group, scene, 0)
                val wrapped = PoseCatalog.pick(group, scene, list.size)
                val negative = PoseCatalog.pick(group, scene, -1)
                assertEquals(first, wrapped)
                assertEquals(list.last(), negative)
                assertTrue(first.cue.isNotBlank())
            }
        }
    }

    @Test
    fun femaleAndMaleCuesDifferAcrossEveryScene() {
        for (scene in PoseScene.entries) {
            val femaleCues = PoseCatalog.posesFor(PoseSubjectGroup.FEMALE, scene).map { it.cue }.toSet()
            val maleCues = PoseCatalog.posesFor(PoseSubjectGroup.MALE, scene).map { it.cue }.toSet()
            assertTrue(femaleCues.isNotEmpty())
            assertTrue(maleCues.isNotEmpty())
            assertNotEquals("Female and male cues should differ in $scene", femaleCues, maleCues)
        }
    }

    @Test
    fun inferSceneMapsCameraContextAccurately() {
        assertEquals(
            PoseScene.SELFIE,
            PoseCatalog.inferScene(front = true, faceBox = null, zoomRatio = 1f, meanLuma = 140),
        )
        assertEquals(
            PoseScene.PORTRAIT_CLOSEUP,
            PoseCatalog.inferScene(
                front = false,
                faceBox = FaceBox(0.35, 0.20, 0.65, 0.46),
                zoomRatio = 1f,
                meanLuma = 140,
            ),
        )
        assertEquals(
            PoseScene.PORTRAIT_CLOSEUP,
            PoseCatalog.inferScene(front = false, faceBox = null, zoomRatio = 2.0f, meanLuma = 140),
        )
        assertEquals(
            PoseScene.SCENIC_FULL,
            PoseCatalog.inferScene(
                front = false,
                faceBox = FaceBox(0.46, 0.42, 0.54, 0.50),
                zoomRatio = 1f,
                meanLuma = 150,
            ),
        )
        assertEquals(
            PoseScene.CAFE_SIT,
            PoseCatalog.inferScene(
                front = false,
                faceBox = FaceBox(0.42, 0.28, 0.58, 0.44),
                zoomRatio = 1f,
                meanLuma = 78,
            ),
        )
        assertEquals(
            PoseScene.STREET_STAND,
            PoseCatalog.inferScene(
                front = false,
                faceBox = FaceBox(0.42, 0.28, 0.58, 0.44),
                zoomRatio = 1f,
                meanLuma = 145,
            ),
        )
    }

    @Test
    fun inferGroupUsesFaceCountAndPreferredSingle() {
        assertEquals(PoseSubjectGroup.FEMALE, PoseCatalog.inferGroup(1, PoseSubjectGroup.FEMALE))
        assertEquals(PoseSubjectGroup.MALE, PoseCatalog.inferGroup(1, PoseSubjectGroup.MALE))
        assertEquals(PoseSubjectGroup.FEMALE, PoseCatalog.inferGroup(1, PoseSubjectGroup.COUPLE))
        assertEquals(PoseSubjectGroup.COUPLE, PoseCatalog.inferGroup(2, PoseSubjectGroup.MALE))
        assertEquals(PoseSubjectGroup.GROUP, PoseCatalog.inferGroup(3, PoseSubjectGroup.FEMALE))
    }

    @Test
    fun poseSilhouetteParsesLegacyAndExpandedWireNames() {
        val expected = mapOf(
            "half_left" to PoseSilhouette.HALF_BODY_LEFT,
            "half_right" to PoseSilhouette.HALF_BODY_RIGHT,
            "center_portrait" to PoseSilhouette.CENTER_PORTRAIT,
            "full_scenic" to PoseSilhouette.FULL_BODY_SCENIC,
            "group" to PoseSilhouette.COUPLE_GROUP,
            "side_left" to PoseSilhouette.SIDE_GLANCE_LEFT,
            "side_right" to PoseSilhouette.SIDE_GLANCE_RIGHT,
            "lean_wall" to PoseSilhouette.LEAN_WALL,
            "casual_stand" to PoseSilhouette.CASUAL_STAND,
            "walk_stride" to PoseSilhouette.WALK_STRIDE,
            "seated_diagonal" to PoseSilhouette.SEATED_DIAGONAL,
            "selfie_angle" to PoseSilhouette.SELFIE_ANGLE,
        )
        for ((wire, silhouette) in expected) {
            assertEquals(silhouette, PoseSilhouette.parse(wire))
        }
        assertNull(PoseSilhouette.parse("unknown_pose"))
    }

    @Test
    fun candidateReplyAcceptsGeneralPoseCueSceneAndGenderWithoutReferencePhoto() {
        val result = Recommendation.evaluateCandidate(
            fields = mapOf(
                "candidate" to 1,
                "name" to "女生",
                "choice" to "left_third",
                "confidence" to 0.88,
                "reason" to "人物放左三分留白",
                "pose_cue" to "侧身 45°，右手轻扶栏杆看斜前方",
                "pose_scene" to "lean_support",
                "pose_gender" to "female",
            ),
            candidates = listOf(personCandidate),
        )
        assertTrue(result is PlanResult.Accepted)
        val plan = (result as PlanResult.Accepted).value
        assertEquals("侧身 45°，右手轻扶栏杆看斜前方", plan.referenceGuidance?.poseCue)
        assertNull(plan.referenceGuidance?.beyondTip)
        assertEquals(PoseScene.LEAN_SUPPORT, plan.poseScene)
        assertEquals(PoseSubjectGroup.FEMALE, plan.poseGender)
    }

    @Test
    fun promptRequestsGeneralPoseCueForPersonCandidateEvenWithoutReferencePhoto() {
        val portraitPrompt = ChatProtocol.promptFor(
            preset = CompositionPreset.AUTO,
            candidates = listOf(personCandidate),
            hasReferenceImage = false,
        )
        assertTrue(portraitPrompt.contains("pose_cue"))
        assertTrue(portraitPrompt.contains("pose_scene"))
        assertTrue(portraitPrompt.contains("pose_gender"))

        val objectPrompt = ChatProtocol.promptFor(
            preset = CompositionPreset.AUTO,
            candidates = listOf(objectCandidate),
            hasReferenceImage = false,
        )
        assertFalse(objectPrompt.contains("pose_gender"))
    }
}
