package com.lumi.camera.update

import android.content.Context
import android.content.Intent
import android.os.Build
import android.provider.Settings
import androidx.core.content.FileProvider
import androidx.core.net.toUri
import com.lumi.camera.BuildConfig
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.util.Locale

internal data class ReleaseAsset(
    val name: String,
    val downloadUrl: String,
    val sizeBytes: Long,
)

internal data class ReleaseInfo(
    val tagName: String,
    val title: String,
    val releaseNotes: String,
    val htmlUrl: String,
    val apkAsset: ReleaseAsset?,
)

internal sealed class UpdateCheckResult {
    data class UpdateAvailable(val release: ReleaseInfo) : UpdateCheckResult()
    data class UpToDate(val currentVersion: String, val latestTag: String?) : UpdateCheckResult()
    data class Failed(val message: String) : UpdateCheckResult()
}

internal sealed class InstallLaunchResult {
    data object Launched : InstallLaunchResult()
    data object NeedsUnknownSourcesPermission : InstallLaunchResult()
    data class Failed(val message: String) : InstallLaunchResult()
}

internal object AppUpdater {
    const val GITHUB_OWNER = "1122414"
    const val GITHUB_REPO = "Lumi"
    const val RELEASES_PAGE_URL = "https://github.com/$GITHUB_OWNER/$GITHUB_REPO/releases"
    private const val LATEST_RELEASE_API = "https://api.github.com/repos/$GITHUB_OWNER/$GITHUB_REPO/releases/latest"
    private const val MAX_API_BYTES = 262_144
    private const val MAX_APK_BYTES = 300L * 1024L * 1024L
    private const val MAX_REDIRECTS = 5
    private const val CONNECT_TIMEOUT_MS = 15_000
    private const val API_READ_TIMEOUT_MS = 15_000
    private const val DOWNLOAD_READ_TIMEOUT_MS = 30_000
    private val KNOWN_ABIS = listOf("arm64-v8a", "armeabi-v7a", "x86_64", "x86")
    private val SEMVER_REGEX = Regex("""^[vV]?(\d+)(?:\.(\d+))?(?:\.(\d+))?(?:-([0-9A-Za-z.-]+))?""")

    fun checkLatestRelease(
        currentVersion: String = BuildConfig.VERSION_NAME,
        supportedAbis: List<String> = Build.SUPPORTED_ABIS?.toList().orEmpty(),
        apiUrl: String = LATEST_RELEASE_API,
    ): UpdateCheckResult {
        var conn: HttpURLConnection? = null
        return try {
            val url = URL(apiUrl)
            if (!url.protocol.equals("https", ignoreCase = true)) {
                return UpdateCheckResult.Failed("仅支持 HTTPS 更新源")
            }
            conn = (url.openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = CONNECT_TIMEOUT_MS
                readTimeout = API_READ_TIMEOUT_MS
                instanceFollowRedirects = true
                useCaches = false
                setRequestProperty("Accept", "application/vnd.github+json")
                setRequestProperty("X-GitHub-Api-Version", "2022-11-28")
                setRequestProperty("User-Agent", "Lumi-Android/$currentVersion")
            }
            val code = conn.responseCode
            if (code == 404) {
                return UpdateCheckResult.UpToDate(currentVersion, null)
            }
            if (code == 403 || code == 429) {
                return UpdateCheckResult.Failed("GitHub 请求过于频繁（HTTP $code），请稍后再试。")
            }
            if (code !in 200..299) {
                return UpdateCheckResult.Failed("检查更新失败（HTTP $code），请稍后重试。")
            }
            val body = conn.inputStream.use { input ->
                val out = ByteArrayOutputStream()
                val buf = ByteArray(4096)
                while (true) {
                    val n = input.read(buf)
                    if (n < 0) break
                    if (out.size() + n > MAX_API_BYTES) throw IOException("Release payload too large")
                    out.write(buf, 0, n)
                }
                out.toString("UTF-8")
            }
            val release = parseReleaseJson(body, supportedAbis)
                ?: return UpdateCheckResult.Failed("未能解析 GitHub Release 信息。")
            if (isNewerVersion(release.tagName, currentVersion)) {
                UpdateCheckResult.UpdateAvailable(release)
            } else {
                UpdateCheckResult.UpToDate(currentVersion, release.tagName)
            }
        } catch (_: java.net.SocketTimeoutException) {
            UpdateCheckResult.Failed("连接 GitHub 超时，请检查网络后重试。")
        } catch (_: IOException) {
            UpdateCheckResult.Failed("无法连接 GitHub，请检查网络或代理设置。")
        } catch (_: Exception) {
            UpdateCheckResult.Failed("检查更新时发生异常，请稍后再试。")
        } finally {
            conn?.disconnect()
        }
    }

