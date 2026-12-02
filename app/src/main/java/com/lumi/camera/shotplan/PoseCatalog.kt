package com.lumi.camera.shotplan

import com.lumi.camera.vision.FaceBox
import java.util.Locale

internal enum class PoseSubjectGroup(
    val wireName: String,
    val label: String,
    val shortLabel: String,
) {
    FEMALE("female", "女生", "女"),
    MALE("male", "男生", "男"),
    COUPLE("couple", "双人", "双人"),
    GROUP("group", "合影", "合影");

    companion object {
        fun parse(raw: Any?): PoseSubjectGroup? {
            val key = (raw as? String)?.trim()?.lowercase(Locale.ROOT) ?: return null
            return when (key) {
                "female", "woman", "girl", "f" -> FEMALE
                "male", "man", "boy", "m" -> MALE
                "couple", "pair", "two" -> COUPLE
                "group", "multi", "friends", "family" -> GROUP
                else -> null
            }
        }
    }
}

internal enum class PoseScene(
    val wireName: String,
    val label: String,
) {
    STREET_STAND("street_stand", "街拍站姿"),
    LEAN_SUPPORT("lean_support", "靠墙栏杆"),
    CAFE_SIT("cafe_sit", "坐姿探店"),
    SCENIC_FULL("scenic_full", "风景全身"),
    PORTRAIT_CLOSEUP("portrait_closeup", "半身特写"),
    SELFIE("selfie", "前置自拍");

    companion object {
        fun parse(raw: Any?): PoseScene? {
            val key = (raw as? String)?.trim()?.lowercase(Locale.ROOT) ?: return null
            return entries.firstOrNull { it.wireName == key }
        }
    }
}

internal data class PosePreset(
    val id: String,
    val group: PoseSubjectGroup,
    val scene: PoseScene,
    val cue: String,
    val silhouette: PoseSilhouette,
)

/**
 * Built-in zero-latency portrait pose catalog differentiated by subject group (female / male /
 * couple / group) and scene context. Supports instant "next pose" cycling offline or online.
 */
