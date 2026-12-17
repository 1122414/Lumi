package com.lumi.camera.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import com.lumi.camera.BuildConfig
import com.lumi.camera.update.AppUpdater
import com.lumi.camera.update.InstallLaunchResult
import com.lumi.camera.update.ReleaseInfo
import com.lumi.camera.update.UpdateCheckResult
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import com.lumi.camera.network.HttpCancellation

private sealed class UpdateDialogUiState {
    data object Verifying : UpdateDialogUiState()
    data object Checking : UpdateDialogUiState()
    data class UpToDate(val latestTag: String?) : UpdateDialogUiState()
    data class Available(val release: ReleaseInfo, val cachedApk: File?) : UpdateDialogUiState()
    data class Downloading(
        val release: ReleaseInfo,
        val downloadedBytes: Long,
        val totalBytes: Long,
    ) : UpdateDialogUiState()
    data class ReadyToInstall(
        val release: ReleaseInfo,
        val apkFile: File,
        val needsPermission: Boolean,
    ) : UpdateDialogUiState()
    data class Error(val message: String, val fallbackReleaseUrl: String = AppUpdater.RELEASES_PAGE_URL) : UpdateDialogUiState()
}

@Composable
internal fun AppUpdateDialog(
    initialRelease: ReleaseInfo?,
    onReleaseDiscovered: (ReleaseInfo?) -> Unit,
    onMessage: (String) -> Unit,
    onDismiss: () -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var uiState by remember { mutableStateOf<UpdateDialogUiState>(UpdateDialogUiState.Checking) }
    var downloadJob by remember { mutableStateOf<Job?>(null) }
    var currentDownload by remember { mutableStateOf<HttpCancellation?>(null) }

    suspend fun showAvailable(release: ReleaseInfo) {
        uiState = UpdateDialogUiState.Verifying
        uiState = try {
            val cached = withContext(Dispatchers.IO) { AppUpdater.cachedApkFile(context, release) }
            UpdateDialogUiState.Available(release, cached)
        } catch (e: java.io.IOException) {
            UpdateDialogUiState.Error(e.message.orEmpty(), release.htmlUrl)
        }
    }

    fun triggerCheck() {
        uiState = UpdateDialogUiState.Checking
        scope.launch {
            val result = withContext(Dispatchers.IO) {
                AppUpdater.checkLatestRelease(currentVersion = BuildConfig.VERSION_NAME)
            }
            when (result) {
                is UpdateCheckResult.UpdateAvailable -> {
                    onReleaseDiscovered(result.release)
                    showAvailable(result.release)
                }
                is UpdateCheckResult.UpToDate -> {
                    onReleaseDiscovered(null)
                    withContext(Dispatchers.IO) { AppUpdater.cleanupOldApks(context) }
                    uiState = UpdateDialogUiState.UpToDate(result.latestTag)
                }
                is UpdateCheckResult.Failed -> {
                    uiState = UpdateDialogUiState.Error(result.message)
                }
            }
        }
    }

    fun triggerInstall(release: ReleaseInfo, apkFile: File) {
        uiState = UpdateDialogUiState.Verifying
        scope.launch {
            when (val launch = AppUpdater.launchApkInstaller(context, release, apkFile)) {
                InstallLaunchResult.Launched -> {
                    uiState = UpdateDialogUiState.ReadyToInstall(release, apkFile, needsPermission = false)
                    onMessage("已拉起系统安装界面")
                }
                InstallLaunchResult.NeedsUnknownSourcesPermission ->
                    uiState = UpdateDialogUiState.ReadyToInstall(release, apkFile, needsPermission = true)
                is InstallLaunchResult.Failed -> uiState = UpdateDialogUiState.Error(launch.message, release.htmlUrl)
            }
        }
    }

    fun startDownload(release: ReleaseInfo) {
        val asset = release.apkAsset
        if (asset == null) {
            AppUpdater.openReleasePage(context, release.htmlUrl)
            return
        }
        val cancellation = HttpCancellation()
        currentDownload = cancellation
        uiState = UpdateDialogUiState.Downloading(release, 0L, asset.sizeBytes)
        downloadJob = scope.launch {
            try {
                val apkFile = withContext(Dispatchers.IO) {
                    AppUpdater.downloadApk(
                        context = context,
                        release = release,
                        cancellation = cancellation,
                        onProgress = { downloaded, total ->
                            scope.launch(Dispatchers.Main.immediate) {
                                if (!cancellation.isCancelled) {
                                    uiState = UpdateDialogUiState.Downloading(release, downloaded, total)
                                }
                            }
                        },
                    )
                }
                if (!cancellation.isCancelled) {
                    triggerInstall(release, apkFile)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (t: Exception) {
                if (cancellation.isCancelled) {
                    uiState = UpdateDialogUiState.Available(release, null)
                    onMessage("已取消下载")
                } else {
                    uiState = UpdateDialogUiState.Error(
                        message = t.message?.takeIf { it.isNotBlank() } ?: "下载安装包失败，请检查网络后重试。",
                        fallbackReleaseUrl = release.htmlUrl,
                    )
                }
            }
        }
    }

    LaunchedEffect(Unit) {
        if (initialRelease == null) {
            triggerCheck()
        } else showAvailable(initialRelease)
    }

    DisposableEffect(Unit) {
        onDispose {
            currentDownload?.cancel()
            downloadJob?.cancel()
        }
    }

    val isDownloading = uiState is UpdateDialogUiState.Downloading

    Dialog(onDismissRequest = { if (!isDownloading) onDismiss() }) {
        Surface(
            shape = RoundedCornerShape(20.dp),
            color = LumiColors.SurfaceDark,
            border = BorderStroke(1.dp, LumiColors.Hairline),
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(18.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column {
                        Text(
                            text = "应用更新",
                            color = LumiColors.TextPrimary,
                            fontSize = 16.sp,
                            fontWeight = FontWeight.Medium,
                        )
                        Text(
                            text = "当前版本 v${BuildConfig.VERSION_NAME}",
                            color = LumiColors.TextMuted,
                            fontSize = 11.sp,
                            fontFamily = FontFamily.Monospace,
                        )
                    }
                    if (!isDownloading) {
                        TextButton(onClick = onDismiss) {
                            Text("关闭", color = LumiColors.TextSecondary, fontSize = 13.sp)
                        }
                    }
                }

                HorizontalDivider(color = LumiColors.Hairline)

                when (val state = uiState) {
                    UpdateDialogUiState.Verifying -> Text("正在校验安装包…", color = LumiColors.TextSecondary)
                    UpdateDialogUiState.Checking -> {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(vertical = 18.dp),
                            horizontalArrangement = Arrangement.spacedBy(12.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            CircularProgressIndicator(
                                modifier = Modifier.size(20.dp),
                                strokeWidth = 2.dp,
                                color = LumiColors.Emerald,
                            )
                            Text(
                                text = "正在从 GitHub Releases 检查最新版本…",
                                color = LumiColors.TextSecondary,
                                fontSize = 13.sp,
                            )
                        }
                    }

                    is UpdateDialogUiState.UpToDate -> {
                        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            Text(
                                text = "当前已是最新版本",
                                color = LumiColors.Emerald,
                                fontSize = 14.sp,
                                fontWeight = FontWeight.Medium,
                            )
                            Text(
                                text = state.latestTag?.let { "最新 Release：$it（已安装 v${BuildConfig.VERSION_NAME}）" }
                                    ?: "仓库暂未发布更新的 Release 版本。",
                                color = LumiColors.TextSecondary,
                                fontSize = 12.sp,
                            )
                        }
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.End,
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            TextButton(onClick = ::triggerCheck) {
                                Text("重新检查", color = LumiColors.Ivory, fontSize = 13.sp)
                            }
                        }
                    }

                    is UpdateDialogUiState.Available -> {
                        val release = state.release
                        val asset = release.apkAsset
                        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                Text(
                                    text = "发现新版本 ${release.tagName}",
                                    color = LumiColors.Emerald,
                                    fontSize = 15.sp,
                                    fontWeight = FontWeight.SemiBold,
                                )
                            }
                            if (asset != null) {
                                val sizeLabel = AppUpdater.formatBytes(asset.sizeBytes).takeIf { it.isNotEmpty() }
                                Text(
                                    text = if (sizeLabel != null) "匹配安装包：${asset.name}（$sizeLabel）" else "匹配安装包：${asset.name}",
                                    color = LumiColors.TextMuted,
                                    fontSize = 11.sp,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            } else {
                                Text(
                                    text = "该 Release 中未找到适配当前架构的 APK，可前往 Releases 页面手动查看。",
                                    color = LumiColors.Amber,
                                    fontSize = 12.sp,
                                )
                            }
                            if (release.releaseNotes.isNotBlank()) {
                                Box(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .heightIn(max = 180.dp)
                                        .clip(RoundedCornerShape(12.dp))
                                        .background(Color(0x14FFFFFF))
                                        .verticalScroll(rememberScrollState())
                                        .padding(10.dp),
                                ) {
                                    Text(
                                        text = release.releaseNotes,
                                        color = LumiColors.TextSecondary,
                                        fontSize = 12.sp,
                                        lineHeight = 17.sp,
                                    )
                                }
                            }
                        }

                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            TextButton(onClick = { AppUpdater.openReleasePage(context, release.htmlUrl) }) {
                                Text("浏览器查看", color = LumiColors.TextSecondary, fontSize = 12.sp)
                            }
                            Button(
                                onClick = {
                                    val cached = state.cachedApk
                                    if (cached != null) triggerInstall(release, cached)
                                    else startDownload(release)
                                },
                                colors = ButtonDefaults.buttonColors(
                                    containerColor = LumiColors.Ivory,
                                    contentColor = LumiColors.IvoryInk,
                                ),
                            ) {
                                Text(
                                    text = when {
                                        asset == null -> "打开 Releases"
                                        state.cachedApk != null -> "立即安装"
                                        else -> "立即下载更新"
                                    },
                                    fontSize = 13.sp,
                                    fontWeight = FontWeight.SemiBold,
                                )
                            }
                        }
                    }

                    is UpdateDialogUiState.Downloading -> {
                        val hasTotal = state.totalBytes > 0L
                        val progress = if (hasTotal) {
                            (state.downloadedBytes.toFloat() / state.totalBytes.toFloat()).coerceIn(0f, 1f)
                        } else {
                            null
                        }
                        val pctText = progress?.let { "${(it * 100).toInt()}%" } ?: "下载中…"
                        val bytesText = if (hasTotal) {
                            "${AppUpdater.formatBytes(state.downloadedBytes)} / ${AppUpdater.formatBytes(state.totalBytes)}"
                        } else {
                            AppUpdater.formatBytes(state.downloadedBytes)
                        }
                        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                            ) {
                                Text(
                                    text = "正在下载 ${state.release.tagName}",
                                    color = LumiColors.TextPrimary,
                                    fontSize = 13.sp,
                                    fontWeight = FontWeight.Medium,
                                )
                                Text(
                                    text = pctText,
                                    color = LumiColors.Emerald,
                                    fontSize = 13.sp,
                                    fontFamily = FontFamily.Monospace,
                                    fontWeight = FontWeight.SemiBold,
                                )
                            }
                            if (progress != null) {
                                LinearProgressIndicator(
                                    progress = { progress },
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .clip(RoundedCornerShape(4.dp)),
                                    color = LumiColors.Emerald,
                                    trackColor = Color(0x24FFFFFF),
                                )
                            } else {
                                LinearProgressIndicator(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .clip(RoundedCornerShape(4.dp)),
                                    color = LumiColors.Emerald,
                                    trackColor = Color(0x24FFFFFF),
                                )
                            }
                            Text(
                                text = bytesText,
                                color = LumiColors.TextMuted,
                                fontSize = 11.sp,
                                fontFamily = FontFamily.Monospace,
                            )
                        }
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.End,
                        ) {
                            TextButton(
                                onClick = {
                                    currentDownload?.cancel()
                                },
                            ) {
                                Text("取消下载", color = LumiColors.TextSecondary, fontSize = 13.sp)
                            }
                        }
                    }

                    is UpdateDialogUiState.ReadyToInstall -> {
                        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            Text(
                                text = "安装包 ${state.release.tagName} 已就绪",
                                color = LumiColors.Emerald,
                                fontSize = 14.sp,
                                fontWeight = FontWeight.Medium,
                            )
                            val detail = when {
                                state.needsPermission ->
                                    "系统尚未授予 Lumi「安装未知应用」权限。请先前往系统设置开启，返回后点击「立即安装」（无需重新下载）。"
                                else -> "如未自动弹出安装确认页，可点击下方按钮手动拉起系统安装器。"
                            }
                            Text(
                                text = detail,
                                color = if (state.needsPermission) LumiColors.Amber else LumiColors.TextSecondary,
                                fontSize = 12.sp,
                                lineHeight = 17.sp,
                            )
                        }
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.End,
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            if (state.needsPermission) {
                                TextButton(onClick = { AppUpdater.openUnknownSourcesSettings(context) }) {
                                    Text("去开启权限", color = LumiColors.Ivory, fontSize = 13.sp)
                                }
                            }
                            Button(
                                onClick = { triggerInstall(state.release, state.apkFile) },
                                colors = ButtonDefaults.buttonColors(
                                    containerColor = LumiColors.Ivory,
                                    contentColor = LumiColors.IvoryInk,
                                ),
                            ) {
                                Text("立即安装", fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
                            }
                        }
                    }

                    is UpdateDialogUiState.Error -> {
                        Text(
                            text = state.message,
                            color = LumiColors.Amber,
                            fontSize = 13.sp,
                            lineHeight = 18.sp,
                        )
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            TextButton(onClick = { AppUpdater.openReleasePage(context, state.fallbackReleaseUrl) }) {
                                Text("浏览器打开", color = LumiColors.TextSecondary, fontSize = 12.sp)
                            }
                            Button(
                                onClick = ::triggerCheck,
                                colors = ButtonDefaults.buttonColors(
                                    containerColor = LumiColors.Ivory,
                                    contentColor = LumiColors.IvoryInk,
                                ),
                            ) {
                                Text("重试", fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
                            }
                        }
                    }
                }
            }
        }
    }
}