    internal fun parseReleaseJson(json: String, supportedAbis: List<String>): ReleaseInfo? {
        val root = runCatching { JSONObject(json) }.getOrNull() ?: return null
        if (root.optBoolean("draft", false)) return null
        val tagName = optCleanString(root, "tag_name")?.takeIf { it.isNotBlank() } ?: return null
        val title = optCleanString(root, "name")?.takeIf { it.isNotBlank() } ?: tagName
        val notes = optCleanString(root, "body").orEmpty().trim()
        val htmlUrl = optCleanString(root, "html_url")
            ?.takeIf { it.startsWith("https://", ignoreCase = true) }
            ?: RELEASES_PAGE_URL

        val assetsArray = root.optJSONArray("assets")
        val assets = buildList {
            if (assetsArray != null) {
                for (i in 0 until assetsArray.length()) {
                    val obj = assetsArray.optJSONObject(i) ?: continue
                    val name = optCleanString(obj, "name") ?: continue
                    val downloadUrl = optCleanString(obj, "browser_download_url") ?: continue
                    val size = obj.optLong("size", -1L)
                    add(ReleaseAsset(name = name, downloadUrl = downloadUrl, sizeBytes = size))
                }
            }
        }
        val selectedApk = selectBestApkAsset(assets, supportedAbis)
        return ReleaseInfo(
            tagName = tagName,
            title = title,
            releaseNotes = notes,
            htmlUrl = htmlUrl,
            apkAsset = selectedApk,
        )
    }

    private fun optCleanString(obj: JSONObject, key: String): String? {
        if (obj.isNull(key)) return null
        return obj.optString(key, "").takeIf { it.isNotEmpty() }
    }

    /**
     * Selects the best HTTPS `.apk` asset matching the device's supported ABIs in preference order,
     * falling back to a universal APK (one that does not embed any specific ABI name).
     */
    internal fun selectBestApkAsset(
        assets: List<ReleaseAsset>,
        supportedAbis: List<String>,
    ): ReleaseAsset? {
        val apks = assets.filter { asset ->
            asset.name.lowercase(Locale.ROOT).endsWith(".apk") &&
                asset.downloadUrl.startsWith("https://", ignoreCase = true)
        }
        if (apks.isEmpty()) return null

        // Prefer release-flavored APKs over debug-flavored ones when both exist.
        val sortedCandidates = apks.sortedBy { if ("debug" in it.name.lowercase(Locale.ROOT)) 1 else 0 }

        for (abi in supportedAbis) {
            val abiLower = abi.trim().lowercase(Locale.ROOT)
            if (abiLower.isEmpty()) continue
            val match = sortedCandidates.firstOrNull { abiLower in it.name.lowercase(Locale.ROOT) }
            if (match != null) return match
        }

        // Fallback: universal APK (contains none of the specific ABI identifiers).
        val universal = sortedCandidates.firstOrNull { asset ->
            val lower = asset.name.lowercase(Locale.ROOT)
            KNOWN_ABIS.none { abi -> abi in lower }
        }
        if (universal != null) return universal

        // Last resort only when supportedAbis is empty (e.g. host test with unknown ABI).
        return if (supportedAbis.isEmpty()) sortedCandidates.firstOrNull() else null
    }

    internal data class ParsedSemVer(
        val major: Int,
        val minor: Int,
        val patch: Int,
        val preRelease: String?,
    ) : Comparable<ParsedSemVer> {
        override fun compareTo(other: ParsedSemVer): Int {
            if (major != other.major) return major.compareTo(other.major)
            if (minor != other.minor) return minor.compareTo(other.minor)
            if (patch != other.patch) return patch.compareTo(other.patch)
            return when {
                preRelease == null && other.preRelease == null -> 0
                preRelease == null -> 1 // stable > pre-release
                other.preRelease == null -> -1
                else -> preRelease.compareTo(other.preRelease, ignoreCase = true)
            }
        }
    }

