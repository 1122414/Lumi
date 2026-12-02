package com.lumi.camera.ui

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.lumi.camera.shotplan.CompositionDiagnostic
import com.lumi.camera.shotplan.PhotoCritique
import com.lumi.camera.shotplan.PhotoQualityEvaluator
import com.lumi.camera.shotplan.PhotoQualityScore
import com.lumi.camera.shotplan.SavedDiagnostic
import com.lumi.camera.vision.FaceBox
import com.lumi.camera.vision.NormalizedCrop
import com.lumi.camera.vision.PostShotRecrop
import com.lumi.camera.vision.PostShotReview
import com.lumi.camera.vision.RecropAspect
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.Locale
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

private enum class CropDragMode {
    NONE,
    MOVE,
    TOP_LEFT,
    TOP_RIGHT,
    BOTTOM_LEFT,
    BOTTOM_RIGHT,
}

@Composable
internal fun DiagnosticDialog(onDismiss: () -> Unit) {
    val context = LocalContext.current
    val saved by produceState<SavedDiagnostic?>(null) {
        value = withContext(Dispatchers.IO) { CompositionDiagnostic.loadLatest(context) }
    }
    val bitmap by produceState<Bitmap?>(null, saved) {
        val file = saved?.imageFile?.takeIf { it.isFile }
        value = file?.let { withContext(Dispatchers.IO) { BitmapFactory.decodeFile(it.absolutePath) } }
    }
    Dialog(onDismissRequest = onDismiss) {
        Surface(shape = RoundedCornerShape(18.dp), color = LumiColors.SurfaceDark) {
            Column(
                Modifier
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState())
                    .padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text("上次推荐构图诊断", style = MaterialTheme.typography.titleMedium, color = LumiColors.TextPrimary)
                Text(
                    "黄框/点=模型主体  蓝线=本地边缘  红十字=原中心  绿框/环=建议成片",
                    fontSize = 11.sp,
                    color = LumiColors.TextMuted,
                )
                if (saved == null) {
                    Text("暂无推荐诊断记录，请先点击一次「AI 构图」。", fontSize = 13.sp, color = LumiColors.TextSecondary)
                } else {
                    bitmap?.let { bmp ->
                        Image(
                            bmp.asImageBitmap(),
                            contentDescription = "推荐构图叠加诊断图",
                            modifier = Modifier
                                .fillMaxWidth()
                                .aspectRatio(bmp.width.toFloat() / bmp.height.toFloat()),
                            contentScale = ContentScale.Fit,
                        )
                    }
                    Text(saved?.report.orEmpty(), fontSize = 11.sp, fontFamily = FontFamily.Monospace, color = LumiColors.TextSecondary)
                }
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                    TextButton(onDismiss) { Text("关闭", color = LumiColors.Ivory) }
                }
            }
        }
    }
}

