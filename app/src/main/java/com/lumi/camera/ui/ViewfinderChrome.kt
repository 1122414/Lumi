package com.lumi.camera.ui

import com.lumi.camera.shotplan.CompositionChoice
import android.net.Uri
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.lumi.camera.camera.CandidateOverlay
import com.lumi.camera.camera.CloseupOverlay
import com.lumi.camera.camera.ExposureSolver
import com.lumi.camera.camera.LiveTelemetry
import com.lumi.camera.camera.Point
import com.lumi.camera.camera.SubjectChoiceChip
import com.lumi.camera.camera.Viewfinder
import com.lumi.camera.guidance.Uv
import com.lumi.camera.vision.CaptureAxes
import com.lumi.camera.guidance.GuideEvidence
import com.lumi.camera.guidance.PoseGuidance
import com.lumi.camera.guidance.StepProgress
import com.lumi.camera.shotplan.CompositionPreset
import com.lumi.camera.shotplan.PoseCatalog
import com.lumi.camera.shotplan.PoseSubjectGroup
import com.lumi.camera.shotplan.PresetSelection
import com.lumi.camera.shotplan.ProactivityMode
import com.lumi.camera.shotplan.DirectorCategory
import com.lumi.camera.vision.LightPosition
import com.lumi.camera.vision.PostShotRecrop
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.util.Locale
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.sin

internal fun Viewfinder.poseGroupForTarget(preferredSingle: PoseSubjectGroup): PoseSubjectGroup {
    val count = portraitCount ?: return poseGender ?: PoseCatalog.inferGroup(liveFaceCount, preferredSingle)
    val single = poseGender?.takeIf { it == PoseSubjectGroup.FEMALE || it == PoseSubjectGroup.MALE }
    return PoseCatalog.inferGroup(count, single ?: preferredSingle)
}

internal enum class GuideAction { PAN, HEIGHT, STEADY, STEP, ZOOM }

internal enum class CameraMove(val cue: String, val degrees: Float?) {
    LEFT("镜头向左转一点", 180f),
    RIGHT("镜头向右转一点", 0f),
    UP("镜头向上抬一点", -90f),
    DOWN("镜头向下压一点", 90f),
    ALIGN("微调对准绿环", null);

    fun previewAngle(axes: CaptureAxes) = degrees?.let { (it + 90f * axes.turns + 360f) % 360f }
}

internal data class GuidanceBanner(
    val text: String,
    val subtitle: String? = null,
    val ready: Boolean = false,
    val subtle: Boolean = false,
    val action: GuideAction? = null,
    val arrowDegrees: Float? = null,
    val optionalTip: String? = null,
)

/**
 * Prevents top guidance text from flickering frame-to-frame when hands move (especially during selfies).
 * Urgent state transitions (ready/cleared/initial) apply immediately; regular directional text holds
 * for at least [minHoldMs] before switching.
 */
internal class GuidanceBannerStabilizer {
    private var current: GuidanceBanner? = null
    private var lastChangedMs: Long = 0L

    fun update(candidate: GuidanceBanner?, nowMs: Long, minHoldMs: Long = DEFAULT_HOLD_MS): GuidanceBanner? {
        val prev = current
        if (candidate == null) {
            current = null
            lastChangedMs = nowMs
            return null
        }
        if (prev == null) {
            current = candidate
            lastChangedMs = nowMs
            return candidate
        }
        if (candidate.text == prev.text && candidate.ready == prev.ready) {
            current = candidate
            return candidate
        }
        if (remainingHoldMs(candidate, nowMs, minHoldMs) == 0L) {
            current = candidate
            lastChangedMs = nowMs
        }
        return current
    }

    fun remainingHoldMs(candidate: GuidanceBanner?, nowMs: Long, minHoldMs: Long = DEFAULT_HOLD_MS): Long {
        val prev = current ?: return 0L
        if (candidate == null) return 0L
        if (candidate.text == prev.text && candidate.ready == prev.ready) return 0L
        if (isUrgentTransition(prev, candidate)) return 0L
        val elapsed = (nowMs - lastChangedMs).coerceAtLeast(0L)
        val hold = if (candidate.action == GuideAction.PAN || candidate.action == GuideAction.HEIGHT)
            minOf(minHoldMs, 240L) else minHoldMs
        return (hold - elapsed).coerceAtLeast(0L)
    }

    private fun isUrgentTransition(prev: GuidanceBanner, candidate: GuidanceBanner): Boolean {
        // The directional hold must not retain expired advice or hide a switch to auto-shoot.
        return candidate.ready || prev.ready || candidate.action != prev.action ||
            prev.subtle ||
            candidate.subtle ||
            isStatusText(prev.text) ||
            isStatusText(candidate.text)
    }

    private fun isStatusText(text: String): Boolean {
        return text.startsWith("正在") ||
            text.startsWith("已锁定") ||
            text.startsWith("已识别") ||
            text.startsWith("未检测到") ||
            text.startsWith("推荐") ||
            text.startsWith("服务返回") ||
            text.startsWith("当前模型") ||
            text.startsWith("未找到模型") ||
            text.startsWith("接口额度") ||
            text.startsWith("网络")
    }

    fun reset() {
        current = null
        lastChangedMs = 0L
    }

    companion object {
        const val DEFAULT_HOLD_MS = 1_300L
        const val SELFIE_HOLD_MS = 1_650L
    }
}

