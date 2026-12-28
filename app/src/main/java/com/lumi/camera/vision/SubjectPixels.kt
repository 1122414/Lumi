package com.lumi.camera.vision

import android.hardware.DataSpace
import android.os.Build
import androidx.camera.core.ExperimentalGetImage
import androidx.camera.core.ImageProxy
import com.lumi.camera.camera.Crop
import com.lumi.camera.camera.Extent
import com.lumi.camera.camera.FrameGeometry
import com.lumi.camera.guidance.Uv
import kotlin.math.ceil
import kotlin.math.roundToInt

internal enum class YuvRange {
    LIMITED, FULL;

    fun luma(y: Int): Int = if (this == FULL) y else ((y - 16) * 255 + 109).div(219).coerceIn(0, 255)

    companion object {
        // Android's packed dataspace reserves bits 27..29 for range. Non-colour/unknown
        // image tags have no range bits. Some camera HALs also return custom packed tags.
        fun fromDataSpace(space: Int): YuvRange =
            if ((space and (7 shl 27)) == DataSpace.RANGE_FULL) FULL else LIMITED

        @androidx.annotation.OptIn(ExperimentalGetImage::class)
        fun of(image: ImageProxy): YuvRange {
            if (Build.VERSION.SDK_INT >= 33) {
                return fromDataSpace(image.image?.dataSpace ?: DataSpace.DATASPACE_UNKNOWN)
            }
            // Older/untagged CameraX SDR analysis buffers use the existing video-range convention.
            return LIMITED
        }
    }
}

// All samples use the same upright, cropped coordinates as the model JPEG.
internal class SubjectPixels(val width: Int, val height: Int, private val pixels: IntArray,
    private val range: YuvRange = YuvRange.LIMITED) {
    // The caller bounds the entire search window before reading its pixels.
    fun pixel(x: Int, y: Int): Int = pixels[y * width + x]

    fun at(x: Double, y: Double): Int? {
        if (x !in 0.0..<1.0 || y !in 0.0..<1.0) return null
        return pixels[(y * height).toInt() * width + (x * width).toInt()]
    }

    /**
     * 5-tap anti-aliased YUV sample (center weighted 2x + 4 cardinal neighbors) so sharp edges
     * (cartoons, clothing stripes, LCD subpixels) don't spike color error on sub-pixel motion.
     */
    fun atSmooth(x: Double, y: Double): Int? = smoothYuv(x, y).takeIf { it >= 0 }

    // Packed YUV occupies 24 bits. Use the remaining sign bit for clipping so a
    // tracker scanning thousands of sample locations need not box each result.
    fun smoothYuv(x: Double, y: Double): Int {
        if (x !in 0.0..<1.0 || y !in 0.0..<1.0) return -1
        val cx = (x * width).toInt().coerceIn(0, width - 1)
        val cy = (y * height).toInt().coerceIn(0, height - 1)
        val c = pixels[cy * width + cx]
        val l = pixels[cy * width + (cx - 1).coerceAtLeast(0)]
        val r = pixels[cy * width + (cx + 1).coerceAtMost(width - 1)]
        val u = pixels[(cy - 1).coerceAtLeast(0) * width + cx]
        val d = pixels[(cy + 1).coerceAtMost(height - 1) * width + cx]
        val yAvg = (((c shr 16) * 2 + (l shr 16) + (r shr 16) + (u shr 16) + (d shr 16)) / 6) and 255
        val uAvg = ((((c shr 8) and 255) * 2 + ((l shr 8) and 255) + ((r shr 8) and 255) + ((u shr 8) and 255) + ((d shr 8) and 255)) / 6) and 255
        val vAvg = (((c and 255) * 2 + (l and 255) + (r and 255) + (u and 255) + (d and 255)) / 6) and 255
        return (yAvg shl 16) or (uAvg shl 8) or vAvg
    }

    fun rotated(axes: CaptureAxes): SubjectPixels {
        if (axes.turns == 0) return this
        val w = if (axes.sideways) height else width
        val h = if (axes.sideways) width else height
        return SubjectPixels(w, h, IntArray(w*h) { i ->
            val x = i % w
            val y = i / w
            pixels[when (axes.turns) {
                1 -> x * width + width - 1 - y
                2 -> pixels.lastIndex - i
                else -> (height - 1 - x) * width + y
            }]
        }, range)
    }

    fun crop(x: Int, y: Int, w: Int, h: Int): SubjectPixels {
        val out = IntArray(w*h)
        for (row in 0 until h) pixels.copyInto(out, row*w, (y+row)*width+x, (y+row)*width+x+w)
        return SubjectPixels(w,h,out,range)
    }

    fun argb() = IntArray(pixels.size) { i ->
        val value = pixels[i]
        val y = range.luma(value shr 16) * 256
        val u = (value shr 8 and 255) - 128
        val v = (value and 255) - 128
        val limited = range == YuvRange.LIMITED
        val r = ((y + (if (limited) 409 else 359)*v + 128) shr 8).coerceIn(0,255)
        val g = ((y - (if (limited) 100 else 88)*u - (if (limited) 208 else 183)*v + 128) shr 8).coerceIn(0,255)
        val b = ((y + (if (limited) 516 else 454)*u + 128) shr 8).coerceIn(0,255)
        (255 shl 24) or (r shl 16) or (g shl 8) or b
    }

    companion object {
        fun requestSize(frame: FrameGeometry): Extent {
            val ref = frame.referenceSize
            val ratio = 320.0 / maxOf(ref.width, ref.height)
            return Extent((ref.width * ratio).roundToInt().coerceAtLeast(1),
                (ref.height * ratio).roundToInt().coerceAtLeast(1))
        }

        fun readRequest(image: ImageProxy, frame: FrameGeometry) = read(image, frame, requestSize(frame))

        fun read(image: ImageProxy, frame: FrameGeometry, targetHeight: Int): SubjectPixels =
            read(image, frame, Extent((targetHeight * frame.referenceSize.width / frame.referenceSize.height)
                .coerceIn(48, 256), targetHeight))

        private fun read(image: ImageProxy, frame: FrameGeometry, size: Extent): SubjectPixels {
            val ref = frame.referenceSize
            val height = size.height
            val width = size.width
            val planes = image.planes
            val y = planes[0]
            val u = planes[1]
            val v = planes[2]
            val yb = y.buffer.duplicate().apply { rewind() }
            val ub = u.buffer.duplicate().apply { rewind() }
            val vb = v.buffer.duplicate().apply { rewind() }
            val yStart = 0
            val uStart = 0
            val vStart = 0
            val yLimit = yb.limit()
            val uLimit = ub.limit()
            val vLimit = vb.limit()
            val maxRx = (image.width - 1).coerceAtLeast(0)
            val maxRy = (image.height - 1).coerceAtLeast(0)
            // Right-angle rotations are separable. Map each row/column once, including crop and mirror.
            val swapped = frame.rotation % 180 != 0
            val cols = IntArray(width) {
                val raw = frame.referenceToAnalysis((it + 0.5f) * ref.width / width, 0f)
                if (swapped) raw.y.toInt().coerceIn(0, maxRy) else raw.x.toInt().coerceIn(0, maxRx)
            }
            val rows = IntArray(height) {
                val raw = frame.referenceToAnalysis(0f, (it + 0.5f) * ref.height / height)
                if (swapped) raw.x.toInt().coerceIn(0, maxRx) else raw.y.toInt().coerceIn(0, maxRy)
            }
            val pixels = IntArray(width * height)
            for (row in 0 until height) {
                for (col in 0 until width) {
                    val rx = if (swapped) rows[row] else cols[col]
                    val ry = if (swapped) cols[col] else rows[row]
                    val yIdx = yStart + ry * y.rowStride + rx * y.pixelStride
                    val uIdx = uStart + (ry / 2) * u.rowStride + (rx / 2) * u.pixelStride
                    val vIdx = vStart + (ry / 2) * v.rowStride + (rx / 2) * v.pixelStride
                    val light = if (yIdx in 0 until yLimit) yb.get(yIdx).toInt() and 255 else 128
                    val blue = if (uIdx in 0 until uLimit) ub.get(uIdx).toInt() and 255 else 128
                    val red = if (vIdx in 0 until vLimit) vb.get(vIdx).toInt() and 255 else 128
                    pixels[row * width + col] = (light shl 16) or (blue shl 8) or red
                }
            }
            return SubjectPixels(width, height, pixels, YuvRange.of(image))
        }
    }
}

