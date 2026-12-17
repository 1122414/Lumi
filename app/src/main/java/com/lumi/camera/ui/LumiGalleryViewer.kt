package com.lumi.camera.ui

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.IntentFilter
import android.content.Intent
import android.os.Build
import android.service.chooser.ChooserResult
import androidx.core.content.ContextCompat
import androidx.core.content.IntentCompat
import androidx.compose.runtime.DisposableEffect
import java.util.UUID
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.calculatePan
import androidx.compose.foundation.gestures.calculateZoom
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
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
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.lumi.camera.gallery.GalleryPhotoItem
import com.lumi.camera.gallery.LumiGalleryStore
import com.lumi.camera.gallery.PhotoExifInfo
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

@Composable
internal fun LumiGalleryViewerDialog(
    photos: List<GalleryPhotoItem>,
    initialIndex: Int = 0,
    onOpenRecrop: (GalleryPhotoItem) -> Unit,
    onDeletePhoto: (GalleryPhotoItem) -> Unit,
    onSharePhoto: (GalleryPhotoItem) -> Unit = {},
    onDismiss: () -> Unit,
) {
    if (photos.isEmpty()) {
        LaunchedEffect(Unit) { onDismiss() }
        return
    }
    val context = LocalContext.current
    val sharePhoto = rememberPhotoChooser(onSharePhoto)
    val safeInitial = initialIndex.coerceIn(0, photos.lastIndex)
    val pagerState = rememberPagerState(initialPage = safeInitial, pageCount = { photos.size })
    var showExif by remember { mutableStateOf(true) }
    var pendingDelete by remember { mutableStateOf<GalleryPhotoItem?>(null) }
    var pageZoomed by remember { mutableStateOf(false) }

    val currentItem = photos.getOrNull(pagerState.currentPage) ?: photos.first()
    val exifInfo by produceState<PhotoExifInfo?>(null, currentItem.uri) {
        value = withContext(Dispatchers.IO) {
            LumiGalleryStore.readExif(context, currentItem)
        }
    }

    LaunchedEffect(pagerState.currentPage) {
        pageZoomed = false
    }

    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(
            usePlatformDefaultWidth = false,
            decorFitsSystemWindows = false,
        ),
    ) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(LumiColors.Obsidian)
                .safeDrawingPadding(),
        ) {
            HorizontalPager(
                state = pagerState,
                key = { page -> photos.getOrNull(page)?.id ?: page },
                userScrollEnabled = !pageZoomed,
                modifier = Modifier.fillMaxSize(),
            ) { page ->
                val item = photos.getOrNull(page) ?: return@HorizontalPager
                ZoomableGalleryPage(
                    item = item,
                    onZoomedChange = { zoomed ->
                        if (photos.getOrNull(pagerState.currentPage)?.id == item.id) {
                            pageZoomed = zoomed
                        }
                    },
                )
            }

            // Top editorial bar
            Row(
                modifier = Modifier
                    .align(Alignment.TopCenter)
                    .fillMaxWidth()
                    .background(Color(0xB309090B))
                    .padding(horizontal = 14.dp, vertical = 10.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Surface(
                    onClick = onDismiss,
                    shape = RoundedCornerShape(16.dp),
                    color = LumiColors.GlassSubtle,
                    border = BorderStroke(1.dp, LumiColors.Hairline),
                ) {
                    Text(
                        text = "‹ 返回",
                        color = LumiColors.TextPrimary,
                        fontSize = 12.sp,
                        fontWeight = FontWeight.Medium,
                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
                    )
                }

                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    Text(
                        text = "${pagerState.currentPage + 1} / ${photos.size}",
                        color = LumiColors.TextPrimary,
                        fontSize = 13.sp,
                        fontFamily = FontFamily.Monospace,
                        fontWeight = FontWeight.Medium,
                    )
                    if (photos.size == LumiGalleryStore.MAX_ITEMS) {
                        Text("仅显示最近 ${LumiGalleryStore.MAX_ITEMS} 张", color = LumiColors.TextSecondary, fontSize = 11.sp)
                    }
                    val dateText = currentItem.formattedDate()
                    if (dateText.isNotBlank()) {
                        Text(
                            text = dateText,
                            color = LumiColors.TextSecondary,
                            fontSize = 10.sp,
                        )
                    }
                }

                Surface(
                    onClick = { showExif = !showExif },
                    shape = RoundedCornerShape(16.dp),
                    color = if (showExif) LumiColors.IvoryMuted else LumiColors.GlassSubtle,
                    border = BorderStroke(1.dp, if (showExif) LumiColors.Ivory else LumiColors.Hairline),
                ) {
                    Text(
                        text = "参数",
                        color = if (showExif) LumiColors.Ivory else LumiColors.TextSecondary,
                        fontSize = 12.sp,
                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
                    )
                }
            }

            // Bottom EXIF + action bar
            Column(
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .fillMaxWidth()
                    .background(Color(0xCC09090B))
                    .padding(horizontal = 16.dp, vertical = 12.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                if (showExif) {
                    Text(
                        text = exifInfo?.summaryLine() ?: "读取拍摄参数…",
                        color = LumiColors.TextSecondary,
                        fontSize = 11.sp,
                        fontFamily = FontFamily.Monospace,
                        maxLines = 1,
                    )
                }
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceEvenly,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    GalleryActionChip(
                        label = "精裁 / 复盘",
                        primary = true,
                        onClick = { onOpenRecrop(currentItem) },
                    )
                    GalleryActionChip(
                        label = "分享",
                        onClick = { sharePhoto(currentItem) },
                    )
                    GalleryActionChip(
                        label = "删除",
                        danger = true,
                        onClick = { pendingDelete = currentItem },
                    )
                }
            }
        }
    }

    val toDelete = pendingDelete
    if (toDelete != null) {
        AlertDialog(
            onDismissRequest = { pendingDelete = null },
            containerColor = LumiColors.SurfaceDark,
            title = { Text("删除这张照片？", color = LumiColors.TextPrimary, fontSize = 16.sp) },
            text = {
                Text(
                    "将从系统相册 Pictures/Lumi 中移除，删除后无法恢复。",
                    color = LumiColors.TextSecondary,
                    fontSize = 13.sp,
                )
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        pendingDelete = null
                        onDeletePhoto(toDelete)
                    },
                ) {
                    Text("确认删除", color = LumiColors.Danger, fontWeight = FontWeight.SemiBold)
                }
            },
            dismissButton = {
                TextButton(onClick = { pendingDelete = null }) {
                    Text("取消", color = LumiColors.TextSecondary)
                }
            },
        )
    }
}

