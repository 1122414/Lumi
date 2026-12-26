package com.lumi.camera.vision

import kotlin.math.abs

/**
 * A small, fixed colour reference for checking detector boxes. Compare the two
 * palettes in both directions: a tiny patch of the same colour on a bystander
 * should not explain the whole subject. Run this on a candidate box, never at
 * each location of the template search.
 */
internal class SubjectAppearance(image: SubjectPixels, box: FaceBox) {
    private val original = sample(image, box)

    fun difference(image: SubjectPixels, box: FaceBox): Double {
        val live = sample(image, box)
        val nearestLive = DoubleArray(original.size) { 75.0 }
        val nearestOriginal = DoubleArray(live.size) { 75.0 }
        var y = 0
        var u = 0
        var v = 0
        for (i in original.indices) {
            val a = original[i]
            val b = live[i]
            y += (a shr 16) - (b shr 16)
            u += (a shr 8 and 255) - (b shr 8 and 255)
            v += (a and 255) - (b and 255)
            for (j in live.indices) {
                val c = live[j]
                val cost = .45 * abs((a shr 16) - (c shr 16)) +
                    abs((a shr 8 and 255) - (c shr 8 and 255)) + abs((a and 255) - (c and 255))
                nearestLive[i] = minOf(nearestLive[i], cost)
                nearestOriginal[j] = minOf(nearestOriginal[j], cost)
            }
        }
        val palette = (nearestLive.sum() + nearestOriginal.sum()) * .5
        // The mean also distinguishes two outfits that share colours in different proportions.
        val mean = .45 * abs(y) + abs(u) + abs(v)
        return (.7 * palette + .3 * mean) / original.size
    }

    private fun sample(image: SubjectPixels, box: FaceBox) = IntArray(35) { i ->
        val x = box.left + (box.right - box.left) * (.20 + .15 * (i % 5))
        val y = box.top + (box.bottom - box.top) * (.14 + .12 * (i / 5))
        image.atSmooth(x, y) ?: 0
    }
}
