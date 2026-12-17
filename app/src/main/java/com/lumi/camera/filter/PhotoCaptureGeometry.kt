package com.lumi.camera.filter

import android.media.ExifInterface
import com.lumi.camera.camera.CaptureAspectRatio
import com.lumi.camera.camera.Crop
import com.lumi.camera.camera.Extent
import com.lumi.camera.camera.FrameGeometry
import kotlin.math.roundToInt

// BitmapFactory returns stored JPEG pixels. The proxy crop and the preview's mirror
// are in different coordinate systems: crop in buffer space, then rotate, then mirror.
internal fun decodedPhotoGeometry(
    frame: FrameGeometry,
    encoded: Extent,
    decoded: Extent,
    exifOrientation: Int,
    aspect: CaptureAspectRatio,
): FrameGeometry {
    val exifRotation = when (exifOrientation) {
        ExifInterface.ORIENTATION_ROTATE_90, ExifInterface.ORIENTATION_TRANSPOSE -> 90
        ExifInterface.ORIENTATION_ROTATE_180, ExifInterface.ORIENTATION_FLIP_VERTICAL -> 180
        ExifInterface.ORIENTATION_ROTATE_270, ExifInterface.ORIENTATION_TRANSVERSE -> 270
        else -> 0
    }
    val exifMirror = exifOrientation in setOf(ExifInterface.ORIENTATION_FLIP_HORIZONTAL,
        ExifInterface.ORIENTATION_FLIP_VERTICAL, ExifInterface.ORIENTATION_TRANSPOSE, ExifInterface.ORIENTATION_TRANSVERSE)
    val buffer = frame.buffer
    val crop = frame.crop
    val cropSize = Extent(crop.width, crop.height)
    // Compare the unsampled JPEG header, never the sampled bitmap, to the proxy extents.
    val rotationDelta = (frame.rotation - exifRotation + 360) % 360
    val storedQuarterTurn = rotationDelta % 180 == 90 && encoded != buffer && encoded != cropSize &&
        (encoded == Extent(buffer.height, buffer.width) || encoded == Extent(crop.height, crop.width))
    val alreadyCropped = encoded == cropSize || (storedQuarterTurn && encoded == Extent(crop.height, crop.width))
    val jpegCrop = when {
        alreadyCropped -> Crop(0, 0, encoded.width, encoded.height)
        storedQuarterTurn && rotationDelta == 90 ->
            Crop(buffer.height - crop.bottom, crop.left, buffer.height - crop.top, crop.right)
        storedQuarterTurn ->
            Crop(crop.top, buffer.width - crop.right, crop.bottom, buffer.width - crop.left)
        else -> crop
    }
    val space = if (alreadyCropped || storedQuarterTurn) encoded else buffer
    fun edge(value: Int, source: Int, dest: Int) = (value.toDouble() * dest / source).roundToInt()
    val left = edge(jpegCrop.left, space.width, decoded.width).coerceIn(0, decoded.width - 1)
    val top = edge(jpegCrop.top, space.height, decoded.height).coerceIn(0, decoded.height - 1)
    val sampled = Crop(left, top,
        edge(jpegCrop.right, space.width, decoded.width).coerceIn(left + 1, decoded.width),
        edge(jpegCrop.bottom, space.height, decoded.height).coerceIn(top + 1, decoded.height))
    val rotation = if (storedQuarterTurn || exifRotation != 0 || exifMirror) exifRotation else frame.rotation
    val viewport = FrameGeometry(decoded, sampled, rotation, frame.mirrored xor exifMirror)
    if (aspect != CaptureAspectRatio.RATIO_1_1) return viewport

    // Trim any integer rounding in the square viewport, in upright coordinates.
    val size = viewport.referenceSize
    val square = aspect.cropRectFor(size.width, size.height)
    val a = viewport.referenceToAnalysis(square.left.toFloat(), square.top.toFloat())
    val b = viewport.referenceToAnalysis((square.left + square.width).toFloat(), (square.top + square.height).toFloat())
    return viewport.copy(crop = Crop(minOf(a.x, b.x).toInt(), minOf(a.y, b.y).toInt(),
        maxOf(a.x, b.x).toInt(), maxOf(a.y, b.y).toInt()))
}
