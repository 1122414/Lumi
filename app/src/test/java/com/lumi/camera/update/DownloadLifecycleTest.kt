package com.lumi.camera.update

import com.lumi.camera.FakeHttp
import com.lumi.camera.network.HttpCancellation
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class DownloadLifecycleTest {
    @get:Rule val folder = TemporaryFolder()
    private val asset = ReleaseAsset("app.apk", "https://example.test/app.apk", 3L)
    private fun download(target: File, cancel: HttpCancellation, conn: FakeHttp) =
        AppUpdater.downloadAsset(target, asset, cancel, { _, _ -> }, verify = { assertEquals(3L, it.length()) }) { conn }

    @Test fun headerFailureAlwaysClosesConnectionAndReleasesAsset() {
        var closed = false
        val target = File(folder.root, "app.apk")
        val bad = object : FakeHttp() {
            override fun getResponseCode(): Int = throw IOException("headers")
            override fun disconnect() { closed = true }
        }
        assertThrows(IOException::class.java) { download(target, HttpCancellation(), bad) }
        assertTrue(closed)
        assertTrue(folder.root.listFiles()!!.isEmpty())
        assertEquals(target, download(target, HttpCancellation(), FakeHttp()))
    }

    @Test fun cancelInterruptsReadAndDuplicateCannotStealAnotherDownloadsPart() {
        val pool = Executors.newSingleThreadExecutor()
        val entered = CountDownLatch(1)
        val closed = CountDownLatch(1)
        val cancellation = HttpCancellation()
        val target = File(folder.root, "app.apk")
        val other = folder.newFile("other.part.apk")
        val conn = object : FakeHttp() {
            override fun disconnect() { closed.countDown() }
            override fun getInputStream() = object : InputStream() {
                override fun read(): Int {
                    entered.countDown()
                    check(closed.await(4, TimeUnit.SECONDS))
                    throw IOException("closed")
                }
            }
        }
        try {
            val active = pool.submit { assertThrows(IOException::class.java) { download(target, cancellation, conn) } }
            assertTrue(entered.await(3, TimeUnit.SECONDS))
            val err = assertThrows(IOException::class.java) { download(target, HttpCancellation(), FakeHttp()) }
            assertTrue(err.message.orEmpty().contains("正在下载"))
            val secondTarget = File(folder.root, "other.apk")
            download(secondTarget, HttpCancellation(), FakeHttp())
            assertEquals(2, folder.root.listFiles()!!.count { it.name.endsWith(".part.apk") })
            cancellation.cancel()
            active.get(2, TimeUnit.SECONDS)
            assertEquals(setOf(other, secondTarget), folder.root.listFiles()!!.toSet())
            assertEquals(target, download(target, HttpCancellation(), FakeHttp()))
        } finally { pool.shutdownNow() }
    }
}