internal fun cameraMove(
    ring: Point?,
    viewWidthPx: Float,
    viewHeightPx: Float,
    axes: CaptureAxes = CaptureAxes(),
): CameraMove? {
    if (ring == null || !ring.x.isFinite() || !ring.y.isFinite() ||
        !viewWidthPx.isFinite() || !viewHeightPx.isFinite() || viewWidthPx <= 0f || viewHeightPx <= 0f) return null
    val photo = axes.point(Uv(ring.x.toDouble() / viewWidthPx, ring.y.toDouble() / viewHeightPx))
    val dx = photo.x - 0.5
    val dy = photo.y - 0.5
    val absX = abs(dx)
    val absY = abs(dy)
    if (absX < 0.045f && absY < 0.045f) return CameraMove.ALIGN
    return if (absX >= absY) {
        if (dx > 0f) CameraMove.RIGHT else CameraMove.LEFT
    } else {
        if (dy < 0f) CameraMove.UP else CameraMove.DOWN
    }
}

internal fun directionalMoveCue(ring: Point?, viewWidthPx: Float, viewHeightPx: Float, axes: CaptureAxes = CaptureAxes()) =
    cameraMove(ring, viewWidthPx, viewHeightPx, axes)?.cue

internal fun Viewfinder.guidanceStep(): StepProgress? {
    if (!hasTarget || ring == null || autoShotPending || subjectLost || subjectTentative || viewpointDrifted ||
        evidence == GuideEvidence.RETURN_DIRECTION || suggestedZoom != null || confirmBackground
    ) return null
    return stepProgress
}

internal fun resolveGuidanceBanner(
    frame: Viewfinder,
    bound: Boolean,
    front: Boolean,
    recommendationStatus: String?,
    autoShoot: Boolean,
    autoShotFired: Boolean,
    proactivityMode: ProactivityMode,
    viewWidthPx: Float = 0f,
    viewHeightPx: Float = 0f,
    preset: CompositionPreset = CompositionPreset.AUTO,
): GuidanceBanner? {
    val rollWarn = frame.rollDeg?.let { abs(it) > PoseGuidance.READY_MAX_ROLL_DEG } == true
    val pitchTip = if (front) {
        null
    } else {
        val pitch = frame.pitchDeg
        when {
            pitch != null && preset == CompositionPreset.LOW_ANGLE &&
                (!frame.hasTarget || frame.compositionChoice == CompositionChoice.LOW_ANGLE_TALL) && pitch < -8.0 ->
                "手机放低一点，微微上仰更显高"
            pitch != null && preset == CompositionPreset.SYMMETRY && abs(pitch) > 16.0 ->
                "手机立直减少建筑歪斜"
            else -> null
        }
    }
    val canAdvise = !front && frame.referenceGuidance == null && !frame.incompleteGroup &&
        !frame.subjectLost && !frame.viewpointDrifted && proactivityMode != ProactivityMode.QUIET
    val viewpoint = frame.portraitViewpoint?.takeIf { canAdvise && preset == CompositionPreset.AUTO }
    val light = frame.lightGuidance?.takeIf { canAdvise && it.photographerTip != null }
    val preferLight = light != null && light.position != LightPosition.LEFT_SIDE && light.position != LightPosition.RIGHT_SIDE
    val liveTip = when {
        preferLight -> light?.photographerTip
        viewpoint != null -> viewpoint.tip
        else -> light?.photographerTip
    }
    // During alignment use a descriptive cue, never a second movement instruction.
    val context = when {
        !canAdvise -> null
        preferLight -> light?.position?.label
        viewpoint != null -> viewpoint.hint
        frame.compositionChoice == CompositionChoice.SCENIC_PORTRAIT -> "人景 · 保留远景层次"
        else -> light?.position?.label
    }
    val director = frame.directorCue?.takeUnless {
        frame.portraitCount != null && it.category == DirectorCategory.LIGHTING
    }
    val secondaryTip = if (front) {
        null
    } else {
        when {
            pitchTip != null -> pitchTip
            liveTip != null -> liveTip
            director != null -> director.tip
            frame.portraitCount == null && frame.lightGuidance?.isActionable == true -> frame.lightGuidance.tip
            else -> null
        }
    }
    val move = cameraMove(frame.ring, viewWidthPx, viewHeightPx, frame.axes)
    val moveCue = move?.cue
    val step = frame.guidanceStep()?.takeUnless { it.satisfied }
    val cloudRefining = recommendationStatus != null &&
        (recommendationStatus.contains("正在") || recommendationStatus.contains("构图…") || recommendationStatus.contains("精修中"))
    val canGuide = frame.hasTarget && frame.ring != null && !frame.subjectLost && !frame.viewpointDrifted &&
        frame.evidence != GuideEvidence.RETURN_DIRECTION && (recommendationStatus == null || cloudRefining)
    return when {
        !bound -> GuidanceBanner(if (front) "正在打开前置相机" else "正在打开后置相机", subtle = true)
        frame.autoShotPending && !frame.subjectLost && (recommendationStatus == null || cloudRefining) ->
            GuidanceBanner("正在拍摄 · 请稳住")
        frame.hasTarget && frame.subjectLost ->
            GuidanceBanner(recommendationStatus?.takeUnless { cloudRefining } ?: "正在找回主体")
        frame.hasTarget && frame.subjectTentative ->
            GuidanceBanner("正在确认主体", subtitle = if (autoShoot && !autoShotFired) "自动拍已暂停" else null, subtle = true)
        // Missing IDs at selection cannot become a complete group by holding still.
        frame.hasTarget && frame.incompleteGroup && autoShoot && !autoShotFired &&
            !frame.subjectLost && recommendationStatus == null && frame.ring != null -> GuidanceBanner(
            text = "合照未认全，暂不能自动拍",
            subtitle = "手动拍合照，或长按选一人",
        )
        canGuide && !frame.ready && rollWarn -> GuidanceBanner("轻轻调平手机")
        canGuide && frame.suggestedZoom != null -> GuidanceBanner("调整焦段", action = GuideAction.ZOOM)
        canGuide && !front && !frame.ready && frame.headLine != null &&
            (frame.alignedHint == null || frame.alignedHint == frame.headLine.tip) ->
            GuidanceBanner(frame.headLine.tip, action = GuideAction.HEIGHT)
        canGuide && step != null && (frame.alignedHint == null || frame.alignedHint.contains(step.direction.label)) ->
            GuidanceBanner(frame.alignedHint ?: step.direction.label, action = GuideAction.STEP)
        frame.alignedHint != null && (recommendationStatus == null || cloudRefining) -> GuidanceBanner(
            text = frame.alignedHint,
            subtitle = when {
                frame.ready && autoShoot && !autoShotFired -> "稳住自动拍"
                cloudRefining && !front -> "云端精修中…"
                else -> null
            },
        )
        canGuide && frame.settling -> GuidanceBanner("位置合适，稳住手机", subtitle = context, action = GuideAction.STEADY)
        cloudRefining && canGuide && frame.isOfflineBaseline -> GuidanceBanner(
            text = when {
                frame.ready && autoShoot && !autoShotFired -> "构图就绪 · 稳住自动拍"
                frame.ready -> "稳住 · 可以拍"
                else -> moveCue ?: frame.reason ?: "端侧构图已就绪"
            },
            subtitle = if (front) null else "云端精修中…",
            ready = frame.ready,
            action = if (!frame.ready && moveCue != null) GuideAction.PAN else null,
            arrowDegrees = if (frame.ready) null else move?.previewAngle(frame.axes),
        )
        recommendationStatus != null -> GuidanceBanner(recommendationStatus)
        frame.ready && autoShoot && !autoShotFired -> GuidanceBanner("构图就绪 · 稳住自动拍", ready = true)
        frame.ready && canGuide && liveTip != null -> GuidanceBanner(
            "可以拍", subtitle = liveTip, ready = true,
            optionalTip = if (!preferLight && viewpoint != null) "机位建议" else "用光建议",
        )
        frame.ready -> GuidanceBanner("稳住 · 可以拍", ready = true)
        frame.viewpointDrifted -> GuidanceBanner("回到刚才的拍摄角度")
        frame.evidence == GuideEvidence.RETURN_DIRECTION -> GuidanceBanner("转回推荐构图方向")
        frame.hasTarget && frame.ring == null -> GuidanceBanner("正在找回主体")
        frame.hasTarget && move != null -> GuidanceBanner(move.cue, subtitle = viewpoint?.hint
            ?.takeIf { !preferLight && canGuide }, action = GuideAction.PAN, arrowDegrees = move.previewAngle(frame.axes))
        frame.reason != null -> GuidanceBanner(
            text = frame.reason,
            subtitle = secondaryTip,
        )
        director != null && !front -> GuidanceBanner(director.tip)
        pitchTip != null -> GuidanceBanner(pitchTip, subtle = true)
        proactivityMode == ProactivityMode.QUIET -> null
        else -> null
    }
}

