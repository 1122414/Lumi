package com.lumi.camera.ui

import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.unit.dp
import com.lumi.camera.camera.Point

// Clip the decoration only. Offscreen points are still needed for tracking and crop checks.
internal fun visibleLockBounds(points: List<Point?>, width: Float, height: Float, inset: Float): Rect? {
    if (!width.isFinite() || !height.isFinite() || !inset.isFinite() || inset < 0f || width <= 2 * inset || height <= 2 * inset) return null
    var l = width
    var t = height
    var r = 0f
    var b = 0f
    for (p in points) {
        if (p == null || !p.x.isFinite() || !p.y.isFinite()) continue
        l = minOf(l, p.x)
        t = minOf(t, p.y)
        r = maxOf(r, p.x)
        b = maxOf(b, p.y)
    }
    val box = Rect(maxOf(inset, l), maxOf(inset, t), minOf(width - inset, r), minOf(height - inset, b))
    return box.takeIf { it.width >= 2 * inset && it.height >= 2 * inset && !it.isEmpty }
}

internal fun DrawScope.drawSubjectLock(points: List<Point?>, measured: Boolean) {
    val box = visibleLockBounds(points, size.width, size.height, 3.dp.toPx()) ?: return
    val blue = Color(0xFF46A9FF)
    if (measured && points.all { it != null && it.x.isFinite() && it.y.isFinite() }) {
        val contour = Path()
        points.forEachIndexed { index, point ->
            if (point != null) {
                if (index == 0) contour.moveTo(point.x, point.y) else contour.lineTo(point.x, point.y)
            }
        }
        contour.close()
        drawPath(contour, blue.copy(alpha = .48f), style = Stroke(1.dp.toPx(), join = StrokeJoin.Round))
    }
    val edge = minOf(box.width, box.height)
    val arm = (.23f * edge).coerceIn(10.dp.toPx(), 19.dp.toPx()).coerceAtMost(.4f * edge)
    val radius = minOf(6.dp.toPx(), .46f * arm)
    val corners = Path()
    fun corner(x: Float, y: Float, dx: Float, dy: Float) {
        corners.moveTo(x + arm * dx, y)
        corners.lineTo(x + radius * dx, y)
        corners.quadraticTo(x, y, x, y + radius * dy)
        corners.lineTo(x, y + arm * dy)
    }
    corner(box.left, box.top, 1f, 1f)
    corner(box.right, box.top, -1f, 1f)
    corner(box.left, box.bottom, 1f, -1f)
    corner(box.right, box.bottom, -1f, -1f)
    drawPath(corners, Color.Black.copy(alpha = .44f), style = Stroke(4.dp.toPx(), cap = StrokeCap.Round))
    drawPath(corners, blue, style = Stroke(2.3.dp.toPx(), cap = StrokeCap.Round))
}
