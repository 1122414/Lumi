package com.lumi.camera.shotplan

import com.lumi.camera.guidance.Observation
import com.lumi.camera.guidance.Uv
import com.lumi.camera.vision.CaptureAxes
import com.lumi.camera.vision.FaceBox
import com.lumi.camera.vision.center
import kotlin.math.abs

/** Optional photographer advice. This never changes the shutter gate, zoom or alignment target. */
internal enum class PortraitViewpoint(val hint: String, val tip: String) {
    RAISE_EYES("人像 · 平视", "抬高手机到对方眼睛高度"),
    LOWER_EYES("人像 · 平视", "放低手机到对方眼睛高度"),
    RAISE_CHEST("半身 · 胸口高", "抬到对方胸口高，减轻仰拍"),
    RAISE_WAIST("全身 · 腰高", "抬到对方腰高，减轻近大远小"),
    LOWER_WAIST("全身 · 腰高", "降到对方腰高，避免俯拍显腿短"),
    GROUP_HIGH("合影 · 平视", "放低手机，平视整组人"),
    GROUP_LOW("合影 · 平视", "抬高手机，平视整组人"),
    GROUP_EDGE("合影 · 边缘易拉伸", "确认身后安全，再退远些留出两侧");

    companion object {
        fun recommend(current: Observation, axes: CaptureAxes, scale: ShotScale?,
            faces: List<FaceBox>, body: FaceBox? = null): PortraitViewpoint? {
            val lens = current.lens
            if (lens.front || lens.fx <= 0 || lens.fy <= 0 ||
                abs(current.pose.effectiveRollDeg(axes.turns, 0) ?: return null) > 7.0) return null
            // Measure the elevation of the ray to the person in world space. Tilting the
            // camera in place changes the pixel location, but not the physical viewpoint.
            fun elevation(point: Uv) = (current.pose * lens.lookAt(axes.inverse.point(point))).elevationDeg()
            fun eye(face: FaceBox) = Uv(face.center.x, face.top + .42 * (face.bottom - face.top))
            if (scale == ShotScale.FULL_BODY) {
                val b = body?.let(axes::box) ?: return null
                if (b.top < .025 || b.bottom > .975 || b.bottom - b.top < .45) return null
                val waist = elevation(b.center)
                return when {
                    waist > 8.0 -> RAISE_WAIST
                    waist < -8.0 -> LOWER_WAIST
                    else -> null
                }
            }
            val photo = faces.map(axes::box)
            if (photo.any { it.top <= .01 || it.bottom >= .99 || it.bottom - it.top < .045 }) return null
            if (scale == ShotScale.GROUP) {
                if (photo.size < 2) return null
                val focal = if (axes.sideways) lens.fy else lens.fx
                val principal = axes.point(Uv(lens.cx, lens.cy)).x
                if (photo.any { (it.left < .1 || it.right > .9) && abs(it.center.x - principal) / focal > .55 })
                    return GROUP_EDGE
                // A staggered group can have several natural eye levels.
                val levels = photo.map { elevation(eye(it)) }
                return when {
                    levels.all { it > 10.0 } -> GROUP_LOW
                    levels.all { it < -10.0 } -> GROUP_HIGH
                    else -> null
                }
            }
            if (scale != ShotScale.CLOSEUP && scale != ShotScale.HALF_BODY) return null
            val face = photo.singleOrNull() ?: return null
            val eyes = eye(face)
            val angle = elevation(eyes)
            if (angle < -9.0) return LOWER_EYES
            if (angle <= 9.0) return null
            if (scale == ShotScale.CLOSEUP) return RAISE_EYES
            // For half-length portraits anywhere from chest to eye height can be natural.
            val chest = eyes.y + .85 * (face.bottom - face.top)
            return RAISE_CHEST.takeIf { chest < .98 && elevation(Uv(eyes.x, chest)) > 8.0 }
        }
    }
}
