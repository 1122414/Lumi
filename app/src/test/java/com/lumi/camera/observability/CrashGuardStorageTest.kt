package com.lumi.camera.observability

import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class CrashGuardStorageTest {
    @get:Rule val folder = TemporaryFolder()

    @Test fun authFieldsAndLocalPhotoNamesAreRemovedInStoredAndLegacyLogs() {
        val message = listOf(
            "Authorization: Basic dGVzdC1vbmx5",
            """{"authorization":"Bearer xyz abc"}""",
            "Proxy-Authorization: Digest username=private, response=hidden",
            "Authorization:\r\n Basic folded-test-value",
            "Authorization: [REDACTED] old-credential",
            "content://media/external/images/1234",
            "/storage/emulated/0/Pictures/private family.jpg",
            "file:///data/user/0/private.txt",
            "my private portrait.heic",
        ).joinToString("\n")
        LumiCrashGuard.recordCrash(folder.root, "worker", Exception(message), 100)
        for (text in listOf(LumiCrashGuard.sanitize(message), folder.root.listFiles()!!.single().readText())) {
            for (marker in listOf("dGVzdC1vbmx5", "folded-test-value", "xyz", "abc", "private", "old-credential", "hidden", "1234")) {
                assertFalse("leaked $marker", marker in text)
            }
        }
    }

    @Test fun concurrentSameMillisecondWritesAreUniqueAndPrunedToFive() {
        val pool = Executors.newFixedThreadPool(2)
        val start = CountDownLatch(1)
        try {
            val tasks = (1..2).map { n -> pool.submit {
                start.await()
                LumiCrashGuard.recordCrash(folder.root, "worker-$n", Exception("marker-$n"), 123)
            } }
            start.countDown()
            tasks.forEach { it.get(3, TimeUnit.SECONDS) }
            val files = folder.root.listFiles()!!
            assertEquals(2, files.size)
            for (n in 1..2) assertEquals(1, files.count { "marker-$n" in it.readText() })
            repeat(10) { LumiCrashGuard.recordCrash(folder.root, "next", Exception(), 123) }
            assertEquals(5, folder.root.listFiles()!!.count { it.extension == "log" })
        } finally { pool.shutdownNow() }
    }

    @Test fun previousHandlerStillRunsWhenTheLogDirectoryCannotBeWritten() {
        val thread = Thread.currentThread()
        val failure = IllegalStateException("test")
        var forwarded = 0
        val handler = LumiCrashGuard.crashHandler(folder.newFile()) { actualThread, actualFailure ->
            assertSame(thread, actualThread)
            assertSame(failure, actualFailure)
            forwarded++
        }
        handler.uncaughtException(thread, failure)
        assertEquals(1, forwarded)
    }

    @Test fun outOfMemoryReportBoundsMessageAndSkipsStackMaterialization() {
        val oom = object : OutOfMemoryError("x".repeat(1_000_000)) {
            override fun getStackTrace(): Array<StackTraceElement> = error("expanded OOM stack")
        }
        val report = LumiCrashGuard.formatCrashReport("thread".repeat(2000), oom)
        assertTrue(report.length in 1..LumiCrashGuard.MAX_CHARS)
        val file = folder.newFile()
        assertThrows(java.io.IOException::class.java) { LumiCrashGuard.recordCrash(File(file, "logs"), "", oom) }
    }
}