@Composable
internal fun ViewfinderGuidancePill(banner: GuidanceBanner, guideId: Long) {
    val borderColor = when {
        banner.ready -> LumiColors.Emerald.copy(alpha = 0.72f)
        banner.subtle -> LumiColors.Hairline
        else -> LumiColors.HairlineStrong
    }
    val dotColor = if (banner.ready) LumiColors.Emerald else LumiColors.Ivory
    val topic = banner.optionalTip
    // A frame without a metered face has no tip. Keep only the user's choice,
    // so a fresh tip for this guide can reopen without replaying old advice.
    var expandedTopic by remember(guideId) { mutableStateOf<String?>(null) }
    val expanded = topic != null && expandedTopic == topic
    val shape = RoundedCornerShape(20.dp)
    val interaction = if (topic == null) Modifier else Modifier.clip(shape)
        .semantics { stateDescription = if (expanded) "已展开" else "已收起" }
        .clickable(role = Role.Button, onClickLabel = if (expanded) "收起$topic" else "展开$topic") {
            expandedTopic = if (expanded) null else topic
        }
    Surface(
        modifier = interaction,
        shape = shape,
        color = LumiColors.GlassDark,
        border = BorderStroke(1.dp, borderColor),
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 14.dp, vertical = 7.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            if (banner.ready) {
                Text("✓", color = LumiColors.Emerald, fontSize = 12.sp, fontWeight = FontWeight.Bold)
            } else if (banner.arrowDegrees != null) {
                Canvas(Modifier.size(18.dp)) {
                    rotate(banner.arrowDegrees) {
                        val tip = Offset(size.width * .88f, center.y)
                        val shaft = Offset(size.width * .12f, center.y)
                        val sw = 1.8.dp.toPx()
                        drawLine(dotColor, shaft, tip, sw, StrokeCap.Round)
                        for (side in listOf(-1, 1)) {
                            drawLine(dotColor, Offset(center.x + size.width * .06f, center.y + side * size.height * .31f),
                                tip, sw, StrokeCap.Round)
                        }
                    }
                }
            } else {
                Box(
                    modifier = Modifier
                        .size(12.dp)
                        .border(1.2.dp, dotColor, CircleShape),
                    contentAlignment = Alignment.Center,
                ) {
                    Box(
                        Modifier
                            .size(3.5.dp)
                            .clip(CircleShape)
                            .background(dotColor),
                    )
                }
            }
            Column(verticalArrangement = Arrangement.spacedBy(1.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(7.dp)) {
                    Text(
                        text = banner.text,
                        color = LumiColors.TextPrimary,
                        fontSize = 12.sp,
                        fontWeight = FontWeight.Medium,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    if (topic != null) {
                        Text(topic, color = LumiColors.Ivory, fontSize = 11.sp, maxLines = 1)
                        DisclosureChevron(expanded)
                    }
                }
                banner.subtitle?.takeIf { topic == null || expanded }?.let { sub ->
                    Text(
                        text = sub,
                        color = LumiColors.Ivory.copy(alpha = 0.88f),
                        fontSize = if (topic == null) 10.sp else 12.sp,
                        maxLines = if (topic == null) 1 else 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        }
    }
}

@Composable
private fun DisclosureChevron(expanded: Boolean) {
    Canvas(Modifier.size(10.dp)) {
        rotate(if (expanded) 180f else 0f) {
            val tip = Offset(center.x, size.height * .72f)
            val stroke = 1.5.dp.toPx()
            drawLine(LumiColors.TextPrimary, Offset(.1f * size.width, size.height * .32f), tip, stroke, StrokeCap.Round)
            drawLine(LumiColors.TextPrimary, Offset(.9f * size.width, size.height * .32f), tip, stroke, StrokeCap.Round)
        }
    }
}

@Composable
internal fun TopIconButton(
    description: String,
    active: Boolean = false,
    enabled: Boolean = true,
    modifier: Modifier = Modifier,
    onClick: () -> Unit,
    content: @Composable () -> Unit,
) {
    Box(
        modifier = modifier
            .size(48.dp)
            .clip(CircleShape)
            .background(if (active) Color(0x1AF2E6C9) else Color.Transparent)
            .clickable(enabled = enabled, role = Role.Button, onClick = onClick)
            .semantics { contentDescription = description },
        contentAlignment = Alignment.Center,
    ) {
        content()
    }
}

@Composable
internal fun ViewfinderCornerCircle(
    active: Boolean,
    description: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    content: @Composable () -> Unit,
) {
    Surface(
        onClick = onClick,
        shape = CircleShape,
        color = LumiColors.GlassDark,
        border = BorderStroke(1.dp, if (active) LumiColors.Ivory else LumiColors.Hairline),
        modifier = modifier
            .size(46.dp)
            .semantics { contentDescription = description },
    ) {
        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
            content()
        }
    }
}

@Composable
internal fun MinimalPresetTabRow(
    selection: PresetSelection,
    onSelect: (CompositionPreset) -> Unit,
    modifier: Modifier = Modifier,
) {
    Row(
        modifier = modifier
            .fillMaxWidth()
            .horizontalScroll(rememberScrollState())
            .padding(horizontal = 6.dp),
        horizontalArrangement = Arrangement.SpaceEvenly,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        CompositionPreset.entries.forEach { preset ->
            val selected = selection.preset == preset
            val text = when {
                preset == CompositionPreset.RULE_OF_THIRDS && selected ->
                    if (selection.thirdChoice == CompositionChoice.LEFT_THIRD) "三分·左" else "三分·右"
                else -> preset.label
            }
            Column(
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(3.dp),
                modifier = Modifier
                    .widthIn(min = 40.dp)
                    .clip(RoundedCornerShape(8.dp))
                    .clickable(role = Role.RadioButton) { onSelect(preset) }
                    .padding(horizontal = 4.dp, vertical = 4.dp),
            ) {
                Text(
                    text = text,
                    color = if (selected) LumiColors.Ivory else LumiColors.TextSecondary,
                    fontSize = 12.sp,
                    fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
                    maxLines = 1,
                )
                Box(
                    Modifier
                        .width(14.dp)
                        .height(1.8.dp)
                        .clip(RoundedCornerShape(1.dp))
                        .background(if (selected) LumiColors.Ivory else Color.Transparent),
                )
            }
        }
    }
}

@Composable
internal fun TelemetryStrip(telemetry: LiveTelemetry) {
    val parts = buildList {
        telemetry.aperture?.let {
            add(String.format(Locale.ROOT, "f/%.2f", it).trimEnd('0').trimEnd('.'))
        }
        telemetry.shutterNs?.let { add(ExposureSolver.formatShutter(it)) }
        telemetry.iso?.let { add("ISO $it") }
    }
    val text = if (parts.isNotEmpty()) parts.joinToString("  |  ") else "AUTO  |  测光就绪"
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 42.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Box(
            Modifier
                .weight(1f)
                .height(1.dp)
                .background(LumiColors.Hairline),
        )
        Text(
            text = text,
            color = LumiColors.TextSecondary,
            fontSize = 11.sp,
            fontFamily = FontFamily.Monospace,
            maxLines = 1,
        )
        Box(
            Modifier
                .weight(1f)
                .height(1.dp)
                .background(LumiColors.Hairline),
        )
    }
}

@Composable
internal fun TactileShutterButton(
    enabled: Boolean,
    ready: Boolean,
    autoShootProgress: Float,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val interaction = remember { MutableInteractionSource() }
    val pressed by interaction.collectIsPressedAsState()
    val innerScale by animateFloatAsState(
        targetValue = if (pressed) 0.89f else 1f,
        animationSpec = tween(90),
        label = "shutter press scale",
    )
    val outerColor = when {
        !enabled -> LumiColors.Hairline
        ready -> LumiColors.Emerald
        else -> LumiColors.TextPrimary
    }
    Box(
        modifier = modifier
            .size(60.dp)
            .clip(CircleShape)
            .clickable(
                interactionSource = interaction,
                indication = null,
                enabled = enabled,
                role = Role.Button,
                onClick = onClick,
            )
            .semantics { contentDescription = "拍照快门" },
        contentAlignment = Alignment.Center,
    ) {
        Canvas(Modifier.fillMaxSize()) {
            val ringStroke = 2.2.dp.toPx()
            val radius = size.minDimension / 2f - ringStroke
            drawCircle(
                color = outerColor,
                radius = radius,
                center = center,
                style = Stroke(ringStroke),
            )
            if (autoShootProgress > 0f) {
                drawArc(
                    color = LumiColors.Ivory,
                    startAngle = -90f,
                    sweepAngle = 360f * autoShootProgress.coerceIn(0f, 1f),
                    useCenter = false,
                    topLeft = Offset(ringStroke, ringStroke),
                    size = Size(size.width - ringStroke * 2f, size.height - ringStroke * 2f),
                    style = Stroke(width = 2.8.dp.toPx(), cap = StrokeCap.Round),
                )
            }
            drawCircle(
                color = if (enabled) Color.White else Color(0x66FFFFFF),
                radius = (radius - 4.2.dp.toPx()) * innerScale,
                center = center,
            )
        }
    }
}

@Composable
internal fun LastPhotoThumbSlot(
    photoUri: Uri?,
    cacheKey: Long,
    processingCount: Int,
    onClick: () -> Unit,
) {
    val context = LocalContext.current
    val thumb by produceState<android.graphics.Bitmap?>(null, photoUri, cacheKey) {
        value = if (photoUri == null) null else withContext(Dispatchers.IO) {
            PostShotRecrop.loadPreviewBitmap(context, photoUri, maxEdge = 160)
        }
    }

    Box(modifier = Modifier.size(44.dp), contentAlignment = Alignment.Center) {
        if (photoUri == null) {
            Box(
                modifier = Modifier
                    .size(42.dp)
                    .clip(CircleShape)
                    .clickable(onClickLabel = "打开 Lumi 相册", onClick = onClick)
                    .background(Color(0x1EFFFFFF))
                    .border(1.dp, LumiColors.Hairline, CircleShape),
                contentAlignment = Alignment.Center,
            ) {
                GalleryIcon(tint = LumiColors.TextMuted, size = 16.dp)
            }
        } else {
            Surface(
                onClick = onClick,
                shape = CircleShape,
                color = Color(0x22FFFFFF),
                border = BorderStroke(
                    width = 1.dp,
                    color = if (processingCount > 0) LumiColors.Ivory else LumiColors.HairlineStrong,
                ),
                modifier = Modifier
                    .size(42.dp)
                    .semantics { contentDescription = "打开 Lumi 相册与精裁复盘" },
            ) {
                val bmp = thumb
                if (bmp != null) {
                    Image(
                        bitmap = bmp.asImageBitmap(),
                        contentDescription = "最新照片缩略图",
                        contentScale = ContentScale.Crop,
                        modifier = Modifier.fillMaxSize(),
                    )
                } else {
                    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                        GalleryIcon(tint = LumiColors.Ivory, size = 16.dp)
                    }
                }
            }
        }

        if (processingCount > 0) {
            ProcessingSpinnerRing()
        }
    }
}