@Composable
internal fun QualityScoreCard(score: PhotoQualityScore) {
    val gradeColor = when (score.grade) {
        "S" -> LumiColors.Emerald
        "A" -> LumiColors.Ivory
        "B" -> LumiColors.Amber
        else -> Color(0xFFFFAB91)
    }
    Surface(
        shape = RoundedCornerShape(12.dp),
        color = Color(0x14FFFFFF),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(
            Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Text("${score.sceneKind.label}评估", color = LumiColors.TextPrimary, fontSize = 13.sp, fontWeight = FontWeight.Medium)
                    if (score.isStaticEstimate) {
                        Box(
                            modifier = Modifier
                                .clip(RoundedCornerShape(8.dp))
                                .background(Color(0x22FFFFFF))
                                .padding(horizontal = 5.dp, vertical = 1.dp),
                        ) {
                            Text("静态图分析", color = LumiColors.TextMuted, fontSize = 9.sp)
                        }
                    }
                }
                Text(
                    text = "${score.overall} 分 · ${score.grade} 级（待提升：${score.weakestDimension}）",
                    color = gradeColor,
                    fontSize = 11.sp,
                )
            }
            score.dimensionEntries.forEach { (label, value) ->
                Row(
                    Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text(label, color = LumiColors.TextMuted, fontSize = 11.sp, modifier = Modifier.width(52.dp))
                    Box(
                        Modifier
                            .weight(1f)
                            .height(4.dp)
                            .clip(RoundedCornerShape(2.dp))
                            .background(Color(0x24FFFFFF)),
                    ) {
                        Box(
                            Modifier
                                .fillMaxHeight()
                                .fillMaxWidth((value / 100f).coerceIn(0.05f, 1f))
                                .clip(RoundedCornerShape(2.dp))
                                .background(if (value >= 80) LumiColors.Emerald else LumiColors.Ivory),
                        )
                    }
                    Text("$value", color = LumiColors.TextPrimary, fontSize = 11.sp, fontFamily = FontFamily.Monospace, modifier = Modifier.width(24.dp))
                }
            }
            if (score.deductions.isNotEmpty()) {
                Text(
                    text = "扣分归因：" + score.deductions.joinToString(" · ") { it.displayText },
                    color = LumiColors.Amber,
                    fontSize = 10.sp,
                    lineHeight = 14.sp,
                )
            }
            score.nextShotTip?.let { tip ->
                Text(
                    text = "下张建议：$tip",
                    color = LumiColors.Ivory,
                    fontSize = 11.sp,
                    lineHeight = 15.sp,
                )
            }
        }
    }
}

