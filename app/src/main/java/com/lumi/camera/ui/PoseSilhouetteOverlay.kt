package com.lumi.camera.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.lumi.camera.shotplan.PoseLayout
import com.lumi.camera.shotplan.PoseSilhouette

/**
 * Draws a subtle, editorial dashed vector pose silhouette in the viewfinder to guide portrait
 * posture and placement without cluttering the image.
 */
internal fun DrawScope.drawPoseSilhouette(layout: PoseLayout) {
    val ink = LumiColors.Ivory.copy(alpha = 0.48f)
    val guide = LumiColors.Ivory.copy(alpha = 0.22f)
    val dash = PathEffect.dashPathEffect(floatArrayOf(7.dp.toPx(), 5.dp.toPx()))
    val stroke = Stroke(width = 1.6.dp.toPx(), cap = StrokeCap.Round, pathEffect = dash)
    val fine = Stroke(width = 1.dp.toPx(), cap = StrokeCap.Round, pathEffect = dash)
    drawOval(ink, Offset(layout.headTopLeft.x, layout.headTopLeft.y), Size(layout.headWidth, layout.headHeight), style = stroke)
    for (line in layout.strokes) {
        val path = Path().apply {
            moveTo(line.start.x, line.start.y)
            val control = line.control
            if (control == null) lineTo(line.end.x, line.end.y)
            else quadraticTo(control.x, control.y, line.end.x, line.end.y)
        }
        drawPath(path, if (line.guide) guide else ink, style = if (line.guide) fine else stroke)
    }
}

@Composable
internal fun PoseSilhouetteToggleChip(
    silhouette: PoseSilhouette,
    visible: Boolean,
    onToggle: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Surface(
        onClick = onToggle,
        shape = RoundedCornerShape(16.dp),
        color = if (visible) LumiColors.Ivory.copy(alpha = 0.18f) else LumiColors.GlassDark,
        border = BorderStroke(
            width = 1.dp,
            color = if (visible) LumiColors.Ivory.copy(alpha = 0.72f) else LumiColors.HairlineStrong,
        ),
        modifier = modifier,
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = if (visible) "姿态线框 · ${silhouette.label}" else "显示姿态线框",
                color = if (visible) LumiColors.Ivory else LumiColors.TextSecondary,
                fontSize = 11.sp,
                fontWeight = FontWeight.Medium,
            )
        }
    }
}