@Composable
private fun rememberPhotoChooser(onChosen: (GalleryPhotoItem) -> Unit): (GalleryPhotoItem) -> Unit {
    val context = LocalContext.current
    val callback by rememberUpdatedState(onChosen)
    val action = remember { "${context.packageName}.SHARE_CHOSEN.${UUID.randomUUID()}" }
    var pendingPhoto by remember { mutableStateOf<GalleryPhotoItem?>(null) }
    var sender by remember { mutableStateOf<PendingIntent?>(null) }
    DisposableEffect(context, action) {
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                val photo = pendingPhoto ?: return
                if (intent.getLongExtra("photo_id", -1) != photo.id) return
                val selected = if (Build.VERSION.SDK_INT >= 35) {
                    intent.getParcelableExtra(Intent.EXTRA_CHOOSER_RESULT, ChooserResult::class.java)?.selectedComponent
                } else null
                if (selected != null || IntentCompat.getParcelableExtra(intent,
                        Intent.EXTRA_CHOSEN_COMPONENT, ComponentName::class.java) != null) callback(photo)
                pendingPhoto = null
            }
        }
        ContextCompat.registerReceiver(context, receiver, IntentFilter(action), ContextCompat.RECEIVER_NOT_EXPORTED)
        onDispose {
            sender?.cancel()
            context.unregisterReceiver(receiver)
        }
    }
    return { photo ->
        pendingPhoto = photo
        val flags = PendingIntent.FLAG_CANCEL_CURRENT or PendingIntent.FLAG_ONE_SHOT or
            (if (Build.VERSION.SDK_INT >= 31) PendingIntent.FLAG_MUTABLE else 0)
        val result = PendingIntent.getBroadcast(context, 0,
            Intent(action).setPackage(context.packageName).putExtra("photo_id", photo.id), flags)
        sender = result
        val share = Intent(Intent.ACTION_SEND).apply {
            type = "image/jpeg"
            putExtra(Intent.EXTRA_STREAM, photo.uri)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        context.startActivity(Intent.createChooser(share, "分享照片", result.intentSender))
    }
}

