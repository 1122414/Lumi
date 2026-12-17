package com.lumi.camera.filter

import android.media.ExifInterface
import com.lumi.camera.camera.CaptureAspectRatio
import com.lumi.camera.camera.Crop
import com.lumi.camera.camera.Extent
import com.lumi.camera.camera.FrameGeometry
import com.lumi.camera.camera.Point
import org.junit.Assert.assertEquals
import org.junit.Test

class PhotoCaptureGeometryTest {
    private val buffer = Extent(4000, 3000)
    private val sampled = Extent(1000, 750)

    @Test fun sampledPhotoCornersMatchVisiblePreviewForEveryAspectRotationAndCamera() {
        for (aspect in CaptureAspectRatio.entries) {
            val crop = when (aspect) {
                CaptureAspectRatio.FULL -> Crop(121, 273, 3721, 1893)
                CaptureAspectRatio.RATIO_9_16 -> Crop(121, 273, 3321, 2073)
                else -> Crop(121, 273, 3321, 2673)
            }
            for (rotation in listOf(0, 90, 180, 270)) for (front in listOf(false, true)) {
                val preview = FrameGeometry(buffer, crop, rotation, front)
                val photo = decodedPhotoGeometry(preview, buffer, sampled, ExifInterface.ORIENTATION_NORMAL, aspect)
                val viewport = preview.referenceSize
                val visible = if (aspect == CaptureAspectRatio.RATIO_1_1) {
                    aspect.cropRectFor(viewport.width, viewport.height)
                } else null
                val width = visible?.width ?: viewport.width
                val height = visible?.height ?: viewport.height
                assertEquals(Extent(width / 4, height / 4), photo.referenceSize)
                for (u in 0..1) for (v in 0..1) {
                    val previewEdge = preview.referenceToAnalysis(
                        ((visible?.left ?: 0) + u * width).toFloat(),
                        ((visible?.top ?: 0) + v * height).toFloat(),
                    )
                    val photoEdge = photo.referenceToAnalysis((u * photo.referenceSize.width).toFloat(),
                        (v * photo.referenceSize.height).toFloat())
                    assertEquals(previewEdge.x / 4, photoEdge.x, 0.5f)
                    assertEquals(previewEdge.y / 4, photoEdge.y, 0.5f)
                }
            }
        }
    }

    @Test fun exifSelectsOneRotationAndFrontMirrorIsHorizontalInTheUprightPhoto() {
        val frame = FrameGeometry(buffer, Crop(400, 200, 3600, 2000), 90, mirrored = true)
        val cw = decodedPhotoGeometry(frame, buffer, sampled, ExifInterface.ORIENTATION_ROTATE_90, CaptureAspectRatio.FULL)
        val ccw = decodedPhotoGeometry(frame, buffer, sampled, ExifInterface.ORIENTATION_ROTATE_270, CaptureAspectRatio.FULL)
        assertEquals(Extent(450, 800), cw.referenceSize)
        assertEquals(Extent(450, 800), ccw.referenceSize)
        assertEquals(Point(100f, 50f), cw.referenceToAnalysis(0f, 0f))
        assertEquals(Point(900f, 500f), ccw.referenceToAnalysis(0f, 0f))
        val transpose = decodedPhotoGeometry(frame, buffer, sampled, ExifInterface.ORIENTATION_TRANSPOSE, CaptureAspectRatio.FULL)
        assertEquals(Point(100f, 500f), transpose.referenceToAnalysis(0f, 0f))
    }

    @Test fun physicallyCroppedJpegIsNotCroppedAgainEvenWhenDownsampled() {
        val frame = FrameGeometry(buffer, Crop(400, 200, 3600, 2000), 270, mirrored = true)
        val photo = decodedPhotoGeometry(frame, Extent(3200, 1800), Extent(800, 450),
            ExifInterface.ORIENTATION_ROTATE_270, CaptureAspectRatio.RATIO_9_16)
        assertEquals(Crop(0, 0, 800, 450), photo.crop)
        assertEquals(Extent(450, 800), photo.referenceSize)
        // A full-buffer JPEG whose *sampled* dimensions equal the proxy crop still needs cropping.
        val smaller = frame.copy(crop = Crop(40, 80, 1040, 830))
        assertEquals(Crop(10, 20, 260, 208), decodedPhotoGeometry(smaller, buffer, sampled,
            ExifInterface.ORIENTATION_NORMAL, CaptureAspectRatio.FULL).crop)
    }

    @Test fun physicallyRotatedJpegUsesStoredAxesWithoutAnotherQuarterTurn() {
        for (rotation in listOf(90, 270)) {
            val frame = FrameGeometry(buffer, Crop(400, 200, 3600, 2000), rotation, mirrored = true)
            val full = decodedPhotoGeometry(frame, Extent(3000, 4000), Extent(750, 1000),
                ExifInterface.ORIENTATION_NORMAL, CaptureAspectRatio.RATIO_9_16)
            assertEquals(if (rotation == 90) Crop(250, 100, 700, 900) else Crop(50, 100, 500, 900), full.crop)
            val cropped = decodedPhotoGeometry(frame, Extent(1800, 3200), Extent(450, 800),
                ExifInterface.ORIENTATION_UNDEFINED, CaptureAspectRatio.RATIO_9_16)
            assertEquals(Crop(0, 0, 450, 800), cropped.crop)
            assertEquals(0, full.rotation)
            assertEquals(0, cropped.rotation)
            assertEquals(Point(450f, 0f), cropped.referenceToAnalysis(0f, 0f))
        }
    }
}
