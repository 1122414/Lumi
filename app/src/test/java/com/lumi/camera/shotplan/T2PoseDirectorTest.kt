package com.lumi.camera.shotplan

import com.lumi.camera.guidance.Uv
import com.lumi.camera.vision.FaceBox
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class T2PoseDirectorTest {

    @Test
    fun promptOffersOnlySilhouettesThatCanBeUsedForTheSelectedGroup() {
        for (group in PoseSubjectGroup.entries) {
            val prompt = PoseDirectorProtocol.promptFor(group, isFrontCamera = false)
            val options = prompt.substringAfter("\"silhouette\":\"").substringBefore('"')
                .removeSuffix(" 选一").split('|').toSet()
            val multiple = group == PoseSubjectGroup.COUPLE || group == PoseSubjectGroup.GROUP
            val expected = PoseSilhouette.entries.filter { (it == PoseSilhouette.COUPLE_GROUP) == multiple }
            assertEquals(expected.map { it.wireName }.toSet(), options)
            for (silhouette in PoseSilhouette.entries) {
                val parsed = PoseDirectorProtocol.parseOptionsList(
                    listOf(mapOf("cue" to "抬头望向窗外", "silhouette" to silhouette.wireName)),
                    group,
                ).single()
                assertEquals(silhouette.takeIf { it in expected }, parsed.silhouette)
            }
        }
    }

    @Test
    fun poseInstructionsUseVisiblePropsAndShortSpokenCuesForBothCameras() {
        for (group in PoseSubjectGroup.entries) {
            for (front in listOf(false, true)) {
                val prompt = PoseDirectorProtocol.promptFor(group, front, listOf("肩膀朝右转"))
                assertTrue(prompt.contains("只用图中明确可见且被拍者能用的物件"))
                assertTrue(prompt.contains("看不清时改用"))
                assertTrue(!prompt.contains("包带"))
                assertTrue(!prompt.contains("走动抓拍"))
                assertTrue(prompt.contains("保持脚步和支撑点不动"))
                assertTrue(prompt.contains("每条cue只说一句"))
                assertTrue(prompt.contains("12至28字"))
                assertTrue(prompt.contains(if (front) "前置自拍" else "后置他拍"))
                assertTrue(prompt.contains("肩膀朝右转"))
            }
        }
    }

    @Test
    fun onlyAConfirmedMultiPersonSceneCanInferTheOneMissingOutline() {
        val action = mapOf("cue" to "两人错位对视")
        for (group in PoseSubjectGroup.entries) {
            val multiple = group == PoseSubjectGroup.COUPLE || group == PoseSubjectGroup.GROUP
            val options = listOf(action)
            val reply = mapOf("group" to group.wireName, "options" to options)
            val parsed = PoseDirectorProtocol.parseFields(reply, group)!!.options.single()
            assertEquals(PoseSilhouette.COUPLE_GROUP.takeIf { multiple }, parsed.silhouette)
            assertNull(PoseDirectorProtocol.parseFields(reply - "group", group)!!.options.single().silhouette)
            assertNull(PoseDirectorProtocol.parseOptionsList(options, group).single().silhouette)
        }

        val couple = PoseSubjectGroup.COUPLE
        for (value in listOf(null, "", "none", "unknown", "walk_stride")) {
            val explicit = action + ("silhouette" to value)
            val reply = mapOf("group" to "couple", "options" to listOf(explicit))
            assertNull(PoseDirectorProtocol.parseFields(reply, couple)!!.options.single().silhouette)
        }
    }

    @Test
    fun dropExplicitStepsBackAndClimbsWithoutLosingOtherOptions() {
        val couple = PoseSubjectGroup.COUPLE
        val hazards = listOf(
            "左边人背包站高一级岩石，右边人靠前回头抬眼",
            "两人走到观景台边缘石栏旁",
            "右人退半步轻搭左人背包",
            "坐台阶或岸边石头，手肘搭膝",
            "新郎左脚后撤半步成前后位",
            "新郎侧身退后靠白柱",
            "男生后错半步轻搭女生肩头",
            "机位往后走两步",
        ).map { mapOf("cue" to it) }
        val reply = mapOf("options" to hazards, "group" to "couple")
        assertNull(PoseDirectorProtocol.parseFields(reply, couple))
        val keep = listOf(
            mapOf("cue" to "肩膀往后收，头微侧", "tip" to "机位退两步跟拍"),
            mapOf("cue" to "站到窗前，右手轻扶头纱边缘", "tip" to "低机位仰拍"),
            mapOf("cue" to "眼神看向远方的岩石", "style" to "后退抓拍"),
        )
        val updated = reply + ("options" to hazards + keep) + ("scene_summary" to "两人一起后退")
        val plan = PoseDirectorProtocol.parseFields(updated, couple)!!
        assertEquals("实时场景定制", plan.sceneSummary)
        assertEquals(keep.map { it["cue"] }, plan.options.map { it.cue })
        assertNull(plan.options.first().tip)
        assertEquals("低机位仰拍", plan.options[1].tip)
        assertTrue(!plan.options.last().style.contains("后退"))
        assertTrue(plan.options.all { it.silhouette == PoseSilhouette.COUPLE_GROUP })
        assertEquals(3, PoseDirectorProtocol.parseOptionsList(hazards + keep, couple).size)
    }

    @Test
    fun onlyRepairAFieldCommaOutsideQuotedPoseText() {
        val reply = """{"group":"couple","options":[{"cue":"微侧头，望向\"左边\""，"tip":"侧逆光，拍轮廓"},{""" +
            """"cue":"两人牵手"，"tip":"原地稍低机位"}]}"""
        val normalized = reply.replace("，\"tip\"", ",\"tip\"")
        assertTrue(!Recommendation.hasJsonTokens(reply))
        assertNull(Recommendation.checkedJsonTokens(reply, allowWideFieldComma = false))
        assertEquals(normalized, Recommendation.checkedJsonTokens(reply, allowWideFieldComma = true))
        assertTrue(Recommendation.hasJsonTokens(normalized))
        val quoted = """{"cue":"望向\"左\"，\"右\":两次"}"""
        assertEquals(quoted, Recommendation.checkedJsonTokens(quoted, allowWideFieldComma = true))
        for (invalid in listOf(
            """{"cue":"肩朝左"；"tip":"低机位"}""",
            """{"a":1，"b":2}""",
            """{"a":["甲"，"乙"]}""",
            """{"a":"乙"， "b":"甲"}""",
            """{"cue":"肩朝左"，，"tip":"低机位"}""",
            """{"cue":"错\q误"}""",
        )) assertNull(Recommendation.checkedJsonTokens(invalid, allowWideFieldComma = true))
    }

    @Test
    fun promptIncludesGroupRulesFrontCameraHintAndAvoidCues() {
        val malePrompt = PoseDirectorProtocol.promptFor(
            group = PoseSubjectGroup.MALE,
            isFrontCamera = false,
            avoidCues = listOf("单手插兜靠墙看右侧", "整理袖口低头浅笑"),
        )
        assertTrue(malePrompt.contains("被拍对象为男生"))
        assertTrue(malePrompt.contains("避免女性化动作"))
        assertTrue(malePrompt.contains("请勿重复以下刚给过的动作"))
        assertTrue(malePrompt.contains("单手插兜靠墙看右侧"))

        val selfiePrompt = PoseDirectorProtocol.promptFor(
            group = PoseSubjectGroup.FEMALE,
            isFrontCamera = true,
        )
        assertTrue(selfiePrompt.contains("前置自拍镜头"))
        assertTrue(selfiePrompt.contains("被拍对象为女生"))
    }

    @Test
    fun parseFieldsHandlesThreeSceneSpecificOptionsAndDeduplicates() {
        val raw = mapOf(
            "scene_summary" to "窗边咖啡桌 · 左侧柔光",
            "group" to "female",
            "options" to listOf(
                mapOf(
                    "style" to "松弛抓拍",
                    "cue" to "手肘轻撑木桌，右手轻碰咖啡杯沿看窗外",
                    "tip" to "借左侧窗光提亮轮廓",
                    "silhouette" to "seated_diagonal",
                ),
                mapOf(
                    "style" to "松弛抓拍",
                    "cue" to "手肘轻撑木桌，右手轻碰咖啡杯沿看窗外", // duplicate cue should be dropped
                    "silhouette" to "seated_diagonal",
                ),
                mapOf(
                    "style" to "氛围侧颜",
                    "cue" to "侧身 45° 迎着窗光，左手轻撩耳侧发丝看斜上方",
                    "tip" to "稍微拉高机位显脸小",
                    "silhouette" to "side_left",
                ),
                mapOf(
                    "style" to "显瘦显高",
                    "cue" to "坐椅前三分之一双腿向右下对角线轻伸",
                    "silhouette" to "unknown_silhouette_fallback",
                ),
            ),
        )
        assertNull(PoseDirectorProtocol.parseFields(raw, PoseSubjectGroup.COUPLE))
        val plan = PoseDirectorProtocol.parseFields(raw, PoseSubjectGroup.FEMALE)
        assertNotNull(plan)
        assertEquals("窗边咖啡桌 · 左侧柔光", plan!!.sceneSummary)
        assertEquals(PoseSubjectGroup.FEMALE, plan.group)
        assertEquals(3, plan.options.size)
        assertEquals("松弛抓拍", plan.options[0].style)
        assertEquals(PoseSilhouette.SEATED_DIAGONAL, plan.options[0].silhouette)
        assertEquals("借左侧窗光提亮轮廓", plan.options[0].tip)
        assertEquals(PoseSilhouette.SIDE_GLANCE_LEFT, plan.options[1].silhouette)
        // Preserve the spoken cue for an unknown template.
        assertNull(plan.options[2].silhouette)
    }

    @Test
    fun parseFieldsRejectsEmptyOrTooShortCues() {
        val invalid = mapOf(
            "scene_summary" to "室内",
            "options" to listOf(
                mapOf("style" to "坏", "cue" to "笑"),
                mapOf("style" to "空", "cue" to ""),
            ),
        )
        assertNull(PoseDirectorProtocol.parseFields(invalid, PoseSubjectGroup.FEMALE))
    }

    @Test
    fun recommendationParsesMultiPoseOptionsAlongsideComposition() {
        val personCandidate = SubjectCandidate(
            id = 1,
            label = "人物",
            person = true,
            box = FaceBox(0.30, 0.15, 0.68, 0.90),
            seed = Uv(0.49, 0.35),
        )
        val fields = mapOf(
            "candidate" to 1,
            "name" to "女孩",
            "choice" to "left_third",
            "reason" to "人物左三分留白",
            "pose_gender" to "female",
            "pose_scene" to "lean_support",
            "pose_cue" to "单肩轻靠右侧白墙，左手搭包带看窗外",
            "pose_options" to listOf(
                mapOf(
                    "style" to "松弛靠墙",
                    "cue" to "单肩轻靠右侧白墙，左手搭包带看窗外",
                    "tip" to "利用斜侧光勾勒发丝",
                    "silhouette" to "lean_wall",
                ),
                mapOf(
                    "style" to "回眸抓拍",
                    "cue" to "顺着墙边迈出一步回头浅笑，肩膀微侧",
                    "silhouette" to "walk_stride",
                ),
            ),
        )
        val result = Recommendation.evaluateCandidate(fields, listOf(personCandidate))
        assertTrue(result is PlanResult.Accepted)
        val rec = (result as PlanResult.Accepted).value
        assertEquals(2, rec.poseOptions.size)
        assertEquals("松弛靠墙", rec.poseOptions[0].style)
        assertEquals(PoseSilhouette.LEAN_WALL, rec.poseOptions[0].silhouette)
        assertEquals(PoseSilhouette.WALK_STRIDE, rec.poseOptions[1].silhouette)
    }
}
