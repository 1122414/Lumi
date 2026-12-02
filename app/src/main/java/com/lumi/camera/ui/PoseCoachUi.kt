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
            Box(
                modifier = Modifier
                    .clip(RoundedCornerShape(10.dp))
                    .background(if (isCloudCustom) LumiColors.Emerald.copy(alpha = 0.22f) else LumiColors.IvoryMuted)
                    .padding(horizontal = 6.dp, vertical = 2.dp),
            ) {
                Text(
                    text = if (isCloudCustom) "AI·${group.shortLabel}" else group.shortLabel,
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

/**
 * Compact bottom pose drawer allowing one-tap switching between Female / Male / Couple / Group,
 * 6 shooting scenes, vector silhouette visibility, and instant "Next Pose" cycling.
 */
@Composable
internal fun PoseCoachTray(
    activeGroup: PoseSubjectGroup,
    activeScene: PoseScene,
    activeCue: String,
    isCloudCustom: Boolean,
    showSilhouette: Boolean,
    onSelectGroup: (PoseSubjectGroup) -> Unit,
    onSelectScene: (PoseScene) -> Unit,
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
        // Row 1: Subject group chips (Female / Male / Couple / Group) + Silhouette toggle + Next pose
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
                            .padding(horizontal = 9.dp, vertical = 4.dp),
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
                        .padding(horizontal = 8.dp, vertical = 4.dp),
                ) {
                    Text(
                        text = if (showSilhouette) "线稿 开" else "线稿 关",
                        color = if (showSilhouette) LumiColors.Ivory else LumiColors.TextMuted,
                        fontSize = 10.sp,
                        fontWeight = FontWeight.Medium,
                        maxLines = 1,
                    )
                }
                Box(
                    modifier = Modifier
                        .clip(RoundedCornerShape(12.dp))
                        .background(LumiColors.Emerald.copy(alpha = 0.2f))
                        .clickable(role = Role.Button, onClick = onNextPose)
                        .padding(horizontal = 9.dp, vertical = 4.dp),
                ) {
                    Text(
                        text = "换动作 ↻",
                        color = LumiColors.Emerald,
                        fontSize = 10.sp,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 1,
                    )
                }
            }
        }

        // Row 2: Speakable director cue box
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
                Text(
                    text = if (isCloudCustom) "AI口令" else activeScene.label,
                    color = if (isCloudCustom) LumiColors.Emerald else LumiColors.Ivory,
                    fontSize = 10.sp,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1,
                )
                Text(
                    text = activeCue,
                    color = LumiColors.TextPrimary,
                    fontSize = 12.sp,
                    lineHeight = 16.sp,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
            }
        }

        // Row 3: Horizontally scrollable scene selector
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