@Composable
private fun ProcessingSpinnerRing() {
    val infinite = rememberInfiniteTransition(label = "capture queue ring")
    val spinDeg by infinite.animateFloat(
        initialValue = 0f,
        targetValue = 360f,
        animationSpec = infiniteRepeatable(tween(900, easing = LinearEasing)),
        label = "capture spin",
    )
    Canvas(Modifier.fillMaxSize()) {
        val stroke = 2.dp.toPx()
        drawArc(
            color = LumiColors.Ivory,
            startAngle = spinDeg,
            sweepAngle = 110f,
            useCenter = false,
            topLeft = Offset(stroke / 2f, stroke / 2f),
            size = Size(size.width - stroke, size.height - stroke),
            style = Stroke(width = stroke, cap = StrokeCap.Round),
        )
    }
}

@Composable
internal fun SubjectPicker(
    choices: List<SubjectChoiceChip>,
    expanded: Boolean,
    onExpandedChange: (Boolean) -> Unit,
    onSelect: (Int) -> Unit,
    modifier: Modifier = Modifier,
) {
    if (choices.size < 2) return
    if (!expanded) {
        val selected = choices.singleOrNull { it.selected }
        Surface(
            onClick = { onExpandedChange(true) },
            shape = CircleShape,
            color = LumiColors.GlassDark,
            border = BorderStroke(1.dp, LumiColors.Hairline),
            modifier = modifier.semantics {
                contentDescription = selected?.let { "换主角，当前为${it.label}" } ?: "换主角"
            },
        ) {
            Row(Modifier.padding(horizontal = 13.dp, vertical = 7.dp),
                horizontalArrangement = Arrangement.spacedBy(7.dp),
                verticalAlignment = Alignment.CenterVertically) {
                Text("换主角", color = LumiColors.TextPrimary, fontSize = 12.sp, fontWeight = FontWeight.Medium)
                DisclosureChevron(false)
            }
        }
        return
    }

    Surface(
        modifier = modifier,
        shape = CircleShape,
        color = LumiColors.SurfaceDark,
        border = BorderStroke(1.dp, LumiColors.Hairline),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Row(Modifier.weight(1f, fill = false).horizontalScroll(rememberScrollState())
                .selectableGroup().padding(start = 5.dp)) {
                choices.forEach { chip ->
                    Box(
                        Modifier
                            .widthIn(min = 48.dp)
                            .height(48.dp)
                            .selectable(selected = chip.selected, role = Role.RadioButton) {
                                onExpandedChange(false)
                                if (!chip.selected) onSelect(chip.id)
                            },
                        contentAlignment = Alignment.Center,
                    ) {
                        Text(
                            text = chip.label,
                            color = if (chip.selected) LumiColors.IvoryInk else LumiColors.TextPrimary,
                            fontSize = 12.sp,
                            maxLines = 1,
                            modifier = Modifier
                                .background(if (chip.selected) LumiColors.Ivory else Color.Transparent, CircleShape)
                                .padding(horizontal = 6.dp, vertical = 5.dp),
                        )
                    }
                }
            }
            Canvas(Modifier.size(48.dp).semantics { contentDescription = "收起主角选择" }
                .clickable(role = Role.Button) { onExpandedChange(false) }.padding(19.dp)) {
                val stroke = 1.6.dp.toPx()
                drawLine(LumiColors.TextPrimary, Offset.Zero, Offset(size.width, size.height), stroke, StrokeCap.Round)
                drawLine(LumiColors.TextPrimary, Offset(size.width, 0f), Offset(0f, size.height), stroke, StrokeCap.Round)
            }
        }
    }
}

