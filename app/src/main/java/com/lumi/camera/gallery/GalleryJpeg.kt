package com.lumi.camera.gallery

import android.content.ContentValues
import android.content.Context
import android.graphics.Bitmap
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore.Images.Media
import androidx.exifinterface.media.ExifInterface
import java.io.File
import java.io.InputStream
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter

/** EXIF for upright, re-encoded pixels. Do not propagate GPS, maker notes or thumbnails. */
internal object GalleryJpeg {
    private val captureTags = listOf(
        ExifInterface.TAG_DATETIME, ExifInterface.TAG_DATETIME_ORIGINAL, ExifInterface.TAG_DATETIME_DIGITIZED,
        ExifInterface.TAG_OFFSET_TIME, ExifInterface.TAG_OFFSET_TIME_ORIGINAL, ExifInterface.TAG_OFFSET_TIME_DIGITIZED,
        ExifInterface.TAG_SUBSEC_TIME, ExifInterface.TAG_SUBSEC_TIME_ORIGINAL, ExifInterface.TAG_SUBSEC_TIME_DIGITIZED,
        ExifInterface.TAG_MAKE, ExifInterface.TAG_MODEL, ExifInterface.TAG_EXPOSURE_TIME,
        ExifInterface.TAG_F_NUMBER, ExifInterface.TAG_PHOTOGRAPHIC_SENSITIVITY, ExifInterface.TAG_FOCAL_LENGTH,
        ExifInterface.TAG_FOCAL_LENGTH_IN_35MM_FILM, ExifInterface.TAG_WHITE_BALANCE, ExifInterface.TAG_FLASH,
    )

    fun read(input: InputStream): Map<String, String> {
        val exif = ExifInterface(input)
        return (captureTags + ExifInterface.TAG_ORIENTATION).mapNotNull { tag ->
            exif.getAttribute(tag)?.let { tag to it }
        }.toMap()
    }

    internal fun outputTags(source: Map<String, String>, width: Int, height: Int) = buildMap {
        for (tag in captureTags) source[tag]?.let { put(tag, it) }
        put(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL.toString())
        put(ExifInterface.TAG_IMAGE_WIDTH, width.toString())
        put(ExifInterface.TAG_IMAGE_LENGTH, height.toString())
        put(ExifInterface.TAG_PIXEL_X_DIMENSION, width.toString())
        put(ExifInterface.TAG_PIXEL_Y_DIMENSION, height.toString())
    }

    fun originalTime(source: Map<String, String>): Long? = runCatching {
        val local = LocalDateTime.parse(source[ExifInterface.TAG_DATETIME_ORIGINAL],
            DateTimeFormatter.ofPattern("yyyy:MM:dd HH:mm:ss", java.util.Locale.ROOT))
        val zone = source[ExifInterface.TAG_OFFSET_TIME_ORIGINAL]?.let(ZoneOffset::of) ?: ZoneId.systemDefault()
        val fraction = source[ExifInterface.TAG_SUBSEC_TIME_ORIGINAL].orEmpty().take(3).padEnd(3, '0')
        local.atZone(zone).toInstant().toEpochMilli() + (fraction.toLongOrNull() ?: 0L)
    }.getOrNull()

    internal fun <T> publish(uri: T, write: () -> Unit, release: () -> Int, rollback: (T) -> Unit): T {
        try {
            write()
            check(release() == 1) { "MediaStore did not publish exactly one image" }
            return uri
        } catch (failure: Throwable) {
            runCatching { rollback(uri) }.exceptionOrNull()?.let(failure::addSuppressed)
            throw failure
        }
    }

    fun save(context: Context, bitmap: Bitmap, source: Map<String, String>, prefix: String, takenMs: Long?): Uri {
        val staged = File.createTempFile("lumi_out_", ".jpg", context.cacheDir)
        try {
            staged.outputStream().use { check(bitmap.compress(Bitmap.CompressFormat.JPEG, 94, it)) }
            val exif = ExifInterface(staged)
            outputTags(source, bitmap.width, bitmap.height).forEach(exif::setAttribute)
            exif.saveAttributes()

            val resolver = context.contentResolver
            val name = "${prefix}_${System.currentTimeMillis()}.jpg"
            val values = ContentValues().apply {
                put(Media.DISPLAY_NAME, name)
                put(Media.MIME_TYPE, "image/jpeg")
                takenMs?.let { put(Media.DATE_TAKEN, it) }
                if (Build.VERSION.SDK_INT >= 29) {
                    put(Media.RELATIVE_PATH, "Pictures/Lumi/")
                    put(Media.IS_PENDING, 1)
                } else {
                    @Suppress("DEPRECATION")
                    val dir = File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_PICTURES), "Lumi")
                    dir.mkdirs()
                    @Suppress("DEPRECATION")
                    put(Media.DATA, File(dir, name).absolutePath)
                }
            }
            val uri = checkNotNull(resolver.insert(Media.EXTERNAL_CONTENT_URI, values))
            return publish(uri, write = {
                checkNotNull(resolver.openOutputStream(uri)).use { out -> staged.inputStream().use { it.copyTo(out) } }
            }, release = {
                if (Build.VERSION.SDK_INT >= 29) {
                    resolver.update(uri, ContentValues().apply { put(Media.IS_PENDING, 0) }, null, null)
                } else 1
            }, rollback = { resolver.delete(it, null, null) })
        } finally {
            staged.delete()
        }
    }
}