internal object PoseCatalog {
    val allPresets: List<PosePreset> = listOf(
        // ==================== FEMALE ====================
        PosePreset("f_street_1", PoseSubjectGroup.FEMALE, PoseScene.STREET_STAND, "侧身 45°，右手轻撩耳侧发丝看斜前方", PoseSilhouette.SIDE_GLANCE_LEFT),
        PosePreset("f_street_2", PoseSubjectGroup.FEMALE, PoseScene.STREET_STAND, "迈出一只脚假装向前走，回头自然微微笑", PoseSilhouette.WALK_STRIDE),
        PosePreset("f_street_3", PoseSubjectGroup.FEMALE, PoseScene.STREET_STAND, "重心放后脚、前脚尖轻点地，一手轻搭包带", PoseSilhouette.HALF_BODY_RIGHT),

        PosePreset("f_lean_1", PoseSubjectGroup.FEMALE, PoseScene.LEAN_SUPPORT, "背轻靠墙或栏杆，双脚微交叉，头微歪迎光", PoseSilhouette.LEAN_WALL),
        PosePreset("f_lean_2", PoseSubjectGroup.FEMALE, PoseScene.LEAN_SUPPORT, "侧身手肘轻搭栏杆，下巴微抬看斜上方远景", PoseSilhouette.SIDE_GLANCE_RIGHT),
        PosePreset("f_lean_3", PoseSubjectGroup.FEMALE, PoseScene.LEAN_SUPPORT, "双手背后轻扶栏杆，身体微前倾对镜头浅笑", PoseSilhouette.CENTER_PORTRAIT),

        PosePreset("f_cafe_1", PoseSubjectGroup.FEMALE, PoseScene.CAFE_SIT, "坐椅子前 1/3，双腿斜伸向对角线更显腿长", PoseSilhouette.SEATED_DIAGONAL),
        PosePreset("f_cafe_2", PoseSubjectGroup.FEMALE, PoseScene.CAFE_SIT, "双手轻捧杯子或单手托腮，微微前倾看镜头外", PoseSilhouette.HALF_BODY_LEFT),
        PosePreset("f_cafe_3", PoseSubjectGroup.FEMALE, PoseScene.CAFE_SIT, "手肘撑桌轻碰发梢，眼神自然望向窗外侧光", PoseSilhouette.SIDE_GLANCE_LEFT),

        PosePreset("f_scenic_1", PoseSubjectGroup.FEMALE, PoseScene.SCENIC_FULL, "面向风景微微回头笑，留出大片天空与背景", PoseSilhouette.FULL_BODY_SCENIC),
        PosePreset("f_scenic_2", PoseSubjectGroup.FEMALE, PoseScene.SCENIC_FULL, "侧对镜头张开手臂迎风，脚贴画面底部更显高", PoseSilhouette.WALK_STRIDE),

        PosePreset("f_close_1", PoseSubjectGroup.FEMALE, PoseScene.PORTRAIT_CLOSEUP, "指尖轻触耳侧或衣领，下巴微收眼神看镜头上方", PoseSilhouette.SIDE_GLANCE_LEFT),
        PosePreset("f_close_2", PoseSubjectGroup.FEMALE, PoseScene.PORTRAIT_CLOSEUP, "侧脸迎着侧逆光，肩膀微斜闭眼或自然浅笑", PoseSilhouette.SIDE_GLANCE_RIGHT),

        PosePreset("f_selfie_1", PoseSubjectGroup.FEMALE, PoseScene.SELFIE, "手机微举高 10°，头微偏 15°，单手轻托下巴", PoseSilhouette.SELFIE_ANGLE),
        PosePreset("f_selfie_2", PoseSubjectGroup.FEMALE, PoseScene.SELFIE, "侧脸迎着窗光，轻撩一侧头发自然看镜头", PoseSilhouette.SIDE_GLANCE_LEFT),

        // ==================== MALE ====================
        PosePreset("m_street_1", PoseSubjectGroup.MALE, PoseScene.STREET_STAND, "单手自然插裤兜，重心放后脚看侧前方不直瞪镜头", PoseSilhouette.CASUAL_STAND),
        PosePreset("m_street_2", PoseSubjectGroup.MALE, PoseScene.STREET_STAND, "慢步向前走抓拍，一手提外套或拿杯目视前方", PoseSilhouette.WALK_STRIDE),
        PosePreset("m_street_3", PoseSubjectGroup.MALE, PoseScene.STREET_STAND, "身体微侧 30°，一手轻拉背包肩带或整理衣领", PoseSilhouette.HALF_BODY_LEFT),

        PosePreset("m_lean_1", PoseSubjectGroup.MALE, PoseScene.LEAN_SUPPORT, "单肩斜靠墙面，一手插兜一手自然下垂看远处", PoseSilhouette.LEAN_WALL),
        PosePreset("m_lean_2", PoseSubjectGroup.MALE, PoseScene.LEAN_SUPPORT, "双手轻撑栏杆身体略前倾，侧脸看斜前方放松", PoseSilhouette.SIDE_GLANCE_RIGHT),
        PosePreset("m_lean_3", PoseSubjectGroup.MALE, PoseScene.LEAN_SUPPORT, "背靠墙面一脚微屈踩稳，低头浅笑或看侧边", PoseSilhouette.CASUAL_STAND),

        PosePreset("m_cafe_1", PoseSubjectGroup.MALE, PoseScene.CAFE_SIT, "身体微后靠椅背，手肘轻搭桌面看镜头外更松弛", PoseSilhouette.SEATED_DIAGONAL),
        PosePreset("m_cafe_2", PoseSubjectGroup.MALE, PoseScene.CAFE_SIT, "低头端杯或看窗外侧颜，避开僵硬直视镜头", PoseSilhouette.HALF_BODY_RIGHT),

        PosePreset("m_scenic_1", PoseSubjectGroup.MALE, PoseScene.SCENIC_FULL, "背影或侧身单手插兜望向远景，留出前方延伸空间", PoseSilhouette.FULL_BODY_SCENIC),
        PosePreset("m_scenic_2", PoseSubjectGroup.MALE, PoseScene.SCENIC_FULL, "大步迈向风景抓拍动态感，手机放低微仰更挺拔", PoseSilhouette.WALK_STRIDE),

        PosePreset("m_close_1", PoseSubjectGroup.MALE, PoseScene.PORTRAIT_CLOSEUP, "微微低头再抬眼看镜头，下颌线微前伸更立体", PoseSilhouette.CENTER_PORTRAIT),
        PosePreset("m_close_2", PoseSubjectGroup.MALE, PoseScene.PORTRAIT_CLOSEUP, "轻扶眼镜或整理手表袖口，抓拍自然不摆拍瞬间", PoseSilhouette.SIDE_GLANCE_LEFT),

        PosePreset("m_selfie_1", PoseSubjectGroup.MALE, PoseScene.SELFIE, "镜头略高于眼睛避免仰拍，侧一点肩自然放松", PoseSilhouette.SELFIE_ANGLE),
        PosePreset("m_selfie_2", PoseSubjectGroup.MALE, PoseScene.SELFIE, "迎着侧光微微侧脸，嘴角轻扬看镜头上方一点", PoseSilhouette.SIDE_GLANCE_RIGHT),

        // ==================== COUPLE ====================
        PosePreset("c_street_1", PoseSubjectGroup.COUPLE, PoseScene.STREET_STAND, "并肩慢走同时转头看彼此，自然笑出声抓拍", PoseSilhouette.COUPLE_GROUP),
        PosePreset("c_street_2", PoseSubjectGroup.COUPLE, PoseScene.STREET_STAND, "一前一后错落站位，后方轻搭肩一起看镜头", PoseSilhouette.COUPLE_GROUP),
        PosePreset("c_lean_1", PoseSubjectGroup.COUPLE, PoseScene.LEAN_SUPPORT, "一人靠栏杆看远方，另一人侧身倾听互动", PoseSilhouette.COUPLE_GROUP),
        PosePreset("c_cafe_1", PoseSubjectGroup.COUPLE, PoseScene.CAFE_SIT, "隔桌或并排轻碰杯，眼神交流自然微笑", PoseSilhouette.COUPLE_GROUP),
        PosePreset("c_scenic_1", PoseSubjectGroup.COUPLE, PoseScene.SCENIC_FULL, "牵手背影走向风景，或并排坐下望向远方", PoseSilhouette.FULL_BODY_SCENIC),
        PosePreset("c_close_1", PoseSubjectGroup.COUPLE, PoseScene.PORTRAIT_CLOSEUP, "靠拢贴近肩头错落高低，头微向中心轻靠", PoseSilhouette.COUPLE_GROUP),
        PosePreset("c_selfie_1", PoseSubjectGroup.COUPLE, PoseScene.SELFIE, "一前一后微错位避免边缘畸变，一起轻歪头笑", PoseSilhouette.COUPLE_GROUP),

        // ==================== GROUP ====================
        PosePreset("g_all_1", PoseSubjectGroup.GROUP, PoseScene.STREET_STAND, "中间略靠前两侧微侧身收肩，形成自然三角层次", PoseSilhouette.COUPLE_GROUP),
        PosePreset("g_all_2", PoseSubjectGroup.GROUP, PoseScene.STREET_STAND, "高低错落站位（前蹲或微倾），一起喊口令抓拍笑声", PoseSilhouette.COUPLE_GROUP),
        PosePreset("g_all_3", PoseSubjectGroup.GROUP, PoseScene.SCENIC_FULL, "全体靠拢向中心聚拢留出背景，肩线起伏更自然", PoseSilhouette.COUPLE_GROUP),
    )