    internal fun parseSemVer(raw: String): ParsedSemVer? {
        val m = SEMVER_REGEX.find(raw.trim()) ?: return null
        val major = m.groupValues[1].toIntOrNull() ?: return null
        val minor = m.groupValues[2].toIntOrNull() ?: 0
        val patch = m.groupValues[3].toIntOrNull() ?: 0
        val pre = m.groupValues[4].takeIf { it.isNotBlank() }
        return ParsedSemVer(major, minor, patch, pre)
    }

    internal fun isNewerVersion(remoteTag: String, currentVersion: String): Boolean {
        val remote = parseSemVer(remoteTag) ?: return false
        val current = parseSemVer(currentVersion) ?: return false
        return remote > current
    }

    fun formatBytes(bytes: Long): String {
        if (bytes < 0L) return ""
        return when {
            bytes >= 1024L * 1024L -> String.format(Locale.ROOT, "%.1f MB", bytes / (1024.0 * 1024.0))
            bytes >= 1024L -> String.format(Locale.ROOT, "%.0f KB", bytes / 1024.0)
            else -> "$bytes B"
        }
    }

    fun cachedApkFile(context: Context, release: ReleaseInfo): File? {
        val asset = release.apkAsset ?: return null
        val dir = updatesDir(context)
        val file = File(dir, safeFileName(release.tagName, asset.name))
        if (!file.isFile) return null
        if (asset.sizeBytes > 0L && file.length() != asset.sizeBytes) return null
        if (!hasZipMagicHeader(file)) return null
        return file
    }

    fun cleanupOldApks(context: Context, keepFileName: String? = null) {
        val dir = updatesDir(context)
        dir.listFiles()?.forEach { f ->
            if (f.name != keepFileName) {
                runCatching { f.delete() }
            }
        }
    }

    /**
     * Streams the APK into `cacheDir/updates/` over HTTPS (validating redirects never downgrade to HTTP),
     * reports progress `(downloadedBytes, totalBytes)`, verifies ZIP/APK magic header, and commits atomically.
     */
    fun downloadApk(
        context: Context,
        release: ReleaseInfo,
        isCancelled: () -> Boolean,
        onProgress: (downloadedBytes: Long, totalBytes: Long) -> Unit,
    ): File {
        val asset = release.apkAsset ?: throw IOException("当前 Release 中没有适配本机架构的安装包")
        val dir = updatesDir(context).apply { if (!exists()) mkdirs() }
        val targetName = safeFileName(release.tagName, asset.name)
        val targetFile = File(dir, targetName)

        // Reuse valid already-downloaded APK if exact match exists.
        cachedApkFile(context, release)?.let { cached ->
            onProgress(cached.length(), cached.length())
            return cached
        }

        cleanupOldApks(context, keepFileName = targetName)
        val partFile = File(dir, "$targetName.part")
        runCatching { partFile.delete() }

        val conn = openHttpsWithSafeRedirects(asset.downloadUrl)
        try {
            val code = conn.responseCode
            if (code !in 200..299) {
                throw IOException("下载失败（HTTP $code）")
            }
            val contentLength = conn.contentLengthLong.takeIf { it > 0L } ?: asset.sizeBytes
            if (contentLength > MAX_APK_BYTES) {
                throw IOException("安装包体积异常，已中止下载")
            }

            var downloaded = 0L
            var lastReported = 0L
            conn.inputStream.use { input ->
                partFile.outputStream().use { output ->
                    val buf = ByteArray(16 * 1024)
                    while (true) {
                        if (isCancelled()) throw IOException("CANCELLED")
                        val n = input.read(buf)
                        if (n < 0) break
                        if (n == 0) continue
                        downloaded += n
                        if (downloaded > MAX_APK_BYTES) {
                            throw IOException("安装包体积超出上限")
                        }
                        output.write(buf, 0, n)
                        if (downloaded - lastReported >= 64 * 1024 || downloaded == contentLength) {
                            lastReported = downloaded
                            onProgress(downloaded, contentLength)
                        }
                    }
                    output.flush()
                }
            }

            if (isCancelled()) throw IOException("CANCELLED")
            if (downloaded <= 0L || !hasZipMagicHeader(partFile)) {
                throw IOException("下载的文件不是有效的 APK 安装包，请重试")
            }
            if (targetFile.exists()) targetFile.delete()
            if (!partFile.renameTo(targetFile)) {
                partFile.copyTo(targetFile, overwrite = true)
                partFile.delete()
            }
            onProgress(downloaded, if (contentLength > 0L) contentLength else downloaded)
            return targetFile
        } catch (t: Throwable) {
            runCatching { partFile.delete() }
            throw t
        } finally {
            conn.disconnect()
        }
    }

