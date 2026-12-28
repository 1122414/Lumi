package com.lumi.camera.vision

import com.lumi.camera.camera.FrameGeometry
import com.lumi.camera.guidance.Uv
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.roundToInt

/** Keep the point under a finger attached to a moving detail until long-press recognition. */
internal class PressMotion(private val origin: Uv, private val geometry: FrameGeometry, private val startNs: Long) {
    private data class Sample(val timeNs: Long, val image: SubjectPixels, val point: Uv, val matches: Int)
    @Volatile private var last: Sample? = null

    // Analysis thread only. Don't incur continuous idle sampling or attempt to
    // follow a subject across a lens, orientation or viewport change.
    fun wantsFrame(timeNs: Long, frame: FrameGeometry): Boolean {
        if (frame != geometry || timeNs - startNs !in 0..MAX_HOLD_NS) return false
        val previous = last ?: return timeNs - startNs <= MAX_GAP_NS
        return timeNs - previous.timeNs in 60_000_000L..MAX_GAP_NS
    }

    fun observe(timeNs: Long, frame: FrameGeometry, image: SubjectPixels) {
        if (!wantsFrame(timeNs, frame)) return
        val previous = last
        if (previous == null) {
            last = Sample(timeNs, image, origin, 0)
            return
        }
        val q = PatchMotion.PRESS.follow(previous.image, image, previous.point) ?: return
        if (q.distance(origin) <= .22) last = Sample(timeNs, image, q, previous.matches + 1)
    }

    // Main thread. A missed match, a stale frame or a short tap keeps the original point.
    fun resolve(timeNs: Long, frame: FrameGeometry?, point: Uv): Uv {
        val s = last ?: return point
        if (timeNs - startNs !in 0..MAX_HOLD_NS || geometry != frame || point.distance(origin) > .005 ||
            timeNs - s.timeNs !in 0..MAX_GAP_NS || s.matches < 2 || s.point.distance(origin) < .015) return point
        return s.point
    }

    private companion object {
        const val MAX_HOLD_NS = 1_200_000_000L
        const val MAX_GAP_NS = 220_000_000L
    }
}

// The moving detail must return to its source in the reverse search. A clipped
// colour cost lets a face move past a high-contrast edge at the side of the frame.
internal enum class PatchMotion(private val patch: Int, private val search: Int,
    private val penalty: Double, limit: Double) {
    PRESS(5, 6, .55, 20.0),
    FACE(4, 8, .15, 18.0);

    private val area = (patch * 2 + 1) * (patch * 2 + 1)
    private val threshold = limit * area
    private data class Position(val x: Int, val y: Int)

    fun follow(from: SubjectPixels, to: SubjectPixels, p: Uv): Uv? {
        val w = from.width
        val h = from.height
        if (w != to.width || h != to.height) return null
        val at = Position((p.x * w).roundToInt(), (p.y * h).roundToInt())
        val next = match(from, to, at) ?: return null
        val back = match(to, from, next) ?: return null
        if (hypot((back.x - at.x).toDouble(), (back.y - at.y).toDouble()) > 2.0) return null
        return Uv(p.x + (next.x - at.x).toDouble() / w, p.y + (next.y - at.y).toDouble() / h)
    }

    private fun match(from: SubjectPixels, to: SubjectPixels, p: Position): Position? {
        val margin = patch + search
        if (p.x !in margin until from.width - margin || p.y !in margin until from.height - margin) return null
        val context = this == FACE && p.x in 7 + search until from.width - 7 - search
        var winner: Position? = null
        var best = threshold
        for (dy in -search..search) for (dx in -search..search) {
            var score = penalty * area * hypot(dx.toDouble(), dy.toDouble())
            // Diagonal or repeated patterns may slide in two directions. A few
            // samples near the silhouette resolve ties without letting the background dominate.
            if (context) {
                for (side in -7..7 step 14) for (row in p.y - 4..p.y + 4 step 2) {
                    val a = from.pixel(p.x + side, row) shr 16
                    val b = to.pixel(p.x + side + dx, row + dy) shr 16
                    score += minOf(12, abs(a - b))
                }
            }
            for (row in p.y - patch..p.y + patch) {
                if (score >= best) break
                for (col in p.x - patch..p.x + patch) {
                    val a = from.pixel(col, row)
                    val b = to.pixel(col + dx, row + dy)
                    val error = .55 * abs((a shr 16) - (b shr 16)) +
                        abs((a shr 8 and 255) - (b shr 8 and 255)) + abs((a and 255) - (b and 255))
                    score += if (this == FACE) minOf(25.0, error) else error
                }
            }
            if (score < best) {
                best = score
                winner = Position(p.x + dx, p.y + dy)
            }
        }
        return winner
    }
}