// The ROI and its inverse share integer source-pixel edges, including for front cameras.
internal class DetectionRegion private constructor(val frame: FrameGeometry, val bounds: FaceBox) {
    // A cropped bitmap starts at (0, 0) in sensor axes. ML Kit rotates it before returning boxes.
    val bitmapFrame: FrameGeometry get() = with(frame.crop) {
        FrameGeometry(Extent(width, height), Crop(0, 0, width, height), frame.rotation, frame.mirrored)
    }

    fun toViewport(box: FaceBox): FaceBox {
        val w = bounds.right - bounds.left
        val h = bounds.bottom - bounds.top
        return FaceBox(bounds.left + box.left * w, bounds.top + box.top * h,
            bounds.left + box.right * w, bounds.top + box.bottom * h)
    }

    companion object {
        fun atTap(frame: FrameGeometry, tap: Uv): DetectionRegion {
            val ref = frame.referenceSize
            val width = (ref.width * .75).roundToInt()
            val height = (ref.height * .75).roundToInt()
            val l = (tap.x * ref.width - width * .5).roundToInt().coerceIn(0, ref.width - width)
            val t = (tap.y * ref.height - height * .5).roundToInt().coerceIn(0, ref.height - height)
            return region(frame, l, t, l + width, t + height)
        }

        fun around(frame: FrameGeometry, body: FaceBox): DetectionRegion {
            val ref = frame.referenceSize
            val padX = (body.right - body.left) * 0.25
            val padY = (body.bottom - body.top) * 0.20
            val l = ((body.left - padX) * ref.width).toInt().coerceIn(0, ref.width - 1)
            val t = ((body.top - padY) * ref.height).toInt().coerceIn(0, ref.height - 1)
            val r = ceil((body.right + padX) * ref.width).toInt().coerceIn(l + 1, ref.width)
            val b = ceil((body.bottom + padY) * ref.height).toInt().coerceIn(t + 1, ref.height)
            return region(frame, l, t, r, b)
        }

        private fun region(frame: FrameGeometry, l: Int, t: Int, r: Int, b: Int): DetectionRegion {
            val ref = frame.referenceSize
            val a = frame.referenceToAnalysis(l.toFloat(), t.toFloat())
            val z = frame.referenceToAnalysis(r.toFloat(), b.toFloat())
            val crop = Crop(minOf(a.x, z.x).toInt(), minOf(a.y, z.y).toInt(),
                maxOf(a.x, z.x).toInt(), maxOf(a.y, z.y).toInt())
            return DetectionRegion(frame.copy(crop = crop), FaceBox(l.toDouble() / ref.width, t.toDouble() / ref.height,
                r.toDouble() / ref.width, b.toDouble() / ref.height))
        }
    }
}
