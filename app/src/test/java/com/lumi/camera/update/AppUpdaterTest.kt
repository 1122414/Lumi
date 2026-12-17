package com.lumi.camera.update

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AppUpdaterTest {

    @Test fun releaseSelectionDistinguishesX86AndOrdersSemVerIdentifiers() {
        fun apk(name: String) = ReleaseAsset(name, "https://example.org/$name", 5)
        val x64 = apk("Lumi_x86_64-release.apk")
        val x86 = apk("Lumi_x86-release.apk")
        val universal = apk("Lumi-release.apk")
        val unsigned = apk("Lumi-x86-release-unsigned.apk")
        assertNull(AppUpdater.selectBestApkAsset(listOf(x64, unsigned), listOf("x86")))
        assertEquals(x86, AppUpdater.selectBestApkAsset(listOf(x64, unsigned, x86), listOf("x86")))
        assertEquals(universal, AppUpdater.selectBestApkAsset(listOf(x64, unsigned, universal), listOf("x86")))
        assertTrue(AppUpdater.isNewerVersion("v1.0.0-rc.10", "1.0.0-rc.2"))
        assertTrue(AppUpdater.isNewerVersion("1.0.0-rc.a", "1.0.0-rc.9999999999999999999999"))
        assertTrue(AppUpdater.isNewerVersion("1.0.0-rc.2.1", "1.0.0-rc.2"))
        assertFalse(AppUpdater.isNewerVersion("1.0.0-rc.2+build.42", "1.0.0-rc.2"))
        for (bad in listOf("1.0.0oops", "1.0.0-rc..1", "1.0.0-rc.02", "1.0.0-rc.2!", "01.2.0")) {
            assertNull(AppUpdater.parseSemVer(bad))
        }
    }

    @Test fun verifiesAndEvictsFilesAtEachFailureBoundary() {
        val payload = "abc".toByteArray()
        val hash = "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad"
        val asset = ReleaseAsset("Lumi.apk", "", 3L, setOf(hash.uppercase()))
        val installed = AppUpdater.ApkIdentity("com.lumi.camera", 81L, setOf("cert1", "cert2"))
        val update = installed.copy(versionCode = 4_294_967_298L)
        fun checkFile(expectedError: String?, candidate: AppUpdater.ApkIdentity = update,
            release: ReleaseAsset = asset, bytes: ByteArray = payload, unreadableArchive: Boolean = false) {
            val file = java.io.File.createTempFile("lumi-verify-", ".apk")
            try {
                file.writeBytes(bytes)
                val result = runCatching {
                    AppUpdater.verifyOrDelete(file, release) {
                        if (unreadableArchive) error("invalid archive")
                        installed to candidate
                    }
                }
                if (expectedError == null) assertTrue(result.isSuccess)
                else assertTrue(result.exceptionOrNull()?.message.orEmpty().contains(expectedError))
                assertEquals(expectedError == null, file.exists())
            } finally { file.delete() }
        }
        checkFile(null)
        checkFile(null, release = asset.copy(sizeBytes = -1, sha256 = emptySet()))
        checkFile("长度", release = asset.copy(sizeBytes = 4))
        checkFile("SHA-256", bytes = "abd".toByteArray())
        checkFile("SHA-256", release = asset.copy(sha256 = setOf(hash, "0".repeat(64))))
        checkFile("包名", update.copy(packageName = "another.app"))
        for (code in listOf(80L, 81L)) checkFile("版本码", update.copy(versionCode = code))
        for (signers in listOf(emptySet(), setOf("cert1"), setOf("cert3"))) checkFile("签名", update.copy(signers = signers))
        checkFile("校验", unreadableArchive = true)
    }

    @Test fun notesAndChecksumManifestsBindTheDigestToTheSelectedApk() {
        val a = "a".repeat(64)
        val b = "b".repeat(64)
        val sums = "$a  *Lumi.apk\n$b  big-Lumi.apk"
        assertEquals(setOf(a), AppUpdater.declaredHashes(sums, "Lumi.apk", false))
        assertEquals(setOf(a), AppUpdater.declaredHashes("SHA-256: $a", "Lumi.apk", true))
        assertTrue(AppUpdater.declaredHashes("SHA-256: $a", "Lumi.apk", false).isEmpty())
        assertEquals(setOf(b), AppUpdater.declaredHashes(b, "Lumi.apk", true))
        val markdown = "### Lumi.apk\nSHA-256:\n`$a`\n### big-Lumi.apk\nSHA-256: $b"
        assertEquals(setOf(a), AppUpdater.declaredHashes(markdown, "Lumi.apk", false))
    }

    @Test
    fun semVerComparisonDetectsNewerVersionsAccurately() {
        assertTrue(AppUpdater.isNewerVersion("v0.1.3", "0.1.2"))
        assertTrue(AppUpdater.isNewerVersion("0.2.0", "0.1.9"))
        assertTrue(AppUpdater.isNewerVersion("v1.0.0", "0.9.9"))
        assertTrue(AppUpdater.isNewerVersion("v0.1.3", "0.1.3-beta.1"))

        assertFalse(AppUpdater.isNewerVersion("v0.1.2", "0.1.2"))
        assertFalse(AppUpdater.isNewerVersion("v0.1.1", "0.1.2"))
        assertFalse(AppUpdater.isNewerVersion("v0.1.3-beta.1", "0.1.3"))
        assertFalse(AppUpdater.isNewerVersion("not-a-version", "0.1.2"))
    }

    @Test
    fun selectBestApkAssetMatchesDeviceAbiAndRejectsNonApkOrHttp() {
        val assets = listOf(
            ReleaseAsset("app-arm64-v8a-release.dm", "https://github.com/1122414/Lumi/releases/download/v0.1.3/app-arm64-v8a-release.dm", 1024),
            ReleaseAsset("app-arm64-v8a-release.apk", "http://insecure.example/app-arm64-v8a-release.apk", 48_000_000),
            ReleaseAsset("app-armeabi-v7a-release.apk", "https://github.com/1122414/Lumi/releases/download/v0.1.3/app-armeabi-v7a-release.apk", 44_000_000),
            ReleaseAsset("app-arm64-v8a-debug.apk", "https://github.com/1122414/Lumi/releases/download/v0.1.3/app-arm64-v8a-debug.apk", 52_000_000),
            ReleaseAsset("Lumi-v0.1.3-arm64-v8a-release.apk", "https://github.com/1122414/Lumi/releases/download/v0.1.3/Lumi-v0.1.3-arm64-v8a-release.apk", 48_500_000),
            ReleaseAsset("Lumi-v0.1.3-universal.apk", "https://github.com/1122414/Lumi/releases/download/v0.1.3/Lumi-v0.1.3-universal.apk", 95_000_000),
        )

        val arm64Pick = AppUpdater.selectBestApkAsset(assets, listOf("arm64-v8a", "armeabi-v7a"))
        assertEquals("Lumi-v0.1.3-arm64-v8a-release.apk", arm64Pick?.name)

        val arm32Pick = AppUpdater.selectBestApkAsset(assets, listOf("armeabi-v7a"))
        assertEquals("app-armeabi-v7a-release.apk", arm32Pick?.name)

        val x86Pick = AppUpdater.selectBestApkAsset(assets, listOf("x86_64"))
        assertEquals("Lumi-v0.1.3-universal.apk", x86Pick?.name)

        val mismatchedOnly = listOf(
            ReleaseAsset("app-arm64-v8a-release.apk", "https://github.com/1122414/Lumi/releases/download/v0.1.3/app-arm64-v8a-release.apk", 48_000_000),
        )
        assertNull(AppUpdater.selectBestApkAsset(mismatchedOnly, listOf("x86_64")))
    }

    @Test
    fun formatBytesProducesReadableLabels() {
        assertEquals("", AppUpdater.formatBytes(-1L))
        assertEquals("512 B", AppUpdater.formatBytes(512L))
        assertEquals("256 KB", AppUpdater.formatBytes(256L * 1024L))
        assertEquals("48.5 MB", AppUpdater.formatBytes((48.5 * 1024.0 * 1024.0).toLong()))
    }
}