@Composable
internal fun StepProgressPill(step: StepProgress) {
    val accent = if (step.satisfied) LumiColors.Emerald else LumiColors.Ivory
    Surface(
        shape = RoundedCornerShape(18.dp),
        color = LumiColors.GlassDark,
        border = BorderStroke(1.dp, accent.copy(alpha = 0.72f)),
    ) {
        Column(
            Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            Text(
                text = if (step.satisfied) "✓ 机位已到位" else "${step.direction.arrow} ${step.direction.label}",
                color = accent,
                fontSize = 11.sp,
                maxLines = 1,
            )
            Box(
                Modifier
                    .width(96.dp)
                    .height(3.dp)
                    .clip(RoundedCornerShape(2.dp))
                    .background(Color(0x28FFFFFF)),
            ) {
                Box(
                    Modifier
                        .fillMaxHeight()
                        .fillMaxWidth(step.progress.coerceIn(0.08f, 1f))
                        .clip(RoundedCornerShape(2.dp))
                        .background(accent),
                )
            }
        }
    }
}

internal fun DrawScope.drawHorizonLevel(mid: Offset, rollDeg: Double) {
    if (abs(rollDeg) > 35.0) return
    val level = abs(rollDeg) <= PoseGuidance.LEVEL_GREEN_DEG
    val color = when {
        level -> LumiColors.Emerald
        abs(rollDeg) <= 5.0 -> Color.White.copy(alpha = 0.78f)
        else -> LumiColors.Amber.copy(alpha = 0.88f)
    }
    val stroke = 1.5.dp.toPx()
    val refStroke = 1.dp.toPx()
    val innerGap = 11.dp.toPx()
    val armLen = 16.dp.toPx()
    val refGap = innerGap + armLen + 4.dp.toPx()
    val refLen = 6.dp.toPx()
    val refColor = if (level) LumiColors.Emerald.copy(alpha = 0.65f) else Color.White.copy(alpha = 0.30f)
    drawLine(refColor, Offset(mid.x - refGap - refLen, mid.y), Offset(mid.x - refGap, mid.y), refStroke, cap = StrokeCap.Round)
    drawLine(refColor, Offset(mid.x + refGap, mid.y), Offset(mid.x + refGap + refLen, mid.y), refStroke, cap = StrokeCap.Round)
    val rad = if (level) 0.0 else Math.toRadians(rollDeg)
    val cx = cos(rad).toFloat()
    val sy = sin(rad).toFloat()
    drawLine(
        color,
        Offset(mid.x - (innerGap + armLen) * cx, mid.y - (innerGap + armLen) * sy),
        Offset(mid.x - innerGap * cx, mid.y - innerGap * sy),
        stroke,
        cap = StrokeCap.Round,
    )
    drawLine(
        color,
        Offset(mid.x + innerGap * cx, mid.y + innerGap * sy),
        Offset(mid.x + (innerGap + armLen) * cx, mid.y + (innerGap + armLen) * sy),
        stroke,
        cap = StrokeCap.Round,
    )
}

