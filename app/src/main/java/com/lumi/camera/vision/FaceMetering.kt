package com.lumi.camera.vision

import com.lumi.camera.guidance.Uv

internal data class FaceLight(val median: Int, val contrast: Int?)

// Sample the interior and a nearby ring in normalized viewport coordinates.
internal fun faceLight(box: FaceBox, read: (Double, Double) -> Int?): FaceLight? {
    val w = box.right - box.left
    val h = box.bottom - box.top
    val inside = ArrayList<Int>(9)
    val outside = ArrayList<Int>(12)
    fun sample(x: Double, y: Double, into: MutableList<Int>) {
        val u = box.left + w * x
        val v = box.top + h * y
        if (u in 0.0..1.0 && v in 0.0..1.0) read(u, v)?.let(into::add)
    }
    for (t in listOf(0.25, 0.5, 0.75)) {
        for (s in listOf(0.25, 0.5, 0.75)) sample(t, s, inside)
        sample(-0.5, t, outside)
        sample(1.5, t, outside)
        sample(t, -0.5, outside)
        sample(t, 1.5, outside)
    }
    if (inside.size < 3) return null
    val median = inside.sorted()[inside.size / 2]
    return FaceLight(median, if (outside.size >= 4) median - outside.sorted()[outside.size / 2] else null)
}

internal fun faceContrast(box: FaceBox, read: (Double, Double) -> Int?): Int? = faceLight(box, read)?.contrast

internal enum class HeadLine(val tip: String) {
    RAISE("抬高手机，让横线移到头顶上方"),
    LOWER("放低手机，让横线移到下巴下方"),
    CHECK("调整手机高度，避开水平线穿头"),
}

internal fun headLineFor(faces: List<FaceBox>, read: (Double, Double) -> Int?): HeadLine? {
    var result: HeadLine? = null
    for (face in faces) {
        val line = crossing(face, read) ?: continue
        if (result != null && line != result) return HeadLine.CHECK
        result = line
    }
    return result
}

internal fun horizonCrossesHead(box: FaceBox, sideways: Boolean = false, read: (Double, Double) -> Int?): Boolean {
    if (sideways) {
        return horizonCrossesHead(FaceBox(box.top, box.left, box.bottom, box.right)) { x, y -> read(y, x) }
    }
    return crossing(box, read) != null
}

// A lift shifts a nearby face down relative to distant scenery. A tilt alone won't separate them.
// Compare the whole sampled edge interval with the head centre, not just the first matching row.
private fun crossing(box: FaceBox, read: (Double, Double) -> Int?): HeadLine? {
    val halfGap = .018
    var result: HeadLine? = null
    for (row in 1..7) {
        val y = box.top + (box.bottom - box.top) * row / 8
        if (y !in 0.035..0.965) continue
        var up = 0
        var down = 0
        var left = 0
        var right = 0
        for (col in 1..12) {
            val x = col / 13.0
            if (x in (box.left - 0.02)..(box.right + 0.02)) continue
            val a = read(x, y - halfGap) ?: continue
            val b = read(x, y + halfGap) ?: continue
            if (kotlin.math.abs(a - b) < 38) continue
            val above = read(x, y - 0.034) ?: continue
            val below = read(x, y + 0.034) ?: continue
            if (kotlin.math.abs(above - a) > 16 || kotlin.math.abs(below - b) > 16) continue
            if (a > b) up++ else down++
            if (x < box.left) left++ else right++
        }
        if (maxOf(up, down) < 8 || minOf(up, down) > 0 || left < 2 || right < 2) continue
        val direction = when {
            y + halfGap < box.center.y -> HeadLine.RAISE
            y - halfGap > box.center.y -> HeadLine.LOWER
            else -> HeadLine.CHECK
        }
        if (result != null && result != direction) return HeadLine.CHECK
        result = direction
    }
    return result
}

// Ignore clipped reflections when inferring direction. Clipping itself uses the unfiltered median.
internal fun facePatch(face: FaceBox, x: Double, y: Double, read: (Double, Double) -> Int?): Int? {
    val values = buildList {
        for (i in -2..2) for (j in -2..2) {
            val u = face.left + (x + i*.025)*(face.right-face.left)
            val v = face.top + (y + j*.023)*(face.bottom-face.top)
            read(u,v)?.takeIf { it in 0..241 }?.let(::add)
        }
    }.sorted()
    return values.takeIf { it.size >= 8 }?.let { it[it.size/2] }
}

internal fun cheekMedians(face: FaceBox, read: (Double, Double) -> Int?) =
    facePatch(face, .28, .61, read) to facePatch(face, .72, .61, read)

// Keep a single sustained horizontal transition spanning most of the photograph.
// Ambiguous bands (shelves, blinds, repeating facades) do not establish a horizon.
internal fun horizonLine(pixels: SubjectPixels, axes: CaptureAxes): Double? {
    val inverse = axes.inverse
    fun y(x: Double, row: Double): Int {
        val p = inverse.point(Uv(x,row))
        return (pixels.at(p.x,p.y) ?: 0) ushr 16
    }
    val rows = (3..29).filter { i ->
        val row = i/32.0
        var positive = 0
        var negative = 0
        for (j in 1..12) {
            val x = j/13.0
            val above = y(x,row-.022)
            val below = y(x,row+.022)
            if (kotlin.math.abs(above-y(x,row-.047)) > 12 || kotlin.math.abs(below-y(x,row+.047)) > 12) continue
            if (above-below >= 38) positive++ else if (below-above >= 38) negative++
        }
        maxOf(positive,negative) >= 10
    }
    return rows.takeIf { it.isNotEmpty() && it.last()-it.first() <= 1 }?.average()?.div(32.0)
}