@Composable
internal fun PostShotReviewDialog(
    review: PostShotReview,
    preferenceSummary: String,
    onDismiss: () -> Unit,
    onSavedCopy: (String?, String) -> Unit,
    onResetPreferences: () -> Unit,
    onRequestAiCritique: (suspend (Bitmap) -> Result<PhotoCritique>)? = null,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val previewBitmap by produceState<Bitmap?>(null, review.photoUri) {
        value = withContext(Dispatchers.IO) { PostShotRecrop.loadPreviewBitmap(context, review.photoUri, maxEdge = 1080) }
    }

    // Subject bounds: use capture-time metadata when present, or run on-device ML Kit detection for gallery history photos.
    var detectedSubject by remember(review.photoUri) { mutableStateOf<FaceBox?>(review.subjectBounds) }
    var detectedFace by remember(review.photoUri) { mutableStateOf<FaceBox?>(review.faceBox) }
    var detectingSubject by remember(review.photoUri) { mutableStateOf(false) }
    var computedScore by remember(review.photoUri) { mutableStateOf(review.qualityScore) }

    var aiCritique by remember(review.photoUri) { mutableStateOf<PhotoCritique?>(null) }
    var aiCritiqueLoading by remember(review.photoUri) { mutableStateOf(false) }
    var aiCritiqueError by remember(review.photoUri) { mutableStateOf<String?>(null) }
    var aiCritiqueExpanded by remember(review.photoUri) { mutableStateOf(false) }

    LaunchedEffect(previewBitmap, review.photoUri) {
        val bmp = previewBitmap ?: return@LaunchedEffect
        var subj = detectedSubject
        var face = detectedFace
        if (subj == null && face == null) {
            detectingSubject = true
            val found = withContext(Dispatchers.IO) { PostShotRecrop.detectSubjectInBitmap(bmp) }
            detectingSubject = false
            if (found != null) {
                subj = found.subjectBounds
                face = found.faceBox
                detectedSubject = subj
                detectedFace = face
            }
        }
        if (review.qualityScore == null || review.qualityScore.isStaticEstimate) {
            computedScore = withContext(Dispatchers.IO) {
                PhotoQualityEvaluator.evaluateStaticBitmap(bmp, subj, face)
            }
        }
    }

    val imageAspect = remember(previewBitmap) {
        previewBitmap?.let { it.width.toFloat() / it.height.toFloat().coerceAtLeast(1f) } ?: (3f / 4f)
    }

    var selectedAspect by remember(review.photoUri) { mutableStateOf(RecropAspect.ORIGINAL) }
    var straightenDeg by remember(review.photoUri) { mutableFloatStateOf(review.recommendedStraightenDeg) }
    var crop by remember(review.photoUri) { mutableStateOf(NormalizedCrop.FULL) }
    var selectedProposalId by remember(review.photoUri) { mutableStateOf<String?>(null) }
    var scoreExpanded by remember(review.photoUri) { mutableStateOf(false) }
    var saving by remember { mutableStateOf(false) }
    var prefText by remember(preferenceSummary) { mutableStateOf(preferenceSummary) }

    val proposals = remember(detectedSubject, detectedFace, imageAspect, selectedAspect) {
        PostShotRecrop.generateProposals(
            subjectBounds = detectedSubject,
            faceBox = detectedFace,
            imageAspect = imageAspect,
            aspect = selectedAspect,
        )
    }
    val activeProposal = proposals.firstOrNull { it.id == selectedProposalId }
    val hasEdit = !crop.isNearFullFrame() || abs(straightenDeg) >= 0.1f

    val lockedNormRatio = remember(selectedAspect, imageAspect) {
        selectedAspect.ratioWOverH?.let { it / imageAspect.coerceIn(0.25f, 4.0f) }
    }

    Dialog(
        onDismissRequest = { if (!saving) onDismiss() },
        properties = DialogProperties(
            usePlatformDefaultWidth = false,
            decorFitsSystemWindows = false,
        ),
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .background(LumiColors.Obsidian)
                .safeDrawingPadding(),
        ) {
            // 1. Top Editorial Action Bar
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 14.dp, vertical = 10.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Surface(
                    onClick = { if (!saving) onDismiss() },
                    shape = RoundedCornerShape(16.dp),
                    color = LumiColors.GlassSubtle,
                    border = BorderStroke(1.dp, LumiColors.Hairline),
                ) {
                    Text(
                        text = "‹ 返回",
                        color = LumiColors.TextPrimary,
                        fontSize = 12.sp,
                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
                    )
                }

                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    Text(
                        text = "拍后精裁 · 拉平",
                        color = LumiColors.TextPrimary,
                        fontSize = 14.sp,
                        fontWeight = FontWeight.Medium,
                    )
                    val subBadge = when {
                        detectingSubject -> "端侧正在识别主体…"
                        detectedFace != null -> "已定位人脸 · 眼睛黄金上三分"
                        detectedSubject != null -> "已定位主体 · 可拖拽微调"
                        else -> "拖动框体或四角自由精裁"
                    }
                    Text(
                        text = subBadge,
                        color = LumiColors.TextMuted,
                        fontSize = 10.sp,
                        maxLines = 1,
                    )
                }

                Button(
                    enabled = !saving && hasEdit && previewBitmap != null,
                    colors = ButtonDefaults.buttonColors(
                        containerColor = LumiColors.Ivory,
                        contentColor = LumiColors.IvoryInk,
                        disabledContainerColor = Color(0x20FFFFFF),
                        disabledContentColor = LumiColors.TextMuted,
                    ),
                    shape = RoundedCornerShape(18.dp),
                    contentPadding = PaddingValues(horizontal = 14.dp, vertical = 6.dp),
                    onClick = {
                        saving = true
                        val suffix = selectedProposalId ?: selectedAspect.wire
                        val label = activeProposal?.title ?: when {
                            abs(straightenDeg) >= 0.1f && crop.isNearFullFrame() -> "拉平精修"
                            selectedAspect != RecropAspect.ORIGINAL -> "${selectedAspect.label} 精裁"
                            else -> "自由精裁"
                        }
                        scope.launch {
                            val saved = try {
                                withContext(Dispatchers.IO) {
                                    PostShotRecrop.saveCroppedCopy(
                                        context = context,
                                        sourceUri = review.photoUri,
                                        crop = crop,
                                        suffix = suffix,
                                        straightenDeg = straightenDeg,
                                    )
                                }
                            } finally {
                                saving = false
                            }
                            onSavedCopy(
                                if (saved != null) selectedProposalId else null,
                                if (saved != null) "已保存「$label」高清副本（原图已保留）"
                                else "保存裁切副本失败，请检查存储权限。",
                            )
                            if (saved != null) onDismiss()
                        }
                    },
                ) {
                    Text(
                        text = if (saving) "保存中…" else "另存副本",
                        fontSize = 12.sp,
                        fontWeight = FontWeight.SemiBold,
                    )
                }
            }

            // 2. Compact Summary, Expandable Scene Score & On-Demand AI Director Critique
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 14.dp, vertical = 2.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = activeProposal?.subtitle ?: review.summary,
                        color = LumiColors.TextSecondary,
                        fontSize = 11.sp,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f),
                    )
                    Row(
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        modifier = Modifier.padding(start = 8.dp),
                    ) {
                        if (onRequestAiCritique != null && previewBitmap != null) {
                            Surface(
                                onClick = {
                                    if (aiCritique != null) {
                                        aiCritiqueExpanded = !aiCritiqueExpanded
                                    } else if (!aiCritiqueLoading) {
                                        val targetBmp = previewBitmap ?: return@Surface
                                        aiCritiqueLoading = true
                                        aiCritiqueError = null
                                        aiCritiqueExpanded = true
                                        scope.launch {
                                            val res = onRequestAiCritique(targetBmp)
                                            aiCritiqueLoading = false
                                            res.onSuccess { aiCritique = it }
                                                .onFailure { aiCritiqueError = it.message ?: "AI 点评暂不可用" }
                                        }
                                    }
                                },
                                shape = RoundedCornerShape(12.dp),
                                color = if (aiCritique != null) LumiColors.Emerald.copy(alpha = 0.22f) else Color(0x1CFFFFFF),
                                border = BorderStroke(
                                    1.dp,
                                    if (aiCritique != null) LumiColors.Emerald.copy(alpha = 0.65f) else LumiColors.Hairline,
                                ),
                            ) {
                                Text(
                                    text = when {
                                        aiCritiqueLoading -> "点评中…"
                                        aiCritique != null -> "AI点评 ${if (aiCritiqueExpanded) "▴" else "▾"}"
                                        else -> "AI 点评"
                                    },
                                    color = if (aiCritique != null) LumiColors.Emerald else LumiColors.Ivory,
                                    fontSize = 10.sp,
                                    fontWeight = FontWeight.SemiBold,
                                    modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp),
                                )
                            }
                        }
                        computedScore?.let { q ->
                            Surface(
                                onClick = { scoreExpanded = !scoreExpanded },
                                shape = RoundedCornerShape(12.dp),
                                color = Color(0x1CFFFFFF),
                                border = BorderStroke(1.dp, LumiColors.Hairline),
                            ) {
                                Text(
                                    text = "${q.overall}分·${q.grade} ${if (scoreExpanded) "▴" else "▾"}",
                                    color = if (q.grade == "S") LumiColors.Emerald else LumiColors.Ivory,
                                    fontSize = 10.sp,
                                    fontWeight = FontWeight.SemiBold,
                                    modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp),
                                )
                            }
                        }
                    }
                }
                if (scoreExpanded) {
                    computedScore?.let { QualityScoreCard(it) }
                }
                if (aiCritiqueExpanded) {
                    Surface(
                        shape = RoundedCornerShape(12.dp),
                        color = Color(0x1814221C),
                        border = BorderStroke(1.dp, LumiColors.Emerald.copy(alpha = 0.45f)),
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Column(
                            Modifier.padding(horizontal = 12.dp, vertical = 9.dp),
                            verticalArrangement = Arrangement.spacedBy(4.dp),
                        ) {
                            when {
                                aiCritiqueLoading -> Text("AI 摄影导师正在审片（仅发 512px 预览图）…", color = LumiColors.TextSecondary, fontSize = 11.sp)
                                aiCritique != null -> {
                                    val c = aiCritique!!
                                    Text("✦ 亮点：${c.highlight}", color = LumiColors.Emerald, fontSize = 11.sp, lineHeight = 15.sp)
                                    Text("△ 遗憾：${c.regret}", color = LumiColors.TextPrimary, fontSize = 11.sp, lineHeight = 15.sp)
                                    Text("→ 下张：${c.nextShotPlan}", color = LumiColors.Ivory, fontSize = 11.sp, lineHeight = 15.sp)
                                }
                                aiCritiqueError != null -> Text(aiCritiqueError!!, color = LumiColors.Amber, fontSize = 11.sp)
                            }
                        }
                    }
                }
            }

            // 3. Interactive Crop & Live Straighten Preview Stage
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f)
                    .padding(horizontal = 14.dp, vertical = 8.dp),
                contentAlignment = Alignment.Center,
            ) {
                val bmp = previewBitmap
                if (bmp != null) {
                    val inscribedScale = remember(bmp, straightenDeg) {
                        PostShotRecrop.inscribedScaleForRotation(
                            imageW = bmp.width.toFloat(),
                            imageH = bmp.height.toFloat(),
                            angleDeg = straightenDeg,
                        )
                    }
                    val zoomForInscribed = (1f / inscribedScale).coerceIn(1f, 2.2f)
                    Box(
                        modifier = Modifier
                            .aspectRatio(imageAspect)
                            .clip(RoundedCornerShape(10.dp))
                            .background(Color.Black)
                            .clipToBounds(),
                    ) {
                        Image(
                            bitmap = bmp.asImageBitmap(),
                            contentDescription = "二次构图与拉平预览",
                            contentScale = ContentScale.FillBounds,
                            modifier = Modifier
                                .fillMaxSize()
                                .graphicsLayer {
                                    rotationZ = straightenDeg
                                    scaleX = zoomForInscribed
                                    scaleY = zoomForInscribed
                                },
                        )

                        InteractiveCropOverlay(
                            crop = crop,
                            lockedNormRatio = lockedNormRatio,
                            onCropChange = { updated ->
                                crop = updated
                                selectedProposalId = "custom"
                            },
                            modifier = Modifier.fillMaxSize(),
                        )
                    }
                } else {
                    Text("正在加载照片…", color = LumiColors.TextMuted, fontSize = 13.sp)
                }
            }

            // 4. Bottom Editor Controls Dock (AI Proposals + Multi-Aspect + Straighten Slider)
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(LumiColors.SurfaceDark)
                    .padding(horizontal = 14.dp, vertical = 10.dp),
                verticalArrangement = Arrangement.spacedBy(9.dp),
            ) {
                // Row A: AI Recrop Proposals (one-tap starting points)
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(7.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    EditorChip(
                        label = "原图底片",
                        selected = selectedProposalId == null && selectedAspect == RecropAspect.ORIGINAL && crop.isNearFullFrame(),
                        onClick = {
                            selectedAspect = RecropAspect.ORIGINAL
                            selectedProposalId = null
                            crop = NormalizedCrop.FULL
                        },
                    )
                    proposals.forEach { proposal ->
                        EditorChip(
                            label = proposal.title,
                            selected = selectedProposalId == proposal.id,
                            accentEmerald = true,
                            onClick = {
                                selectedProposalId = proposal.id
                                crop = proposal.crop
                            },
                        )
                    }
                }

                // Row B: Multi-Aspect Ratio Switcher + Auto-Straighten Pill
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text("画幅", color = LumiColors.TextMuted, fontSize = 11.sp, modifier = Modifier.padding(end = 2.dp))
                    RecropAspect.entries.forEach { aspect ->
                        EditorChip(
                            label = aspect.label,
                            selected = selectedAspect == aspect,
                            onClick = {
                                selectedAspect = aspect
                                selectedProposalId = null
                                crop = PostShotRecrop.cropForAspect(
                                    subjectBounds = detectedSubject,
                                    faceBox = detectedFace,
                                    imageAspect = imageAspect,
                                    aspect = aspect,
                                )
                            },
                        )
                    }
                    val autoDeg = review.recommendedStraightenDeg
                    if (abs(autoDeg) >= 1.5f) {
                        val autoActive = abs(straightenDeg - autoDeg) < 0.15f
                        EditorChip(
                            label = "自动拉平 ${String.format(Locale.ROOT, "%+.1f°", autoDeg)}",
                            selected = autoActive,
                            accentEmerald = true,
                            onClick = {
                                straightenDeg = if (autoActive) 0f else autoDeg
                            },
                        )
                    }
                }

                // Row C: Fine Straighten Slider (-15° .. +15°)
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text("拉平", color = LumiColors.TextMuted, fontSize = 11.sp)
                    Slider(
                        value = straightenDeg,
                        onValueChange = { raw ->
                            straightenDeg = (raw * 10f).roundToInt() / 10f
                        },
                        valueRange = -15f..15f,
                        colors = SliderDefaults.colors(
                            thumbColor = LumiColors.Ivory,
                            activeTrackColor = LumiColors.Ivory,
                            inactiveTrackColor = Color(0x28FFFFFF),
                        ),
                        modifier = Modifier
                            .weight(1f)
                            .height(28.dp),
                    )
                    Text(
                        text = String.format(Locale.ROOT, "%+.1f°", straightenDeg),
                        color = if (abs(straightenDeg) >= 0.1f) LumiColors.Ivory else LumiColors.TextMuted,
                        fontSize = 11.sp,
                        fontFamily = FontFamily.Monospace,
                        modifier = Modifier
                            .width(44.dp)
                            .clickable(role = Role.Button) { straightenDeg = 0f },
                    )
                }

                // Row D: Compact Preference Footer
                Row(
                    Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = prefText,
                        color = LumiColors.TextMuted,
                        fontSize = 10.sp,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f),
                    )
                    Text(
                        text = "重置偏好",
                        fontSize = 10.sp,
                        color = LumiColors.Ivory,
                        modifier = Modifier
                            .clip(RoundedCornerShape(8.dp))
                            .clickable(role = Role.Button) {
                                onResetPreferences()
                                prefText = "正在学习你的拍摄偏好（已记录 0 次）"
                            }
                            .padding(horizontal = 6.dp, vertical = 2.dp),
                    )
                }
            }
        }
    }
}