internal fun DrawScope.drawCloseupFrames(closeups: List<CloseupOverlay>) {
    if (closeups.isEmpty()) return
    val dash = PathEffect.dashPathEffect(floatArrayOf(6.dp.toPx(), 5.dp.toPx()))
    val thin = 1.dp.toPx()
    val cornerStroke = 1.8.dp.toPx()
    closeups.forEachIndexed { idx, box ->
        val alpha = if (idx == 0) 0.78f else 0.48f
        val color = LumiColors.Ivory.copy(alpha = alpha)
        val w = (box.right - box.left).coerceAtLeast(1f)
        val h = (box.bottom - box.top).coerceAtLeast(1f)
        drawRect(
            color = color.copy(alpha = alpha * 0.55f),
            topLeft = Offset(box.left, box.top),
            size = Size(w, h),
            style = Stroke(width = thin, pathEffect = dash),
        )
        val corner = minOf(12.dp.toPx(), w * 0.22f, h * 0.22f)
        drawLine(color, Offset(box.left, box.top), Offset(box.left + corner, box.top), cornerStroke, cap = StrokeCap.Round)
        drawLine(color, Offset(box.left, box.top), Offset(box.left, box.top + corner), cornerStroke, cap = StrokeCap.Round)
        drawLine(color, Offset(box.right, box.top), Offset(box.right - corner, box.top), cornerStroke, cap = StrokeCap.Round)
        drawLine(color, Offset(box.right, box.top), Offset(box.right, box.top + corner), cornerStroke, cap = StrokeCap.Round)
        drawLine(color, Offset(box.left, box.bottom), Offset(box.left + corner, box.bottom), cornerStroke, cap = StrokeCap.Round)
        drawLine(color, Offset(box.left, box.bottom), Offset(box.left, box.bottom - corner), cornerStroke, cap = StrokeCap.Round)
        drawLine(color, Offset(box.right, box.bottom), Offset(box.right - corner, box.bottom), cornerStroke, cap = StrokeCap.Round)
        drawLine(color, Offset(box.right, box.bottom), Offset(box.right, box.bottom - corner), cornerStroke, cap = StrokeCap.Round)
        if (idx == 0) {
            drawCircle(color, 2.2.dp.toPx(), Offset((box.left + box.right) * 0.5f, (box.top + box.bottom) * 0.5f))
        }
    }
}

