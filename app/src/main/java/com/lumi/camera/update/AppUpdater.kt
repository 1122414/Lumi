package com.lumi.camera.update

import android.content.Context
import android.content.Intent
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.os.Build
import android.provider.Settings
import androidx.core.content.FileProvider
import androidx.core.net.toUri
import com.lumi.camera.BuildConfig
import com.lumi.camera.network.HttpCancellation
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.util.Locale
import java.security.MessageDigest
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

internal data class ReleaseAsset(
    val name: String,
    val downloadUrl: String,
    val sizeBytes: Long,
    val sha256: Set<String> = emptySet(),
)

internal data class ReleaseInfo(
    val tagName: String,
    val title: String,
    val releaseNotes: String,
    val htmlUrl: String,
    val apkAsset: ReleaseAsset?,
    val checksumAssets: List<ReleaseAsset> = emptyList(),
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
    private val ABI_TOKEN = Regex("""(?<![a-z0-9])(${KNOWN_ABIS.joinToString("|")})(?![a-z0-9])""")
    private val SEMVER_REGEX = Regex(
        """[vV]?(0|[1-9]\d*)\.(0|[1-9]\d*)\.(0|[1-9]\d*)(?:-([0-9A-Za-z-]+(?:\.[0-9A-Za-z-]+)*))?(?:\+[0-9A-Za-z-]+(?:\.[0-9A-Za-z-]+)*)?""",
    )
    private val HASH = Regex("""(?i)(?<![a-z0-9])[0-9a-f]{64}(?![a-z0-9])""")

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
                UpdateCheckResult.UpdateAvailable(resolveChecksums(release))
            } else {
                UpdateCheckResult.UpToDate(currentVersion, release.tagName)
            }
        } catch (e: ApkVerificationException) {
            UpdateCheckResult.Failed(e.message.orEmpty())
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
                    val digest = optCleanString(obj, "digest")?.takeIf { it.startsWith("sha256:", ignoreCase = true) }
                        ?.substringAfter(':')
                    add(ReleaseAsset(name, downloadUrl, size, listOfNotNull(digest, optCleanString(obj, "sha256")).toSet()))
                }
            }
        }
        val selectedApk = selectBestApkAsset(assets, supportedAbis)
        return ReleaseInfo(
            tagName = tagName,
            title = title,
            releaseNotes = notes,
            htmlUrl = htmlUrl,
            apkAsset = selectedApk?.copy(sha256 = selectedApk.sha256 + declaredHashes(notes, selectedApk.name,
                allowUnnamed = assets.count { it.name.endsWith(".apk", true) } == 1)),
            checksumAssets = assets.filter { asset ->
                selectedApk != null && (asset.name.equals("${selectedApk.name}.sha256", true) ||
                    asset.name.equals("${selectedApk.name}.sha256.txt", true) ||
                    asset.name.lowercase(Locale.ROOT) in setOf("sha256sums", "sha256sums.txt", "checksums.txt"))
            },
        )
    }

    internal fun declaredHashes(text: String, apkName: String, allowUnnamed: Boolean): Set<String> {
        val name = Regex("""(?<![\w.-])${Regex.escape(apkName)}(?![\w.-])""", RegexOption.IGNORE_CASE)
        // Accept sha256sum/BSD manifests and release notes with the digest below an APK heading.
        var appliesToApk = allowUnnamed
        var previousDigestLabel = false
        return buildSet {
            for (line in text.lineSequence()) {
                val namesApk = line.contains(".apk", ignoreCase = true)
                val selected = name.containsMatchIn(line)
                if (namesApk) appliesToApk = selected
                val digestLabel = line.contains("sha256", true) || line.contains("sha-256", true)
                val hashes = HASH.findAll(line).map { it.value.lowercase(Locale.ROOT) }.toList()
                if (appliesToApk && (selected || digestLabel || previousDigestLabel ||
                        HASH.matches(line.trim().trim('`')))) {
                    addAll(hashes)
                }
                previousDigestLabel = digestLabel && hashes.isEmpty()
            }
        }
    }

    private fun resolveChecksums(release: ReleaseInfo): ReleaseInfo {
        val apk = release.apkAsset ?: return release
        val hashes = apk.sha256.toMutableSet()
        for (sidecar in release.checksumAssets) {
            withDownloadConnection(sidecar.downloadUrl, HttpCancellation()) { conn, _ ->
                val bytes = ByteArrayOutputStream()
                conn.inputStream.use { input ->
                    val buffer = ByteArray(4096)
                    while (true) {
                        val count = input.read(buffer)
                        if (count < 0) break
                        if (bytes.size() + count > MAX_API_BYTES) throw ApkVerificationException("发布校验清单过大")
                        bytes.write(buffer, 0, count)
                    }
                }
                val declared = declaredHashes(bytes.toString("UTF-8"), apk.name,
                    allowUnnamed = sidecar.name.startsWith(apk.name + ".", true))
                if (declared.isEmpty()) throw ApkVerificationException("发布校验清单缺少所选 APK 的 SHA-256")
                hashes += declared
            }
        }
        return release.copy(apkAsset = apk.copy(sha256 = hashes))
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
                !asset.name.contains("unsigned", ignoreCase = true) &&
                asset.downloadUrl.startsWith("https://", ignoreCase = true)
        }
        if (apks.isEmpty()) return null

        // Prefer release-flavored APKs over debug-flavored ones when both exist.
        val sortedCandidates = apks.sortedBy { if ("debug" in it.name.lowercase(Locale.ROOT)) 1 else 0 }

        for (abi in supportedAbis) {
            val abiLower = abi.trim().lowercase(Locale.ROOT)
            if (abiLower.isEmpty()) continue
            val match = sortedCandidates.firstOrNull { asset ->
                ABI_TOKEN.findAll(asset.name.lowercase(Locale.ROOT)).any { it.value == abiLower }
            }
            if (match != null) return match
        }

        // Fallback: universal APK (contains none of the specific ABI identifiers).
        val universal = sortedCandidates.firstOrNull { asset ->
            val lower = asset.name.lowercase(Locale.ROOT)
            !ABI_TOKEN.containsMatchIn(lower)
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
                else -> compareIdentifiers(preRelease.split('.'), other.preRelease.split('.'))
            }
        }
    }

    private fun compareIdentifiers(left: List<String>, right: List<String>): Int {
        for ((a, b) in left.zip(right)) {
            val aNumeric = a.all(Char::isDigit)
            val bNumeric = b.all(Char::isDigit)
            val cmp = when {
                aNumeric && bNumeric && a.length != b.length -> a.length.compareTo(b.length)
                aNumeric != bNumeric -> if (aNumeric) -1 else 1
                else -> a.compareTo(b)
            }
            if (cmp != 0) return cmp
        }
        return left.size.compareTo(right.size)
    }

    internal fun parseSemVer(raw: String): ParsedSemVer? {
        val m = SEMVER_REGEX.matchEntire(raw.trim()) ?: return null
        val major = m.groupValues[1].toIntOrNull() ?: return null
        val minor = m.groupValues[2].toIntOrNull() ?: return null
        val patch = m.groupValues[3].toIntOrNull() ?: return null
        val pre = m.groupValues[4].takeIf { it.isNotBlank() }
        if (pre?.split('.')?.any { it.length > 1 && it.startsWith('0') && it.all(Char::isDigit) } == true) return null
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
        verifyApk(context, file, asset)
        return file
    }

    private val activeDownloads = mutableSetOf<File>()

    fun cleanupOldApks(context: Context) = synchronized(activeDownloads) {
        updatesDir(context).listFiles()?.filter {
            it.name.endsWith(".apk") && !it.name.endsWith(".part.apk") && it !in activeDownloads
        }?.forEach { it.delete() }
        Unit
    }

    fun downloadApk(
        context: Context,
        release: ReleaseInfo,
        cancellation: HttpCancellation,
        onProgress: (downloadedBytes: Long, totalBytes: Long) -> Unit,
    ): File {
        val asset = release.apkAsset ?: throw IOException("当前 Release 中没有适配本机架构的安装包")
        val dir = updatesDir(context).apply { mkdirs() }
        val target = File(dir, safeFileName(release.tagName, asset.name))
        return downloadAsset(target, asset, cancellation, onProgress, verify = { verifyApk(context, it, asset) })
    }

    internal fun downloadAsset(
        target: File,
        asset: ReleaseAsset,
        cancellation: HttpCancellation,
        onProgress: (Long, Long) -> Unit,
        verify: (File) -> Unit,
        open: (URL) -> HttpURLConnection = { it.openConnection() as HttpURLConnection },
    ): File {
        synchronized(activeDownloads) {
            if (!activeDownloads.add(target)) throw IOException("此安装包正在下载，请稍后重试")
        }
        var temporary: File? = null
        try {
            cancellation.checkActive()
            if (target.isFile) {
                verify(target)
                cancellation.checkActive()
                onProgress(target.length(), target.length())
                return target
            }
            val partFile = File.createTempFile("download-", ".part.apk", target.parentFile)
            temporary = partFile
            withDownloadConnection(asset.downloadUrl, cancellation, open) { conn, code ->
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
                            cancellation.checkActive()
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
            }
            cancellation.checkActive()
            verify(partFile)
            cancellation.checkActive()
            if (!partFile.renameTo(target)) throw IOException("无法保存已校验的安装包，请重试")
            onProgress(target.length(), target.length())
            return target
        } finally {
            try {
                temporary?.delete()
            } finally {
                synchronized(activeDownloads) { activeDownloads.remove(target) }
            }
        }
    }

    private fun <T> withDownloadConnection(
        initialUrl: String,
        cancellation: HttpCancellation,
        open: (URL) -> HttpURLConnection = { it.openConnection() as HttpURLConnection },
        consume: (HttpURLConnection, Int) -> T,
    ): T {
        var currentUrl = URL(initialUrl)
        repeat(MAX_REDIRECTS + 1) { hop ->
            cancellation.checkActive()
            if (!currentUrl.protocol.equals("https", ignoreCase = true)) throw IOException("仅允许通过 HTTPS 下载更新包")
            val conn = open(currentUrl)
            try {
                cancellation.attach(conn)
                conn.requestMethod = "GET"
                conn.connectTimeout = CONNECT_TIMEOUT_MS
                conn.readTimeout = DOWNLOAD_READ_TIMEOUT_MS
                conn.instanceFollowRedirects = false
                conn.useCaches = false
                conn.setRequestProperty("User-Agent", "Lumi-Android/${BuildConfig.VERSION_NAME}")
                conn.setRequestProperty("Accept", "application/octet-stream")
                val code = conn.responseCode
                if (code !in setOf(301, 302, 303, 307, 308)) return consume(conn, code)
                val location = conn.getHeaderField("Location")
                if (location.isNullOrBlank() || hop >= MAX_REDIRECTS) throw IOException("下载跳转失败（HTTP $code）")
                currentUrl = URL(currentUrl, location)
            } finally {
                cancellation.detach(conn)
                conn.disconnect()
            }
        }
        throw IOException("下载跳转次数过多")
    }

    internal data class ApkIdentity(val packageName: String, val versionCode: Long, val signers: Set<String>)
    private class ApkVerificationException(message: String) : IOException(message)

    @Suppress("DEPRECATION")
    private fun PackageInfo.identity(): ApkIdentity {
        val certificates = if (Build.VERSION.SDK_INT >= 28) signingInfo?.apkContentsSigners else signatures
        val code = if (Build.VERSION.SDK_INT >= 28) longVersionCode else versionCode.toLong()
        val signers = certificates.orEmpty().map { signature ->
            MessageDigest.getInstance("SHA-256").digest(signature.toByteArray()).hex()
        }.toSet()
        return ApkIdentity(packageName, code, signers)
    }

    private fun ByteArray.hex() = joinToString("") { "%02x".format(it) }

    @Suppress("DEPRECATION")
    private fun verifyApk(context: Context, file: File, asset: ReleaseAsset) {
        verifyOrDelete(file, asset) {
            val pm = context.packageManager
            val flags = if (Build.VERSION.SDK_INT >= 28) PackageManager.GET_SIGNING_CERTIFICATES else PackageManager.GET_SIGNATURES
            val installed = pm.getPackageInfo(context.packageName, flags)
            val archive = pm.getPackageArchiveInfo(file.absolutePath, flags)
                ?: throw ApkVerificationException("无法读取 APK 包信息或签名")
            installed.identity() to archive.identity()
        }
    }

    internal fun verifyOrDelete(file: File, asset: ReleaseAsset, identities: () -> Pair<ApkIdentity, ApkIdentity>) {
        try {
            val length = file.length()
            if (!file.isFile || length !in 1..MAX_APK_BYTES || (asset.sizeBytes > 0 && asset.sizeBytes != length))
                throw ApkVerificationException("安装包长度与发布记录不符或文件已损坏")
            if (asset.sha256.isNotEmpty()) {
                val digest = MessageDigest.getInstance("SHA-256")
                file.inputStream().use { input ->
                    val buffer = ByteArray(64 * 1024)
                    while (true) {
                        val n = input.read(buffer)
                        if (n < 0) break
                        digest.update(buffer, 0, n)
                    }
                }
                val actual = digest.digest().hex()
                if (asset.sha256.any { !it.equals(actual, ignoreCase = true) })
                    throw ApkVerificationException("安装包 SHA-256 与发布记录不符")
            }
            val (installed, archive) = identities()
            if (archive.packageName != installed.packageName) throw ApkVerificationException("安装包包名与当前应用不符")
            if (archive.versionCode <= installed.versionCode) throw ApkVerificationException("安装包版本码未高于当前版本")
            if (archive.signers.isEmpty() || archive.signers != installed.signers)
                throw ApkVerificationException("安装包签名与已安装应用不一致")
        } catch (e: Exception) {
            if (file.exists() && !file.delete()) throw IOException("校验失败且无法删除安装包缓存", e)
            if (e is ApkVerificationException) throw e
            throw IOException("无法完成安装包校验，请重新下载", e)
        }
    }

    suspend fun launchApkInstaller(context: Context, release: ReleaseInfo, apkFile: File): InstallLaunchResult {
        val asset = release.apkAsset ?: return InstallLaunchResult.Failed("本次发布缺少适用的安装包")
        try {
            withContext(Dispatchers.IO) { verifyApk(context, apkFile, asset) }
        } catch (e: IOException) {
            return InstallLaunchResult.Failed(e.message.orEmpty())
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
}