    private fun openHttpsWithSafeRedirects(initialUrl: String): HttpURLConnection {
        var currentUrl = initialUrl
        repeat(MAX_REDIRECTS + 1) { hop ->
            val parsed = URL(currentUrl)
            if (!parsed.protocol.equals("https", ignoreCase = true)) {
                throw IOException("仅允许通过 HTTPS 下载更新包")
            }
            val conn = (parsed.openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = CONNECT_TIMEOUT_MS
                readTimeout = DOWNLOAD_READ_TIMEOUT_MS
                instanceFollowRedirects = false
                useCaches = false
                setRequestProperty("User-Agent", "Lumi-Android/${BuildConfig.VERSION_NAME}")
                setRequestProperty("Accept", "application/octet-stream")
            }
            val code = conn.responseCode
            if (code in setOf(301, 302, 303, 307, 308)) {
                val location = conn.getHeaderField("Location")
                conn.disconnect()
                if (location.isNullOrBlank() || hop >= MAX_REDIRECTS) {
                    throw IOException("下载跳转失败（HTTP $code）")
                }
                currentUrl = URL(parsed, location).toString()
            } else {
                return conn
            }
        }
        throw IOException("下载跳转次数过多")
    }

    fun launchApkInstaller(context: Context, apkFile: File): InstallLaunchResult {
        if (!apkFile.isFile || !hasZipMagicHeader(apkFile)) {
            return InstallLaunchResult.Failed("安装包不存在或已损坏，请重新下载。")
        }
        if (!context.packageManager.canRequestPackageInstalls()) {
            return InstallLaunchResult.NeedsUnknownSourcesPermission
        }
        return try {
            val uri = FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", apkFile)
            val intent = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(uri, "application/vnd.android.package-archive")
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(intent)
            InstallLaunchResult.Launched
        } catch (_: Exception) {
            InstallLaunchResult.Failed("未能拉起系统安装界面，请稍后重试。")
        }
    }

    fun openUnknownSourcesSettings(context: Context): Boolean {
        return runCatching {
            val intent = Intent(
                Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                "package:${context.packageName}".toUri(),
            ).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(intent)
            true
        }.getOrDefault(false)
    }

    fun openReleasePage(context: Context, url: String = RELEASES_PAGE_URL) {
        if (!url.startsWith("https://", ignoreCase = true)) return
        runCatching {
            val intent = Intent(Intent.ACTION_VIEW, url.toUri()).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(intent)
        }
    }

    private fun updatesDir(context: Context): File = File(context.cacheDir, "updates")

    private fun safeFileName(tag: String, assetName: String): String {
        val cleanTag = tag.replace(Regex("[^0-9A-Za-z._-]"), "_").take(24)
        val cleanAsset = assetName.replace(Regex("[^0-9A-Za-z._-]"), "_").take(64)
        return "lumi_${cleanTag}_$cleanAsset".let { if (it.endsWith(".apk", ignoreCase = true)) it else "$it.apk" }
    }

    private fun hasZipMagicHeader(file: File): Boolean {
        if (file.length() < 4L) return false
        return runCatching {
            file.inputStream().use { input ->
                val header = ByteArray(4)
                input.read(header) == 4 &&
                    header[0] == 0x50.toByte() &&
                    header[1] == 0x4B.toByte() &&
                    header[2] == 0x03.toByte() &&
                    header[3] == 0x04.toByte()
            }
        }.getOrDefault(false)
    }
}