internal fun DrawScope.drawCandidateBrackets(candidates: List<CandidateOverlay>) {
    if (candidates.isEmpty()) return
    val stroke = 1.8.dp.toPx()
    for (c in candidates) {
        val color = if (c.userPicked) LumiColors.Ivory else LumiColors.Emerald.copy(alpha = 0.78f)
        val w = c.right - c.left
        val h = c.bottom - c.top
        val corner = minOf(14.dp.toPx(), w * 0.25f, h * 0.25f)
        drawLine(color, Offset(c.left, c.top), Offset(c.left + corner, c.top), stroke, cap = StrokeCap.Round)
        drawLine(color, Offset(c.left, c.top), Offset(c.left, c.top + corner), stroke, cap = StrokeCap.Round)
        drawLine(color, Offset(c.right, c.top), Offset(c.right - corner, c.top), stroke, cap = StrokeCap.Round)
        drawLine(color, Offset(c.right, c.top), Offset(c.right, c.top + corner), stroke, cap = StrokeCap.Round)
        drawLine(color, Offset(c.left, c.bottom), Offset(c.left + corner, c.bottom), stroke, cap = StrokeCap.Round)
        drawLine(color, Offset(c.left, c.bottom), Offset(c.left, c.bottom - corner), stroke, cap = StrokeCap.Round)
        drawLine(color, Offset(c.right, c.bottom), Offset(c.right - corner, c.bottom), stroke, cap = StrokeCap.Round)
        drawLine(color, Offset(c.right, c.bottom), Offset(c.right, c.bottom - corner), stroke, cap = StrokeCap.Round)
    }
}

internal fun DrawScope.drawTapReticle(tap: Point) {
    val color = LumiColors.Ivory
    val radius = 18.dp.toPx()
    val stroke = 1.6.dp.toPx()
    val center = Offset(tap.x, tap.y)
    drawCircle(color, radius, center, style = Stroke(stroke))
    drawCircle(color, 2.8.dp.toPx(), center)
}

private fun DrawScope.drawHighContrastLine(
    color: Color,
    shadowAlpha: Float,
    start: Offset,
    end: Offset,
    strokeWidth: Float,
    pathEffect: PathEffect? = null,
) {
    drawLine(
        color = Color.Black.copy(alpha = shadowAlpha),
        start = start,
        end = end,
        strokeWidth = strokeWidth + 1.15.dp.toPx(),
        pathEffect = pathEffect,
    )
    drawLine(
        color = color,
        start = start,
        end = end,
        strokeWidth = strokeWidth,
        pathEffect = pathEffect,
    )
}

internal fun thirdGuide(axes: CaptureAxes, left: Boolean, width: Float, height: Float): Pair<Point, Point> {
    val x = if (left) 1.0 / 3 else 2.0 / 3
    return axes.previewPoint(Uv(x, 0.0), width, height) to axes.previewPoint(Uv(x, 1.0), width, height)
}

