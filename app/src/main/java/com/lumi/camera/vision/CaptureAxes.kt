package com.lumi.camera.vision

import com.lumi.camera.camera.Point
import com.lumi.camera.camera.FrameGeometry
import com.lumi.camera.guidance.Uv
import com.lumi.camera.shotplan.SubjectCandidate

/** From the already mirrored preview to the upright saved photograph (quarter turns CCW). */
internal data class CaptureAxes(val turns: Int = 0) {
    init { require(turns in 0..3) }
    val inverse get() = CaptureAxes((4 - turns) % 4)
    val sideways get() = turns % 2 == 1
    fun point(p: Uv): Uv = when (turns) {
        1 -> Uv(p.y, 1 - p.x)
        2 -> Uv(1 - p.x, 1 - p.y)
        3 -> Uv(1 - p.y, p.x)
        else -> p
    }
    fun previewPoint(photo: Uv, width: Float, height: Float): Point {
        val uv = inverse.point(photo)
        return Point((uv.x * width).toFloat(), (uv.y * height).toFloat())
    }

    fun box(b: FaceBox): FaceBox {
        if (turns == 0) return b
        val a = point(Uv(b.left, b.top))
        val z = point(Uv(b.right, b.bottom))
        return FaceBox(minOf(a.x,z.x), minOf(a.y,z.y), maxOf(a.x,z.x), maxOf(a.y,z.y))
    }
    fun candidate(c: SubjectCandidate): SubjectCandidate = if (turns == 0) c else
        c.copy(box = box(c.box), seed = point(c.seed), associatedFace = c.associatedFace?.let(::box),
            members = c.members.map(::candidate))
    fun geometry(g: FrameGeometry) = g.copy(rotation = Math.floorMod(g.rotation + turns * (if (g.mirrored) 90 else -90), 360))
}

internal val FaceBox.center get() = Uv((left + right) / 2, (top + bottom) / 2)
internal val FaceBox.corners get() = listOf(Uv(left,top), Uv(right,top), Uv(right,bottom), Uv(left,bottom))
internal fun List<Uv>.bounds() = FaceBox(minOf { it.x }, minOf { it.y }, maxOf { it.x }, maxOf { it.y })
