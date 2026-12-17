package com.lumi.camera.shotplan

import com.lumi.camera.guidance.Uv
import com.lumi.camera.vision.FaceBox
import com.lumi.camera.vision.SceneFrame
import com.lumi.camera.vision.center
import com.lumi.camera.vision.horizonLine
import kotlin.math.abs

/** A measured scene anchor in photograph coordinates, only for an automatic, single-person shot. */
internal fun portraitBackdrop(frame: SceneFrame, subject: SubjectCandidate?, box: FaceBox): Uv? {
    if (subject == null || !subject.person || subject.isGroup || !subject.hasPersonEvidence(frame) ||
        frame.lumaStats?.horizonCrossesHead == true) return null
    val height = box.bottom - box.top
    if (height < .14 || !OnDeviceCompositionAdvisor.isSmallPortrait(box.right - box.left, height) ||
        box.left < .12 || box.right > .88 || box.bottom > .94 || box.top < .28 || box.center.y < .44) return null
    val pixels = frame.pixels ?: return null
    if (minOf(pixels.width, pixels.height) < 64) return null
    val line = horizonLine(pixels, frame.axes) ?: return null
    val head = subject.associatedFace?.let(frame.axes::box)?.top ?: box.top
    if (line !in .16..minOf(.52, minOf(head, box.top) - .05)) return null

    // A wall seam or letterbox also spans the frame. Require visible detail at several depths
    // on BOTH sides, without counting the selected person's silhouette.
    val inverse = frame.axes.inverse
    fun layers(start: Double, end: Double): Int {
        var layers = 0
        for (row in 1..5) {
            val y = line + (.94 - line) * row / 6
            var low = 255
            var high = 0
            var count = 0
            for (col in 0..6) {
                val p = inverse.point(Uv(start + (end - start) * col / 6, y))
                val luma = (pixels.atSmooth(p.x, p.y) ?: continue) ushr 16
                if (luma !in 22..232) continue
                count++
                low = minOf(low, luma)
                high = maxOf(high, luma)
            }
            if (count >= 5 && high - low >= 24) layers++
        }
        return layers
    }
    if (layers(.035, box.left - .035) < 2 || layers(box.right + .035, .965) < 2) return null

    val center = box.center
    val yaw = subject.headEulerAngleY?.takeIf { subject.associatedFace != null && subject.confidence >= .6f }
        ?.times(if (frame.geometry.mirrored) -1 else 1) ?: 0f
    // Keep an intentional central axis or existing lead room. Avoid sweeping away the very
    // surroundings that motivated the wider shot just to put the person on a grid line.
    val x = when {
        yaw >= 15f -> minOf(center.x, .37)
        yaw <= -15f -> maxOf(center.x, .63)
        else -> center.x.coerceIn(.30, .70)
    }.coerceIn(center.x - .09, center.x + .09)
    val shift = (1.0 / 3 - line).coerceIn(-.08, .08)
    val y = (center.y + shift).coerceIn(.54, .69).coerceIn(center.y - .08, center.y + .08)
    return Uv(x, if (abs(y - center.y) < .025) center.y else y)
}
