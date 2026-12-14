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
import java.io.File
import java.util.UUID
import java.util.concurrent.Executor

internal fun PortraitReference.accepts(bitmap: Bitmap, orientation: Int = 1): Boolean {
    val accepted = matches { point ->
        val p = point.encodedPoint(orientation)
        val color = bitmap[(p.x * bitmap.width).toInt(), (p.y * bitmap.height).toInt()]
        (77 * (color shr 16 and 255) + 150 * (color shr 8 and 255) + 29 * (color and 255)) shr 8
    }
    if (BuildConfig.DEBUG) Log.d("LumiAuto", "portrait accepted=$accepted")
    return accepted
}

// CameraX can expose well after the last ready frame. Inspect a thumbnail in private storage,
// then copy the original JPEG unchanged. A mismatch must never create a public gallery row.
internal fun PortraitReference.captureJpeg(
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
                onComplete = { complete(it ?: Result.failure(IllegalStateException("Portrait check failed"))) },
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

private fun PortraitReference.matchesFile(file: File): Boolean {
    val exif = ExifInterface(file.absolutePath)
    val orientation = exif.getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL)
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
