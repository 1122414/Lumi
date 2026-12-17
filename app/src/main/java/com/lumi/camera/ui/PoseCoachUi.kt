package com.lumi.camera.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.lumi.camera.shotplan.AiPoseOption
import com.lumi.camera.shotplan.AiPosePlan
import com.lumi.camera.shotplan.PoseScene
import com.lumi.camera.shotplan.PoseSubjectGroup

/**
 * Single-line floating pose cue pill shown in the mutually-exclusive bottom viewfinder slot
 * whenever a portrait is detected or pose coaching is active.
 */
@Composable
internal fun PoseCoachPill(
    group: PoseSubjectGroup,
    cue: String,
    isCloudCustom: Boolean,
    styleLabel: String? = null,
    optionCounter: String? = null,
    onOpenDrawer: () -> Unit,
    onNextPose: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Surface(
        onClick = onOpenDrawer,
        shape = RoundedCornerShape(18.dp),
        color = LumiColors.GlassDark,
        border = BorderStroke(
            width = 1.dp,
            color = if (isCloudCustom) LumiColors.Emerald.copy(alpha = 0.65f) else LumiColors.Ivory.copy(alpha = 0.45f),
        ),
        modifier = modifier,
    ) {
        Row(
            modifier = Modifier.padding(start = 8.dp, end = 6.dp, top = 5.dp, bottom = 5.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(7.dp),
        ) {
            val badgeText = when {
                isCloudCustom && !styleLabel.isNullOrBlank() && !optionCounter.isNullOrBlank() ->
                    "AI·$styleLabel $optionCounter"
                isCloudCustom && !styleLabel.isNullOrBlank() -> "AI·$styleLabel"
                isCloudCustom -> "AI·${group.shortLabel}"
                else -> "离线·${group.shortLabel}"
            }
            Box(
                modifier = Modifier
                    .clip(RoundedCornerShape(10.dp))
                    .background(if (isCloudCustom) LumiColors.Emerald.copy(alpha = 0.22f) else LumiColors.IvoryMuted)
                    .padding(horizontal = 6.dp, vertical = 2.dp),
            ) {
                Text(
                    text = badgeText,
                    color = if (isCloudCustom) LumiColors.Emerald else LumiColors.Ivory,
                    fontSize = 10.sp,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1,
                )
            }
            Text(
                text = cue,
                color = LumiColors.TextPrimary,
                fontSize = 11.sp,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f, fill = false),
            )
            Box(
                modifier = Modifier
                    .clip(RoundedCornerShape(10.dp))
                    .background(Color(0x20FFFFFF))
                    .clickable(role = Role.Button, onClick = onNextPose)
                    .padding(horizontal = 7.dp, vertical = 2.dp),
            ) {
                Text(
                    text = "换↻",
                    color = LumiColors.Emerald,
                    fontSize = 10.sp,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1,
                )
            }
        }
    }
}

internal fun needsPoseFacePick(
    group: PoseSubjectGroup,
    faces: Int,
    hasTarget: Boolean,
    showSilhouette: Boolean,
): Boolean = showSilhouette && !hasTarget && faces > 1 &&
    (group == PoseSubjectGroup.FEMALE || group == PoseSubjectGroup.MALE)

/**
 * Compact bottom pose drawer combining Scene-Aware AI Pose Director (3-4 live scene options + refresh)
 * with zero-latency offline PoseCatalog fallback.
 */
