package com.lumi.camera.vision

import com.lumi.camera.camera.FrameGeometry
import com.lumi.camera.guidance.Uv
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.roundToInt

/** Keep the point under a finger attached to a moving detail until long-press recognition. */
internal class PressMotion(private val origin: Uv, private val geometry: FrameGeometry, private val startNs: Long) {
    private data class Sample(val timeNs: Long, val image: SubjectPixels, val point: Uv, val matches: Int)
    private data class Position(val x: Int, val y: Int)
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
        val w = image.width
        val h = image.height
        if (w != previous.image.width || h != previous.image.height) return
        val p = previous.point
        val at = Position((p.x * w).roundToInt(), (p.y * h).roundToInt())
        val next = match(previous.image, image, at) ?: return
        val back = match(image, previous.image, next) ?: return
        if (hypot((back.x - at.x).toDouble(), (back.y - at.y).toDouble()) > 2.0) return
        val q = Uv(p.x + (next.x - at.x).toDouble() / w, p.y + (next.y - at.y).toDouble() / h)
        if (q.distance(origin) <= .22) last = Sample(timeNs, image, q, previous.matches + 1)
    }

    // Main thread. A missed match, a stale frame or a short tap keeps the original point.
    fun resolve(timeNs: Long, frame: FrameGeometry?, point: Uv): Uv {
        val s = last ?: return point
        if (timeNs - startNs !in 0..MAX_HOLD_NS || geometry != frame || point.distance(origin) > .005 ||
            timeNs - s.timeNs !in 0..MAX_GAP_NS || s.matches < 2 || s.point.distance(origin) < .015) return point
        return s.point
    }

    private fun match(from: SubjectPixels, to: SubjectPixels, p: Position): Position? {
        val margin = PATCH + SEARCH
        if (p.x !in margin until from.width - margin || p.y !in margin until from.height - margin) return null
        var winner: Position? = null
        var best = 20.0 * AREA
        for (dy in -SEARCH..SEARCH) for (dx in -SEARCH..SEARCH) {
            var score = .55 * AREA * hypot(dx.toDouble(), dy.toDouble())
            for (row in p.y - PATCH..p.y + PATCH) {
                if (score >= best) break
                for (col in p.x - PATCH..p.x + PATCH) {
                    val a = from.pixel(col, row)
                    val b = to.pixel(col + dx, row + dy)
                    score += .55 * abs((a shr 16) - (b shr 16)) +
                        abs((a shr 8 and 255) - (b shr 8 and 255)) + abs((a and 255) - (b and 255))
                }
            }
            if (score < best) {
                best = score
                winner = Position(p.x + dx, p.y + dy)
            }
        }
        return winner
    }

    private companion object {
        const val PATCH = 5
        const val SEARCH = 6
        const val AREA = (PATCH * 2 + 1) * (PATCH * 2 + 1)
        const val MAX_HOLD_NS = 1_200_000_000L
        const val MAX_GAP_NS = 220_000_000L
    }
}