internal fun DrawScope.drawCompositionGuides(
    selection: PresetSelection,
    showBaseGrid: Boolean,
    meanLuma: Int? = null,
    axes: CaptureAxes,
) {
    fun point(x: Double, y: Double): Offset {
        val p = axes.previewPoint(Uv(x, y), size.width, size.height)
        return Offset(p.x, p.y)
    }
    val brightScene = (meanLuma ?: 0) >= 165
    val baseShadowAlpha = if (brightScene) 0.46f else 0.30f
    val lineShadowAlpha = if (brightScene) 0.50f else 0.36f
    val accentShadowAlpha = if (brightScene) 0.54f else 0.42f

    val baseGridColor = Color.White.copy(alpha = if (brightScene) 0.64f else 0.42f)
    val lineColor = Color.White.copy(alpha = if (brightScene) 0.74f else 0.52f)
    val accentColor = LumiColors.Ivory.copy(alpha = if (brightScene) 0.92f else 0.78f)
    val stroke = (if (brightScene) 1.05f else 0.95f).dp.toPx()
    val accentStroke = (if (brightScene) 1.25f else 1.15f).dp.toPx()
    val dash = PathEffect.dashPathEffect(floatArrayOf(8.dp.toPx(), 6.dp.toPx()))
    when (selection.preset) {
        CompositionPreset.AUTO -> {
            if (showBaseGrid) {
                drawHighContrastLine(baseGridColor, baseShadowAlpha, point(1.0 / 3.0, 0.0), point(1.0 / 3.0, 1.0), stroke)
                drawHighContrastLine(baseGridColor, baseShadowAlpha, point(2.0 / 3.0, 0.0), point(2.0 / 3.0, 1.0), stroke)
                drawHighContrastLine(baseGridColor, baseShadowAlpha, point(0.0, 1.0 / 3.0), point(1.0, 1.0 / 3.0), stroke)
                drawHighContrastLine(baseGridColor, baseShadowAlpha, point(0.0, 2.0 / 3.0), point(1.0, 2.0 / 3.0), stroke)
            }
        }
        CompositionPreset.RULE_OF_THIRDS -> {
            val leftActive = selection.activeThirdSide == CompositionChoice.LEFT_THIRD
            for (left in listOf(true, false)) {
                val (start, end) = thirdGuide(axes, left, size.width, size.height)
                val active = left == leftActive
                drawHighContrastLine(
                    if (active) accentColor else lineColor, if (active) accentShadowAlpha else lineShadowAlpha,
                    Offset(start.x, start.y), Offset(end.x, end.y), if (active) accentStroke else stroke,
                )
            }
            drawHighContrastLine(lineColor, lineShadowAlpha, point(0.0, 1.0 / 3.0), point(1.0, 1.0 / 3.0), stroke)
            drawHighContrastLine(lineColor, lineShadowAlpha, point(0.0, 2.0 / 3.0), point(1.0, 2.0 / 3.0), stroke)
        }
        CompositionPreset.SYMMETRY -> {
            drawHighContrastLine(accentColor, accentShadowAlpha, point(1.0 / 2.0, 0.0), point(1.0 / 2.0, 1.0), accentStroke)
            drawHighContrastLine(lineColor, lineShadowAlpha, point(0.0, 1.0 / 2.0), point(1.0, 1.0 / 2.0), stroke)
        }
        CompositionPreset.SCENIC_SPACE -> {
            // Lower-third horizon band + quiet upper-sky breathing zone
            drawHighContrastLine(accentColor, accentShadowAlpha, point(0.0, 0.66), point(1.0, 0.66), accentStroke)
            drawHighContrastLine(lineColor, lineShadowAlpha, point(1.0 / 3.0, 0.45), point(1.0 / 3.0, 1.0), stroke, pathEffect = dash)
            drawHighContrastLine(lineColor, lineShadowAlpha, point(2.0 / 3.0, 0.45), point(2.0 / 3.0, 1.0), stroke, pathEffect = dash)
        }
        CompositionPreset.LOW_ANGLE -> {
            // Foot bottom baseline (92%) + upper headroom guide (28%) for tall full-body proportions
            drawHighContrastLine(accentColor, accentShadowAlpha, point(0.0, 0.92), point(1.0, 0.92), accentStroke, pathEffect = dash)
            drawHighContrastLine(lineColor, lineShadowAlpha, point(0.0, 0.28), point(1.0, 0.28), stroke, pathEffect = dash)
            drawHighContrastLine(baseGridColor, baseShadowAlpha, point(0.5, 0.28), point(0.5, 0.92), stroke, pathEffect = dash)
        }
        CompositionPreset.DIAGONAL -> {
            // Dynamic main & secondary diagonals
            drawHighContrastLine(accentColor, accentShadowAlpha, point(0.0, 0.0), point(1.0, 1.0), stroke)
            drawHighContrastLine(lineColor, lineShadowAlpha, point(1.0, 0.0), point(0.0, 1.0), stroke, pathEffect = dash)
        }
        CompositionPreset.CLOSEUP -> {
            // Upper-third eye line (34%) + clean top headroom margin (14%)
            drawHighContrastLine(accentColor, accentShadowAlpha, point(0.0, 0.34), point(1.0, 0.34), accentStroke, pathEffect = dash)
            drawHighContrastLine(lineColor, lineShadowAlpha, point(0.0, 0.14), point(1.0, 0.14), stroke, pathEffect = dash)
            drawHighContrastLine(baseGridColor, baseShadowAlpha, point(0.5, 0.14), point(0.5, 0.55), stroke, pathEffect = dash)
        }
    }
}
