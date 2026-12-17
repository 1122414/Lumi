package com.lumi.camera.camera

import android.content.ContentValues
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.os.Build
import android.provider.MediaStore.Images.Media
import android.util.Log
import androidx.camera.core.ImageCapture
import androidx.camera.core.ImageCaptureException
import androidx.core.graphics.get
import androidx.exifinterface.media.ExifInterface
import com.lumi.camera.BuildConfig
import com.lumi.camera.guidance.Uv
import java.io.File
import java.util.UUID
import java.util.concurrent.Executor

// No check for manual shots. An automatic shot may have an object instead of a portrait.
internal class AutoCaptureCheck(val portrait: PortraitReference?, val objectReference: PortraitReference?)

internal fun hasRgbVariation(width: Int, height: Int, readRow: (Int, IntArray) -> Unit): Boolean {
    val row = IntArray(width)
    var first = 0
    for (y in 0 until height) {
        readRow(y, row)
        if (y == 0) first = row[0] and 0xFFFFFF
        if (row.any { (it and 0xFFFFFF) != first }) return true
    }
    return false
}

internal fun AutoCaptureCheck.accepts(bitmap: Bitmap, orientation: Int = 1): Boolean {
    fun lumaAt(point: Uv): Int {
        val p = point.encodedPoint(orientation)
        val color = bitmap[(p.x * bitmap.width).toInt(), (p.y * bitmap.height).toInt()]
        return (77 * (color shr 16 and 255) + 150 * (color shr 8 and 255) + 29 * (color and 255)) shr 8
    }
    val reference = portrait
    if (reference == null) {
        // Keep the whole-frame check even if the preview could not supply a usable region.
        val varied = hasRgbVariation(bitmap.width, bitmap.height) { y, row ->
            bitmap.getPixels(row, 0, row.size, 0, y, row.size, 1)
        }
        val accepted = varied && objectReference?.keepsObjectDetail(::lumaAt) != false
        if (BuildConfig.DEBUG) Log.d("LumiAuto", "object accepted=$accepted variation=$varied")
        return accepted
    }
    val accepted = reference.matches(::lumaAt)
    if (BuildConfig.DEBUG) Log.d("LumiAuto", "portrait accepted=$accepted")
    return accepted
}

// CameraX can expose well after the last ready frame. Inspect a thumbnail in private storage,
// then copy the original JPEG unchanged. A mismatch must never create a public gallery row.
internal fun AutoCaptureCheck.captureJpeg(
    context: Context,
    camera: ImageCapture,
    metadata: ImageCapture.Metadata,
    values: ContentValues,
    main: Executor,
    pipeline: CapturePipeline,
    complete: (Result<Uri?>) -> Unit,
) {
    val file = File(context.cacheDir, "lumi_auto_${UUID.randomUUID()}.jpg")
    val options = ImageCapture.OutputFileOptions.Builder(file).setMetadata(metadata).build()
    val callback = object : ImageCapture.OnImageSavedCallback {
        override fun onImageSaved(result: ImageCapture.OutputFileResults) {
            val submitted = pipeline.submit(
                work = {
                    try {
                        runCatching { if (matchesFile(file)) publishOriginal(context, file, values) else null }
                    } finally {
                        file.delete()
                    }
                },
                onComplete = { complete(it ?: Result.failure(IllegalStateException("Automatic frame check failed"))) },
            )
            if (!submitted) {
                file.delete()
                complete(Result.failure(IllegalStateException("Capture queue unavailable")))
            }
        }

        override fun onError(exception: ImageCaptureException) {
            file.delete()
            complete(Result.failure(exception))
        }
    }
    try {
        camera.takePicture(options, main, callback)
    } catch (error: RuntimeException) {
        file.delete()
        throw error
    }
}

private fun AutoCaptureCheck.matchesFile(file: File): Boolean {
    val orientation = if (portrait == null && objectReference == null) ExifInterface.ORIENTATION_NORMAL else {
        ExifInterface(file.absolutePath).getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL)
    }
    val options = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    BitmapFactory.decodeFile(file.absolutePath, options)
    options.inJustDecodeBounds = false
    options.inSampleSize = Integer.highestOneBit(maxOf(options.outWidth, options.outHeight) / 320).coerceAtLeast(1)
    val thumbnail = checkNotNull(BitmapFactory.decodeFile(file.absolutePath, options))
    return try {
        accepts(thumbnail, orientation)
    } finally {
        thumbnail.recycle()
    }
}

private fun publishOriginal(context: Context, file: File, values: ContentValues): Uri {
    val resolver = context.contentResolver
    if (Build.VERSION.SDK_INT >= 29) values.put(Media.IS_PENDING, 1)
    val uri = checkNotNull(resolver.insert(Media.EXTERNAL_CONTENT_URI, values))
    try {
        checkNotNull(resolver.openOutputStream(uri)).use { output ->
            file.inputStream().use { it.copyTo(output) }
        }
        if (Build.VERSION.SDK_INT >= 29) {
            val visible = ContentValues().apply { put(Media.IS_PENDING, 0) }
            check(resolver.update(uri, visible, null, null) == 1)
        }
        return uri
    } catch (failure: Throwable) {
        runCatching { resolver.delete(uri, null, null) }.exceptionOrNull()?.let(failure::addSuppressed)
        throw failure
    }
}