    fun posesFor(group: PoseSubjectGroup, scene: PoseScene): List<PosePreset> {
        val exact = allPresets.filter { it.group == group && it.scene == scene }
        if (exact.isNotEmpty()) return exact
        return allPresets.filter { it.group == group }.ifEmpty { allPresets }
    }

    fun pick(group: PoseSubjectGroup, scene: PoseScene, index: Int): PosePreset {
        val list = posesFor(group, scene)
        val safeIdx = ((index % list.size) + list.size) % list.size
        return list[safeIdx]
    }

    fun inferScene(
        front: Boolean,
        faceBox: FaceBox?,
        zoomRatio: Float,
        meanLuma: Int?,
    ): PoseScene {
        if (front) return PoseScene.SELFIE
        val fh = faceBox?.let { (it.bottom - it.top).coerceIn(0.0, 1.0) }
        return when {
            zoomRatio >= 1.8f || (fh != null && fh >= 0.22) -> PoseScene.PORTRAIT_CLOSEUP
            fh != null && fh <= 0.10 -> PoseScene.SCENIC_FULL
            meanLuma != null && meanLuma < 95 -> PoseScene.CAFE_SIT
            else -> PoseScene.STREET_STAND
        }
    }

    fun inferGroup(
        faceCount: Int,
        preferredSingle: PoseSubjectGroup,
    ): PoseSubjectGroup {
        val single = if (preferredSingle == PoseSubjectGroup.FEMALE || preferredSingle == PoseSubjectGroup.MALE) {
            preferredSingle
        } else {
            PoseSubjectGroup.FEMALE
        }
        return when {
            faceCount >= 3 -> PoseSubjectGroup.GROUP
            faceCount == 2 -> PoseSubjectGroup.COUPLE
            else -> single
        }
    }
}