@Composable
private fun EditorChip(
    label: String,
    selected: Boolean,
    accentEmerald: Boolean = false,
    onClick: () -> Unit,
) {
    val activeBg = if (accentEmerald) LumiColors.Emerald.copy(alpha = 0.22f) else LumiColors.IvoryMuted
    val activeBorder = if (accentEmerald) LumiColors.Emerald.copy(alpha = 0.72f) else LumiColors.Ivory
    val activeText = if (accentEmerald) LumiColors.Emerald else LumiColors.Ivory
    Surface(
        onClick = onClick,
        shape = RoundedCornerShape(14.dp),
        color = if (selected) activeBg else Color(0x18FFFFFF),
        border = BorderStroke(1.dp, if (selected) activeBorder else LumiColors.Hairline),
    ) {
        Text(
            text = label,
            color = if (selected) activeText else LumiColors.TextSecondary,
            fontSize = 11.sp,
            fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
            maxLines = 1,
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp),
        )
    }
}

@Composable
private fun InteractiveCropOverlay(
    crop: NormalizedCrop,
    lockedNormRatio: Float?,
    onCropChange: (NormalizedCrop) -> Unit,
    modifier: Modifier = Modifier,
) {
    val latestCrop by rememberUpdatedState(crop)
    val latestRatio by rememberUpdatedState(lockedNormRatio)
    val latestOnChange by rememberUpdatedState(onCropChange)
    var dragMode by remember { mutableStateOf(CropDragMode.NONE) }

    Canvas(
        modifier = modifier.pointerInput(Unit) {
            val minCrop = 0.22f
            detectDragGestures(
                onDragStart = { start ->
                    val w = size.width.toFloat().coerceAtLeast(1f)
                    val h = size.height.toFloat().coerceAtLeast(1f)
                    val c = latestCrop
                    val tl = Offset(c.left * w, c.top * h)
                    val tr = Offset(c.right * w, c.top * h)
                    val bl = Offset(c.left * w, c.bottom * h)
                    val br = Offset(c.right * w, c.bottom * h)
                    val hitRadius = 42.dp.toPx()
                    val corners = listOf(
                        CropDragMode.TOP_LEFT to hypot(start.x - tl.x, start.y - tl.y),
                        CropDragMode.TOP_RIGHT to hypot(start.x - tr.x, start.y - tr.y),
                        CropDragMode.BOTTOM_LEFT to hypot(start.x - bl.x, start.y - bl.y),
                        CropDragMode.BOTTOM_RIGHT to hypot(start.x - br.x, start.y - br.y),
                    )
                    val closest = corners.minBy { it.second }
                    dragMode = when {
                        closest.second <= hitRadius -> closest.first
                        start.x in tl.x..br.x && start.y in tl.y..br.y -> CropDragMode.MOVE
                        else -> CropDragMode.NONE
                    }
                },
                onDragEnd = { dragMode = CropDragMode.NONE },
                onDragCancel = { dragMode = CropDragMode.NONE },
                onDrag = { change, dragAmount ->
                    if (dragMode == CropDragMode.NONE) return@detectDragGestures
                    change.consume()
                    val wPx = size.width.toFloat().coerceAtLeast(1f)
                    val hPx = size.height.toFloat().coerceAtLeast(1f)
                    val dx = dragAmount.x / wPx
                    val dy = dragAmount.y / hPx
                    val c = latestCrop
                    val ratio = latestRatio
                    val next = when (dragMode) {
                        CropDragMode.MOVE -> {
                            val cw = c.width
                            val ch = c.height
                            val nl = (c.left + dx).coerceIn(0f, 1f - cw)
                            val nt = (c.top + dy).coerceIn(0f, 1f - ch)
                            NormalizedCrop(nl, nt, nl + cw, nt + ch)
                        }
                        CropDragMode.TOP_LEFT -> resizeFromAnchor(
                            anchorX = c.right,
                            anchorY = c.bottom,
                            rawW = c.right - (c.left + dx),
                            rawH = c.bottom - (c.top + dy),
                            maxW = c.right,
                            maxH = c.bottom,
                            minCrop = minCrop,
                            lockedRatio = ratio,
                            leftFromAnchor = true,
                            topFromAnchor = true,
                        )
                        CropDragMode.TOP_RIGHT -> resizeFromAnchor(
                            anchorX = c.left,
                            anchorY = c.bottom,
                            rawW = (c.right + dx) - c.left,
                            rawH = c.bottom - (c.top + dy),
                            maxW = 1f - c.left,
                            maxH = c.bottom,
                            minCrop = minCrop,
                            lockedRatio = ratio,
                            leftFromAnchor = false,
                            topFromAnchor = true,
                        )
                        CropDragMode.BOTTOM_LEFT -> resizeFromAnchor(
                            anchorX = c.right,
                            anchorY = c.top,
                            rawW = c.right - (c.left + dx),
                            rawH = (c.bottom + dy) - c.top,
                            maxW = c.right,
                            maxH = 1f - c.top,
                            minCrop = minCrop,
                            lockedRatio = ratio,
                            leftFromAnchor = true,
                            topFromAnchor = false,
                        )
                        CropDragMode.BOTTOM_RIGHT -> resizeFromAnchor(
                            anchorX = c.left,
                            anchorY = c.top,
                            rawW = (c.right + dx) - c.left,
                            rawH = (c.bottom + dy) - c.top,
                            maxW = 1f - c.left,
                            maxH = 1f - c.top,
                            minCrop = minCrop,
                            lockedRatio = ratio,
                            leftFromAnchor = false,
                            topFromAnchor = false,
                        )
                        CropDragMode.NONE -> c
                    }
                    latestOnChange(next)
                },
            )
        },
    ) {
        val w = size.width
        val h = size.height
        val l = crop.left * w
        val t = crop.top * h
        val r = crop.right * w
        val b = crop.bottom * h
        val cw = (r - l).coerceAtLeast(1f)
        val ch = (b - t).coerceAtLeast(1f)

        // Dimmed outside scrim
        val scrim = Color(0xA6000000)
        if (t > 0f) drawRect(scrim, Offset.Zero, Size(w, t))
        if (b < h) drawRect(scrim, Offset(0f, b), Size(w, h - b))
        if (l > 0f) drawRect(scrim, Offset(0f, t), Size(l, ch))
        if (r < w) drawRect(scrim, Offset(r, t), Size(w - r, ch))

        // Interior rule-of-thirds dashed grid
        val gridColor = Color.White.copy(alpha = 0.34f)
        val dash = PathEffect.dashPathEffect(floatArrayOf(5.dp.toPx(), 5.dp.toPx()))
        val gridStroke = 0.9.dp.toPx()
        drawLine(gridColor, Offset(l + cw / 3f, t), Offset(l + cw / 3f, b), gridStroke, pathEffect = dash)
        drawLine(gridColor, Offset(l + cw * 2f / 3f, t), Offset(l + cw * 2f / 3f, b), gridStroke, pathEffect = dash)
        drawLine(gridColor, Offset(l, t + ch / 3f), Offset(r, t + ch / 3f), gridStroke, pathEffect = dash)
        drawLine(gridColor, Offset(l, t + ch * 2f / 3f), Offset(r, t + ch * 2f / 3f), gridStroke, pathEffect = dash)

        // Outer crop border
        drawRect(
            color = LumiColors.Ivory.copy(alpha = 0.85f),
            topLeft = Offset(l, t),
            size = Size(cw, ch),
            style = Stroke(width = 1.2.dp.toPx()),
        )

        // 4 L-shaped tactile corner handles
        val handleLen = minOf(18.dp.toPx(), cw * 0.25f, ch * 0.25f)
        val handleStroke = 3.dp.toPx()
        val handleColor = LumiColors.Ivory
        // TL
        drawLine(handleColor, Offset(l, t), Offset(l + handleLen, t), handleStroke, cap = StrokeCap.Round)
        drawLine(handleColor, Offset(l, t), Offset(l, t + handleLen), handleStroke, cap = StrokeCap.Round)
        // TR
        drawLine(handleColor, Offset(r, t), Offset(r - handleLen, t), handleStroke, cap = StrokeCap.Round)
        drawLine(handleColor, Offset(r, t), Offset(r, t + handleLen), handleStroke, cap = StrokeCap.Round)
        // BL
        drawLine(handleColor, Offset(l, b), Offset(l + handleLen, b), handleStroke, cap = StrokeCap.Round)
        drawLine(handleColor, Offset(l, b), Offset(l, b - handleLen), handleStroke, cap = StrokeCap.Round)
        // BR
        drawLine(handleColor, Offset(r, b), Offset(r - handleLen, b), handleStroke, cap = StrokeCap.Round)
        drawLine(handleColor, Offset(r, b), Offset(r, b - handleLen), handleStroke, cap = StrokeCap.Round)
    }
}

