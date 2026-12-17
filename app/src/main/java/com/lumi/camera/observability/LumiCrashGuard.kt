package com.lumi.camera.observability

import android.content.Context
import android.os.Build
import com.lumi.camera.BuildConfig
import java.io.File
import java.io.IOException
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.atomic.AtomicLong

internal object LumiCrashGuard {
    private const val DIR_NAME = "lumi_crash_logs"
    private const val MAX_FILES = 5
    internal const val MAX_CHARS = 4096
    private val sequence = AtomicLong()

    private val authHeader = Regex("""(?i)(\b(?:proxy-)?authorization["']?[ \t]*[:=][ \t]*)[^\r\n]*(?:\r?\n[ \t]+[^\r\n]*)*""")
    private val bearer = Regex("""(?i)(\bbearer[ \t]+)[^\s,;'"&}]+""")
    private val apiKey = Regex("""(?i)sk-[a-zA-Z0-9_\-]{8,}|AIza[0-9A-Za-z_\-]{20,}""")
    private val secretField = Regex("""(?i)(["']?(?:api[_-]?key|token|password|secret|x-goog-api-key)["']?\s*[:=]\s*["']?)[^\s,;'"&}]+""")
    private val queryKey = Regex("""(?i)([?&]key=)[^\s&]+""")
    private val userInfo = Regex("""https?://[^/\s:@]+:[^/\s@]+@""")
    private val localPath = Regex("""(?i)(?:\b(?:content|file)://|/(?:storage|sdcard|data|mnt|Users|home|private|tmp)/|\b[A-Z]:[\\/])[^\r\n]*""")
    // A standalone media name may contain whitespace. Omit its line rather than guess the start of the name.
    private val mediaName = Regex("""(?im)^.*\.(?:jpe?g|png|heic|heif|webp|dng|mp4|mov|pdf|txt|apk)\b.*$""")

    @Volatile private var installed = false

    @Synchronized fun install(context: Context) {
        if (installed) return
        val dir = crashDir(context.applicationContext)
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler(crashHandler(dir, previous))
        installed = true
    }

    internal fun crashHandler(dir: File, previous: Thread.UncaughtExceptionHandler?) =
        Thread.UncaughtExceptionHandler { thread, throwable ->
            try {
                recordCrash(dir, thread.name, throwable)
            } catch (_: Throwable) {
                // Disk or heap may already be unavailable in the dying process.
            } finally {
                previous?.uncaughtException(thread, throwable)
            }
        }

    internal fun sanitize(raw: String): String {
        var text = authHeader.replace(raw, "$1[REDACTED]")
        text = bearer.replace(text, "$1[REDACTED]")
        text = apiKey.replace(text, "[REDACTED_KEY]")
        text = secretField.replace(text, "$1[REDACTED]")
        text = queryKey.replace(text, "$1[REDACTED]")
        text = userInfo.replace(text, "https://[REDACTED]@")
        return mediaName.replace(localPath.replace(text, "[PATH]"), "[FILE]")
    }

    internal fun formatCrashReport(
        threadName: String,
        throwable: Throwable,
        timestampMs: Long = System.currentTimeMillis(),
        versionName: String = BuildConfig.VERSION_NAME,
        deviceLabel: String = "${Build.MANUFACTURER} ${Build.MODEL} (API ${Build.VERSION.SDK_INT})",
    ): String {
        val report = StringBuilder(MAX_CHARS)
        fun add(value: String) { report.append(value, 0, minOf(value.length, MAX_CHARS - report.length)) }
        val time = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.ROOT).format(Date(timestampMs))
        add("time=$time\nversion="); add(versionName.take(64))
        add("\ndevice="); add(deviceLabel.take(128)); add("\nthread="); add(threadName.take(128))
        var error: Throwable? = throwable
        for (depth in 0 until 4) {
            val cause = error ?: break
            add(if (depth == 0) "\nexception=" else "\nCaused by ")
            add(cause.javaClass.name); add(": "); add(cause.message.orEmpty().take(768))
            if (cause is OutOfMemoryError || report.length == MAX_CHARS) break
            for (frame in cause.stackTrace.take(24)) {
                add("\n  at "); add(frame.className); add("."); add(frame.methodName)
                add("("); add(frame.fileName.orEmpty()); add(":"); add(frame.lineNumber.toString()); add(")")
                if (report.length == MAX_CHARS) break
            }
            if (report.length == MAX_CHARS) break
            error = cause.cause
        }
        return sanitize(report.toString()).take(MAX_CHARS)
    }

    @Synchronized internal fun recordCrash(
        dir: File, threadName: String, throwable: Throwable, now: Long = System.currentTimeMillis(),
    ) {
        dir.mkdirs()
        val text = formatCrashReport(threadName, throwable, now)
        val tmp = File.createTempFile("writing-", ".tmp", dir)
        try {
            tmp.writeText(text)
            var target: File
            do {
                target = File(dir, "crash_${now}_${sequence.incrementAndGet().toString().padStart(10, '0')}.log")
            } while (target.exists())
            if (!tmp.renameTo(target)) throw IOException("Cannot publish crash log")
            logs(dir).drop(MAX_FILES).forEach { it.delete() }
        } finally {
            tmp.delete()
        }
    }

    private fun logs(dir: File) = dir.listFiles { file -> file.isFile && file.name.endsWith(".log") }
        .orEmpty().sortedWith(compareByDescending<File> { it.lastModified() }.thenByDescending { it.name })

    @Synchronized fun crashCount(context: Context) = logs(crashDir(context)).size

    fun latestCrashSummary(context: Context): String? = latestCrashDetail(context)?.lineSequence()?.take(5)?.joinToString("\n")

    @Synchronized fun latestCrashDetail(context: Context): String? {
        val latest = logs(crashDir(context)).firstOrNull() ?: return null
        return runCatching {
            latest.reader().use { reader ->
                val buffer = CharArray(MAX_CHARS)
                var length = 0
                while (length < buffer.size) {
                    val n = reader.read(buffer, length, buffer.size - length)
                    if (n <= 0) break
                    length += n
                }
                sanitize(String(buffer, 0, length)).take(MAX_CHARS)
            }
        }.getOrNull()
    }

    @Synchronized fun clearLogs(context: Context) {
        crashDir(context).listFiles()?.forEach { runCatching { it.delete() } }
    }

    private fun crashDir(context: Context): File = File(context.filesDir, DIR_NAME)
}
