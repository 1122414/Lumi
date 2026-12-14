package com.lumi.camera.camera

import com.lumi.camera.guidance.RotationGuidance
import com.lumi.camera.guidance.Uv
import com.lumi.camera.vision.FaceBox
import com.lumi.camera.vision.SubjectPixels
import kotlin.math.abs

/** Only distinct tracking frames can establish stillness, even during a permission prompt. */
internal class PortraitStillness {
    private var anchor: FaceBox? = null
    private var current: FaceBox? = null
    private var since = 0L
    private var last = -1L

    fun observe(timeNs: Long, bounds: FaceBox?) {
        // Reused detector results neither extend nor break an otherwise stable interval.
        if (bounds != null && timeNs <= last) return
        val start = anchor
        if (start == null || bounds == null || timeNs - last !in 1..RotationGuidance.FRESH_NS ||
            !steadyAxis(start.left, start.right, bounds.left, bounds.right) ||
            !steadyAxis(start.top, start.bottom, bounds.top, bounds.bottom)) {
            anchor = bounds
            since = timeNs
        }
        current = bounds
        last = timeNs
    }

    private fun steadyAxis(a: Double, b: Double, x: Double, y: Double): Boolean {
        val size = b - a
        return abs((x + y - a - b) / 2) <= minOf(0.045, 0.18 * size) &&
            abs(y - x - size) <= 0.2 * size
    }

    fun ready(nowNs: Long) = current != null && nowNs - last in 0..RotationGuidance.FRESH_NS &&
        last - since >= 180_000_000L

    fun reference(nowNs: Long, pixels: SubjectPixels?, turns: Int): PortraitReference? {
        val box = current ?: return null
        if (!ready(nowNs) || pixels == null) return null
        return PortraitReference.sample(box, pixels, turns)
    }
}

/** A small, transient luma grid inside the selected person. Do not score the stationary background. */
internal class PortraitReference private constructor(
    private val points: Array<Uv>,
    private val luma: IntArray,
) {
    fun matches(lumaAt: (Uv) -> Int): Boolean {
        val changes = IntArray(points.size) { i -> lumaAt(points[i]) - luma[i] }
        changes.sort()
        // Allow a modest global exposure change without explaining away a plain wall.
        val exposure = changes[changes.size / 2].coerceIn(-22, 22)
        return changes.count { abs(it - exposure) > 42 } * 10 < changes.size * 3
    }

    companion object {
        private const val COLUMNS = 12
        private const val ROWS = 16

        fun sample(box: FaceBox, pixels: SubjectPixels, turns: Int): PortraitReference? {
            val luma = IntArray(COLUMNS * ROWS)
            val points = Array(luma.size) { i ->
                val x = box.left + (box.right - box.left) * (0.1 + 0.8 * (i % COLUMNS + 0.5) / COLUMNS)
                val y = box.top + (box.bottom - box.top) * (0.1 + 0.8 * (i / COLUMNS + 0.5) / ROWS)
                luma[i] = (pixels.at(x, y) ?: return null) ushr 16
                // Preview is already mirrored. Rotate once into the upright saved viewport.
                when (turns) {
                    1 -> Uv(y, 1 - x)
                    2 -> Uv(1 - x, 1 - y)
                    3 -> Uv(1 - y, x)
                    else -> Uv(x, y)
                }
            }
            return PortraitReference(points, luma)
        }
    }
}

/** Inverse of the EXIF display transform, including CameraX's front-camera mirror. */
internal fun Uv.encodedPoint(orientation: Int): Uv = when (orientation) {
    2 -> Uv(1 - x, y)
    3 -> Uv(1 - x, 1 - y)
    4 -> Uv(x, 1 - y)
    5 -> Uv(y, x)
    6 -> Uv(y, 1 - x)
    7 -> Uv(1 - y, 1 - x)
    8 -> Uv(1 - y, x)
    else -> this
}