private fun resizeFromAnchor(
    anchorX: Float,
    anchorY: Float,
    rawW: Float,
    rawH: Float,
    maxW: Float,
    maxH: Float,
    minCrop: Float,
    lockedRatio: Float?,
    leftFromAnchor: Boolean,
    topFromAnchor: Boolean,
): NormalizedCrop {
    val safeMaxW = maxW.coerceAtLeast(minCrop)
    val safeMaxH = maxH.coerceAtLeast(minCrop)
    val (w, h) = if (lockedRatio == null) {
        rawW.coerceIn(minCrop, safeMaxW) to rawH.coerceIn(minCrop, safeMaxH)
    } else {
        val maxHForRatio = min(safeMaxH, safeMaxW / lockedRatio)
        val minHForRatio = max(minCrop, minCrop / lockedRatio).coerceAtMost(maxHForRatio)
        val blendedH = ((rawH + rawW / lockedRatio) * 0.5f).coerceIn(minHForRatio, maxHForRatio)
        (blendedH * lockedRatio) to blendedH
    }
    val left = if (leftFromAnchor) (anchorX - w).coerceIn(0f, 1f - w) else anchorX.coerceIn(0f, 1f - w)
    val top = if (topFromAnchor) (anchorY - h).coerceIn(0f, 1f - h) else anchorY.coerceIn(0f, 1f - h)
    return NormalizedCrop(
        left = left,
        top = top,
        right = (left + w).coerceIn(left + 0.05f, 1f),
        bottom = (top + h).coerceIn(top + 0.05f, 1f),
    )
}