@Composable
private fun ZoomableGalleryPage(
    item: GalleryPhotoItem,
    onZoomedChange: (Boolean) -> Unit,
) {
    val preview = galleryPreview(item.uri, 1600)
    var scale by remember(item.uri) { mutableFloatStateOf(1f) }
    var offset by remember(item.uri) { mutableStateOf(Offset.Zero) }
    val latestOnZoomedChange by rememberUpdatedState(onZoomedChange)

    Box(
        modifier = Modifier
            .fillMaxSize()
            .pointerInput(item.uri) {
                detectTapGestures(
                    onDoubleTap = {
                        if (scale > 1.05f) {
                            scale = 1f
                            offset = Offset.Zero
                            latestOnZoomedChange(false)
                        } else {
                            scale = 2.5f
                            latestOnZoomedChange(true)
                        }
                    },
                )
            }
            .pointerInput(item.uri) {
                awaitEachGesture {
                    awaitFirstDown(requireUnconsumed = false)
                    do {
                        val event = awaitPointerEvent()
                        val pressedCount = event.changes.count { it.pressed }
                        if (pressedCount >= 2 || scale > 1.02f) {
                            val zoomChange = if (pressedCount >= 2) event.calculateZoom() else 1f
                            val panChange = event.calculatePan()
                            val nextScale = (scale * zoomChange).coerceIn(1f, 4f)
                            scale = nextScale
                            if (nextScale <= 1.02f) {
                                offset = Offset.Zero
                                latestOnZoomedChange(false)
                            } else {
                                val maxOffsetX = (size.width * (nextScale - 1f)) / 2f
                                val maxOffsetY = (size.height * (nextScale - 1f)) / 2f
                                offset = Offset(
                                    (offset.x + panChange.x).coerceIn(-maxOffsetX, maxOffsetX),
                                    (offset.y + panChange.y).coerceIn(-maxOffsetY, maxOffsetY),
                                )
                                latestOnZoomedChange(true)
                            }
                            if (pressedCount >= 2 || nextScale > 1.02f) {
                                event.changes.forEach { if (it.pressed) it.consume() }
                            }
                        }
                    } while (event.changes.any { it.pressed })
                }
            },
        contentAlignment = Alignment.Center,
    ) {
        val bmp = (preview as? GalleryPreview.Loaded)?.bitmap
        if (bmp != null) {
            Image(
                bitmap = bmp.asImageBitmap(),
                contentDescription = item.displayName,
                contentScale = ContentScale.Fit,
                modifier = Modifier
                    .fillMaxSize()
                    .graphicsLayer {
                        scaleX = scale
                        scaleY = scale
                        translationX = offset.x
                        translationY = offset.y
                    },
            )
        } else {
            Spacer(Modifier.height(1.dp))
            Text(if (preview == GalleryPreview.Failed) "照片无法读取，可能已删除或损坏" else "加载照片中…", color = LumiColors.TextMuted, fontSize = 12.sp)
        }
    }
}

@Composable
private fun GalleryActionChip(
    label: String,
    primary: Boolean = false,
    danger: Boolean = false,
    onClick: () -> Unit,
) {
    val bg = when {
        primary -> LumiColors.Ivory
        else -> LumiColors.GlassSubtle
    }
    val fg = when {
        primary -> LumiColors.IvoryInk
        danger -> LumiColors.Danger
        else -> LumiColors.TextPrimary
    }
    val border = when {
        primary -> LumiColors.Ivory
        danger -> LumiColors.Danger.copy(alpha = 0.5f)
        else -> LumiColors.HairlineStrong
    }
    Surface(
        onClick = onClick,
        shape = RoundedCornerShape(18.dp),
        color = bg,
        border = BorderStroke(1.dp, border),
    ) {
        Text(
            text = label,
            color = fg,
            fontSize = 12.sp,
            fontWeight = if (primary) FontWeight.SemiBold else FontWeight.Medium,
            modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
        )
    }
}