@Composable
internal fun PoseCoachTray(
    activeGroup: PoseSubjectGroup,
    activeScene: PoseScene,
    activeCue: String,
    activeTip: String?,
    isCloudCustom: Boolean,
    aiPlan: AiPosePlan?,
    selectedAiOptionIndex: Int,
    aiLoading: Boolean,
    aiStale: Boolean,
    showSilhouette: Boolean,
    suggestFacePick: Boolean,
    onSelectGroup: (PoseSubjectGroup) -> Unit,
    onSelectScene: (PoseScene) -> Unit,
    onSelectAiOption: (Int) -> Unit,
    onRequestAiPoses: (avoidPrevious: Boolean) -> Unit,
    onNextPose: () -> Unit,
    onToggleSilhouette: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Column(
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = 14.dp, vertical = 4.dp),
        verticalArrangement = Arrangement.spacedBy(7.dp),
    ) {
        // Row 1: Subject group chips + Silhouette toggle + AI Scene Director trigger
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Row(horizontalArrangement = Arrangement.spacedBy(5.dp)) {
                PoseSubjectGroup.entries.forEach { group ->
                    val selected = group == activeGroup
                    Box(
                        modifier = Modifier
                            .clip(RoundedCornerShape(12.dp))
                            .background(if (selected) LumiColors.Ivory else Color(0x1CFFFFFF))
                            .clickable(role = Role.RadioButton) { onSelectGroup(group) }
                            .padding(horizontal = 8.dp, vertical = 4.dp),
                    ) {
                        Text(
                            text = group.label,
                            color = if (selected) LumiColors.IvoryInk else LumiColors.TextSecondary,
                            fontSize = 11.sp,
                            fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
                            maxLines = 1,
                        )
                    }
                }
            }
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                Box(
                    modifier = Modifier
                        .clip(RoundedCornerShape(12.dp))
                        .background(if (showSilhouette) LumiColors.IvoryMuted else Color(0x18FFFFFF))
                        .clickable(role = Role.Switch, onClick = onToggleSilhouette)
                        .padding(horizontal = 7.dp, vertical = 4.dp),
                ) {
                    Text(
                        text = if (showSilhouette) "线稿 开" else "线稿 关",
                        color = if (showSilhouette) LumiColors.Ivory else LumiColors.TextMuted,
                        fontSize = 10.sp,
                        fontWeight = FontWeight.Medium,
                        maxLines = 1,
                    )
                }
                val hasAi = aiPlan != null && aiPlan.options.isNotEmpty()
                Box(
                    modifier = Modifier
                        .clip(RoundedCornerShape(12.dp))
                        .background(
                            if (aiLoading) LumiColors.Emerald.copy(alpha = 0.14f)
                            else LumiColors.Emerald.copy(alpha = 0.24f),
                        )
                        .clickable(enabled = !aiLoading, role = Role.Button) {
                            onRequestAiPoses(hasAi)
                        }
                        .padding(horizontal = 9.dp, vertical = 4.dp),
                ) {
                    Text(
                        text = when {
                            aiLoading -> "看现场中…"
                            hasAi && aiStale -> "重新看现场 ↻"
                            hasAi -> "换一批 AI ↻"
                            else -> "AI 看现场"
                        },
                        color = LumiColors.Emerald,
                        fontSize = 10.sp,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 1,
                    )
                }
            }
        }

        Text("看现场会向已配置的模型发送一张压缩取景图。", color = LumiColors.TextSecondary, fontSize = 10.sp)

        // Row 2: Speakable director cue box (with scene summary / tip when AI-generated)
        Surface(
            shape = RoundedCornerShape(12.dp),
            color = Color(0x1CFFFFFF),
            border = BorderStroke(
                1.dp,
                if (isCloudCustom) LumiColors.Emerald.copy(alpha = 0.45f) else LumiColors.Hairline,
            ),
            modifier = Modifier.fillMaxWidth(),
        ) {
            Row(
                modifier = Modifier.padding(horizontal = 10.dp, vertical = 7.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Column(
                    modifier = Modifier.weight(1f),
                    verticalArrangement = Arrangement.spacedBy(2.dp),
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        val headerTag = when {
                            isCloudCustom && aiPlan != null ->
                                if (aiStale) "旧场景·${aiPlan.sceneSummary}" else "AI实景·${aiPlan.sceneSummary}"
                            isCloudCustom -> "AI口令"
                            suggestFacePick && !aiLoading && aiPlan == null -> "轻点主角的脸显示线稿 · 离线·${activeScene.label}"
                            else -> "离线·${activeScene.label}"
                        }
                        Text(
                            text = headerTag,
                            color = if (isCloudCustom && !aiStale) LumiColors.Emerald else LumiColors.Ivory,
                            fontSize = 10.sp,
                            fontWeight = FontWeight.SemiBold,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                    Text(
                        text = activeCue,
                        color = LumiColors.TextPrimary,
                        fontSize = 12.sp,
                        lineHeight = 16.sp,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                    if (!activeTip.isNullOrBlank()) {
                        Text(
                            text = "机位提示：$activeTip",
                            color = LumiColors.TextSecondary,
                            fontSize = 10.sp,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
                Box(
                    modifier = Modifier
                        .clip(RoundedCornerShape(10.dp))
                        .background(Color(0x22FFFFFF))
                        .clickable(role = Role.Button, onClick = onNextPose)
                        .padding(horizontal = 8.dp, vertical = 4.dp),
                ) {
                    Text(
                        text = "换↻",
                        color = LumiColors.Emerald,
                        fontSize = 10.sp,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 1,
                    )
                }
            }
        }

        // Row 3: Either selectable AI style chips (when AI options are present) or offline scene selector
        val aiOptions: List<AiPoseOption> = aiPlan?.options.orEmpty()
        if (aiOptions.isNotEmpty() && isCloudCustom) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                aiOptions.forEachIndexed { idx, opt ->
                    val selected = idx == selectedAiOptionIndex.coerceIn(0, aiOptions.lastIndex)
                    Box(
                        modifier = Modifier
                            .clip(RoundedCornerShape(10.dp))
                            .background(
                                if (selected) LumiColors.Emerald.copy(alpha = 0.24f) else Color(0x16FFFFFF),
                            )
                            .clickable(role = Role.RadioButton) { onSelectAiOption(idx) }
                            .padding(horizontal = 10.dp, vertical = 4.dp),
                    ) {
                        Text(
                            text = "${idx + 1} ${opt.style}",
                            color = if (selected) LumiColors.Emerald else LumiColors.TextSecondary,
                            fontSize = 11.sp,
                            fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
                            maxLines = 1,
                        )
                    }
                }
            }
        } else {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                PoseScene.entries.forEach { scene ->
                    val selected = scene == activeScene
                    Box(
                        modifier = Modifier
                            .clip(RoundedCornerShape(10.dp))
                            .background(if (selected) LumiColors.IvoryMuted else Color(0x14FFFFFF))
                            .clickable(role = Role.RadioButton) { onSelectScene(scene) }
                            .padding(horizontal = 9.dp, vertical = 4.dp),
                    ) {
                        Text(
                            text = scene.label,
                            color = if (selected) LumiColors.Ivory else LumiColors.TextSecondary,
                            fontSize = 11.sp,
                            fontWeight = if (selected) FontWeight.Medium else FontWeight.Normal,
                            maxLines = 1,
                        )
                    }
                }
            }
        }
    }
}
