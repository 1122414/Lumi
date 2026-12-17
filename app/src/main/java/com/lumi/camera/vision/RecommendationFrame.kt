package com.lumi.camera.vision

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import com.lumi.camera.guidance.Uv
import com.lumi.camera.shotplan.SubjectCandidate
import java.io.ByteArrayOutputStream

internal class RecommendationFrame(
    val scene: SceneFrame,
    private val pixels: Bitmap,
    val candidates: List<SubjectCandidate> = emptyList(),
    val tapUv: Uv? = null,
    private val releasePixels: () -> Unit = pixels::recycle,
) : AutoCloseable {

    fun jpeg(): ByteArray {
        val axes = scene.axes
        val geometry = axes.geometry(scene.geometry)
        val crop = geometry.crop
        val safeLeft = crop.left.coerceIn(0, (pixels.width - 1).coerceAtLeast(0))
        val safeTop = crop.top.coerceIn(0, (pixels.height - 1).coerceAtLeast(0))
        val safeWidth = crop.width.coerceIn(1, (pixels.width - safeLeft).coerceAtLeast(1))
        val safeHeight = crop.height.coerceIn(1, (pixels.height - safeTop).coerceAtLeast(1))
        val scale = MAX_EDGE_PX / maxOf(safeWidth, safeHeight).coerceAtLeast(1)
        val matrix = Matrix().apply {
            setScale(scale, scale)
            postRotate(geometry.rotation.toFloat())
            if (geometry.mirrored) postScale(-1f, 1f)
        }
        val upright = Bitmap.createBitmap(pixels, safeLeft, safeTop, safeWidth, safeHeight, matrix, true)
        val annotated = if (candidates.isNotEmpty() || tapUv != null) {
            upright.copy(Bitmap.Config.ARGB_8888, true).also { bmp ->
                drawCandidateOverlay(bmp, candidates.map(axes::candidate), tapUv?.let(axes::point))
            }
        } else upright
        return try {
            ByteArrayOutputStream().use { out ->
                check(annotated.compress(Bitmap.CompressFormat.JPEG, JPEG_QUALITY, out))
                out.toByteArray()
            }
        } finally {
            if (annotated !== upright && !annotated.isRecycled) annotated.recycle()
            if (upright !== pixels && !upright.isRecycled) upright.recycle()
        }
    }

    private fun drawCandidateOverlay(bitmap: Bitmap, list: List<SubjectCandidate>, tap: Uv?) {
        val canvas = Canvas(bitmap)
        val w = bitmap.width.toFloat()
        val h = bitmap.height.toFloat()
        val strokeWidth = maxOf(1.6f, w * 0.0035f)
        val textSize = maxOf(13f, w * 0.030f)

        val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            this.strokeWidth = strokeWidth
            strokeCap = Paint.Cap.ROUND
            alpha = 205
        }
        val badgePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
            alpha = 215
        }
        val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.BLACK
            this.textSize = textSize
            typeface = Typeface.DEFAULT_BOLD
        }

        val palette = intArrayOf(
            0xFFFFD54F.toInt(), // #1 warm amber
            0xFF4FC3F7.toInt(), // #2 sky blue
            0xFF81C784.toInt(), // #3 soft green
            0xFFFF8A65.toInt(), // #4 coral
        )

        val occupied = mutableListOf<FaceBox>()
        for (c in list) {
            val color = if (c.userPicked) 0xFFFFD54F.toInt() else palette[(c.id - 1) % palette.size]
            val rect = RectF(
                (c.box.left * w).toFloat(),
                (c.box.top * h).toFloat(),
                (c.box.right * w).toFloat(),
                (c.box.bottom * h).toFloat(),
            )
            // Draw thin translucent corner brackets instead of solid full borders so subject details remain unobscured.
            borderPaint.color = color
            borderPaint.alpha = 210
            val armW = (rect.width() * 0.22f).coerceIn(8f, 28f)
            val armH = (rect.height() * 0.22f).coerceIn(8f, 28f)
            // Top-left
            canvas.drawLine(rect.left, rect.top, rect.left + armW, rect.top, borderPaint)
            canvas.drawLine(rect.left, rect.top, rect.left, rect.top + armH, borderPaint)
            // Top-right
            canvas.drawLine(rect.right - armW, rect.top, rect.right, rect.top, borderPaint)
            canvas.drawLine(rect.right, rect.top, rect.right, rect.top + armH, borderPaint)
            // Bottom-left
            canvas.drawLine(rect.left, rect.bottom, rect.left + armW, rect.bottom, borderPaint)
            canvas.drawLine(rect.left, rect.bottom - armH, rect.left, rect.bottom, borderPaint)
            // Bottom-right
            canvas.drawLine(rect.right - armW, rect.bottom, rect.right, rect.bottom, borderPaint)
            canvas.drawLine(rect.right, rect.bottom - armH, rect.right, rect.bottom, borderPaint)

            val label = c.badgeLabel
            val padX = textSize * 0.24f
            val padY = textSize * 0.14f
            val labelW = textPaint.measureText(label) + padX * 2
            val labelH = textSize + padY * 2
            val badge = placeBadge(c.box, w.toDouble(), h.toDouble(), labelW.toDouble(), labelH.toDouble(), occupied)
            occupied += badge
            val badgeLeft = badge.left.toFloat()
            val badgeTop = badge.top.toFloat()
            badgePaint.color = color
            badgePaint.alpha = 215
            canvas.drawRect(badgeLeft, badgeTop, badgeLeft + labelW, badgeTop + labelH, badgePaint)
            canvas.drawText(label, badgeLeft + padX, badgeTop + padY + textSize * 0.84f, textPaint)
        }

        if (tap != null) {
            val tx = (tap.x * w).toFloat()
            val ty = (tap.y * h).toFloat()
            val radius = maxOf(8f, w * 0.022f)
            val tapStroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = 0xFFFFD54F.toInt()
                style = Paint.Style.STROKE
                this.strokeWidth = maxOf(2.5f, w * 0.006f)
            }
            val tapFill = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = 0xFFFFD54F.toInt()
                style = Paint.Style.FILL
            }
            canvas.drawCircle(tx, ty, radius, tapStroke)
            canvas.drawCircle(tx, ty, radius * 0.28f, tapFill)
        }
    }

    override fun close() {
        releasePixels()
    }

    companion object {
        fun placeBadge(box: FaceBox, width: Double, height: Double, w: Double, h: Double,
            occupied: List<FaceBox>): FaceBox {
            val left = box.left * width
            val right = box.right * width
            val top = box.top * height
            val bottom = box.bottom * height
            fun rect(x: Double, y: Double): FaceBox {
                val l = x.coerceIn(0.0, (width - w).coerceAtLeast(0.0))
                val t = y.coerceIn(0.0, (height - h).coerceAtLeast(0.0))
                return FaceBox(l, t, l + w, t + h)
            }
            val corners = listOf(rect(left, top - h), rect(right - w, top - h),
                rect(left, bottom), rect(right - w, bottom),
                rect(left - w, top), rect(right, top), rect(left - w, bottom - h), rect(right, bottom - h))
            fun overlap(badge: FaceBox) = occupied.sumOf { other ->
                (minOf(badge.right, other.right) - maxOf(badge.left, other.left)).coerceAtLeast(0.0) *
                    (minOf(badge.bottom, other.bottom) - maxOf(badge.top, other.top)).coerceAtLeast(0.0)
            }
            corners.firstOrNull { overlap(it) == 0.0 }?.let { return it }
            // At a clipped frame edge several corners can collapse to the same pixel.
            val beside = occupied.flatMap { other -> listOf(rect(other.right, other.top), rect(other.left - w, other.top),
                rect(other.left, other.bottom), rect(other.left, other.top - h)) }
            return (corners + beside).minWith(compareBy<FaceBox> { overlap(it) }.thenBy { badge ->
                corners.minOf { kotlin.math.hypot(it.left - badge.left, it.top - badge.top) }
            })
        }

        private const val MAX_EDGE_PX = 640f
        private const val JPEG_QUALITY = 76
    }
}
