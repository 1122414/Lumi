package com.lumi.camera.filter

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RadialGradient
import android.graphics.Shader
import com.lumi.camera.vision.SubjectPixels
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow

// Renders cached scenic reference cards for the bottom filter selector using the exact same
// 3D LUT + parametric grading + YCbCr skin-tone math as the real-time OpenGL shader.
internal object FilterThumbnailRenderer {
    const val THUMB_SIZE = 96
    private const val REF_W = 108
    private const val REF_H = 128

    @Volatile
    private var cachedReferenceThumbs: Map<FilterPreset, Bitmap>? = null

    fun referencePresets(): Map<FilterPreset, Bitmap> {
        cachedReferenceThumbs?.let { existing ->
            if (existing.isNotEmpty() && existing.values.none { it.isRecycled }) return existing
        }
        val base = createReferenceSampleBitmap(REF_W, REF_H)
        val rendered = renderAllPresets(base)
        cachedReferenceThumbs = rendered
        return rendered
    }

    /**
     * Paints a crisp, color-rich miniature travel scene (azure sky, sunlit clouds, glowing sun,
     * lush foliage + crimson accent, warm terracotta wall with deep shadow, and sunlit water/road)
     * so every preset's tonal curve, split-tone, matte fade, and color science stands out clearly.
     */
    internal fun createReferenceSampleBitmap(width: Int = REF_W, height: Int = REF_H): Bitmap {
        val bmp = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bmp)
        val w = width.toFloat()
        val h = height.toFloat()
        val paint = Paint(Paint.ANTI_ALIAS_FLAG)

        // 1. Clear azure-to-warm-horizon sky gradient
        paint.shader = LinearGradient(
            0f, 0f, 0f, h * 0.56f,
            intArrayOf(0xFF2166C2.toInt(), 0xFF5FA8E8.toInt(), 0xFFCFE6F7.toInt(), 0xFFFCE2C0.toInt()),
            floatArrayOf(0f, 0.45f, 0.80f, 1f),
            Shader.TileMode.CLAMP,
        )
        canvas.drawRect(0f, 0f, w, h * 0.58f, paint)

        // 2. Radiant sun highlight (showcases highlight rolloff & CCD/Night glow)
        paint.shader = RadialGradient(
            w * 0.28f, h * 0.24f, w * 0.34f,
            intArrayOf(0xFFFFFDF4.toInt(), 0xDDFFE9B5.toInt(), 0x00FFE4A8),
            floatArrayOf(0f, 0.32f, 1f),
            Shader.TileMode.CLAMP,
        )
        canvas.drawCircle(w * 0.28f, h * 0.24f, w * 0.34f, paint)
        paint.shader = null

        // Soft sunlit clouds
        paint.color = 0xD8FFFDF8.toInt()
        canvas.drawOval(w * 0.44f, h * 0.14f, w * 0.92f, h * 0.27f, paint)
        paint.color = 0xAAFFFFFF.toInt()
        canvas.drawOval(w * 0.08f, h * 0.28f, w * 0.52f, h * 0.38f, paint)

        // 3. Distant coastal sea / mountain silhouette (deep cyan-blue midtones)
        paint.shader = LinearGradient(
            0f, h * 0.50f, 0f, h * 0.72f,
            intArrayOf(0xFF2B6F94.toInt(), 0xFF1F4E6E.toInt()),
            null,
            Shader.TileMode.CLAMP,
        )
        canvas.drawRect(0f, h * 0.50f, w, h * 0.72f, paint)
        paint.shader = null

        // 4. Warm cream & terracotta architecture on the right + deep shadow side
        paint.shader = LinearGradient(
            w * 0.56f, h * 0.30f, w, h * 0.88f,
            intArrayOf(0xFFE7B68A.toInt(), 0xFFD48B62.toInt(), 0xFF8C533B.toInt()),
            floatArrayOf(0f, 0.55f, 1f),
            Shader.TileMode.CLAMP,
        )
        canvas.drawRect(w * 0.56f, h * 0.32f, w, h * 0.88f, paint)
        paint.shader = null

        // Deep architectural shadow & warm tungsten café window
        paint.color = 0xFF232833.toInt()
        canvas.drawRect(w * 0.68f, h * 0.44f, w * 0.88f, h * 0.62f, paint)
        paint.color = 0xFFFFD384.toInt()
        canvas.drawRect(w * 0.71f, h * 0.47f, w * 0.85f, h * 0.59f, paint)

        // 5. Lush emerald foliage + crimson flower accent on left (tests Classic Chrome / Oxygen / Mist greens & reds)
        paint.shader = LinearGradient(
            0f, h * 0.34f, w * 0.44f, h * 0.82f,
            intArrayOf(0xFF43A05E.toInt(), 0xFF256E3E.toInt(), 0xFF143C24.toInt()),
            floatArrayOf(0f, 0.55f, 1f),
            Shader.TileMode.CLAMP,
        )
        canvas.drawCircle(w * 0.14f, h * 0.52f, w * 0.28f, paint)
        canvas.drawCircle(w * 0.28f, h * 0.62f, w * 0.22f, paint)
        paint.shader = null

        // Vivid crimson bougainvillea accents
        paint.color = 0xFFD93848.toInt()
        canvas.drawCircle(w * 0.16f, h * 0.49f, w * 0.065f, paint)
        canvas.drawCircle(w * 0.26f, h * 0.56f, w * 0.055f, paint)
        paint.color = 0xFFF25C6E.toInt()
        canvas.drawCircle(w * 0.12f, h * 0.57f, w * 0.048f, paint)

        // 6. Sunlit warm pavement foreground + deep diagonal shadow (tests contrast & matte black toe)
        paint.shader = LinearGradient(
            0f, h * 0.70f, w, h,
            intArrayOf(0xFFDFC7A8.toInt(), 0xFFB89B7C.toInt(), 0xFF2B2A30.toInt()),
            floatArrayOf(0f, 0.52f, 1f),
            Shader.TileMode.CLAMP,
        )
        canvas.drawRect(0f, h * 0.70f, w, h, paint)
        paint.shader = null

        val shadowPath = Path().apply {
            moveTo(0f, h * 0.82f)
            lineTo(w * 0.54f, h * 0.74f)
            lineTo(w, h * 0.90f)
            lineTo(w, h)
            lineTo(0f, h)
            close()
        }
        paint.color = 0xA8181C24.toInt()
        canvas.drawPath(shadowPath, paint)

        // 7. Natural warm sunlit skin-tone portrait bust at lower center (shows skin protection & Soft Portrait)
        paint.color = 0xFFE6B596.toInt()
        canvas.drawCircle(w * 0.48f, h * 0.66f, w * 0.105f, paint)
        paint.color = 0xFF2E3440.toInt()
        canvas.drawArc(w * 0.37f, h * 0.55f, w * 0.59f, h * 0.73f, 185f, 170f, true, paint)
        paint.color = 0xFFF5F2EC.toInt()
        canvas.drawOval(w * 0.30f, h * 0.75f, w * 0.66f, h * 1.06f, paint)

        return bmp
    }

    fun sampleSquareFromPixels(pixels: SubjectPixels, size: Int = THUMB_SIZE): Bitmap? {
        val sw = pixels.width
        val sh = pixels.height
        if (sw <= 0 || sh <= 0) return null
        val cropSide = minOf(sw, sh)
        val x0 = (sw - cropSide) / 2
        val y0 = (sh - cropSide) / 2
        val srcArgb = pixels.argb()
        val dst = IntArray(size * size)
        for (y in 0 until size) {
            val sy = (y0 + (y * cropSide) / size).coerceIn(0, sh - 1)
            val srcRow = sy * sw
            val dstRow = y * size
            for (x in 0 until size) {
                val sx = (x0 + (x * cropSide) / size).coerceIn(0, sw - 1)
                dst[dstRow + x] = srcArgb[srcRow + sx]
            }
        }
        return Bitmap.createBitmap(dst, size, size, Bitmap.Config.ARGB_8888)
    }

    fun renderAllPresets(sourceSquare: Bitmap): Map<FilterPreset, Bitmap> {
        val w = sourceSquare.width
        val h = sourceSquare.height
        if (w <= 0 || h <= 0) return emptyMap()
        val srcPixels = IntArray(w * h)
        sourceSquare.getPixels(srcPixels, 0, w, 0, 0, w, h)

        val result = LinkedHashMap<FilterPreset, Bitmap>(FilterPreset.selectablePresets.size)
        val rgbTmp = FloatArray(3)
        for (preset in FilterPreset.selectablePresets) {
            if (preset == FilterPreset.ORIGINAL) {
                result[preset] = sourceSquare
                continue
            }
            val lut = ColorLut3D.forPreset(preset)
            val grade = preset.baseGrade
            val skinProtect = grade.skinProtect
            val isMonochrome = grade.saturation <= -0.99f
            val lutStrength = 0.94f
            val paramScale = 0.72f
            val expMul = 2f.pow(grade.exposure * paramScale)
            val dst = IntArray(srcPixels.size)
            for (y in 0 until h) {
                val vy = (y + 0.5f) / h - 0.5f
                val rowOff = y * w
                for (x in 0 until w) {
                    val idx = rowOff + x
                    val px = srcPixels[idx]
                    val r0 = ((px ushr 16) and 0xFF) / 255f
                    val g0 = ((px ushr 8) and 0xFF) / 255f
                    val b0 = (px and 0xFF) / 255f

                    val skin = if (isMonochrome) 0f else ColorLut3D.skinWeightYCbCr(r0, g0, b0) * skinProtect
                    lut.sample(r0, g0, b0, rgbTmp)
                    var lr = rgbTmp[0]
                    var lg = rgbTmp[1]
                    var lb = rgbTmp[2]
                    if (!isMonochrome && skin > 0.01f) {
                        val baseL = (0.299f * r0 + 0.587f * g0 + 0.114f * b0).coerceAtLeast(0.005f)
                        val lutL = 0.299f * lr + 0.587f * lg + 0.114f * lb
                        val lumaScale = (lutL / baseL).coerceIn(0.65f, 1.38f)
                        val nr = (r0 * lumaScale).coerceIn(0f, 1f)
                        val ng = (g0 * lumaScale).coerceIn(0f, 1f)
                        val nb = (b0 * lumaScale).coerceIn(0f, 1f)
                        val keep = (skin * 0.46f).coerceIn(0f, 0.56f)
                        lr += (nr - lr) * keep
                        lg += (ng - lg) * keep
                        lb += (nb - lb) * keep
                    }
                    var r = r0 + (lr - r0) * lutStrength
                    var g = g0 + (lg - g0) * lutStrength
                    var b = b0 + (lb - b0) * lutStrength

                    // Exposure + WB tint
                    r *= expMul
                    g *= expMul
                    b *= expMul
                    val tempEff = grade.temperature * paramScale * (1f - 0.55f * skin)
                    val tintEff = grade.tint * paramScale * (1f - 0.65f * skin)
                    r = (r + tempEff * 0.18f + tintEff * 0.06f).coerceIn(0f, 1f)
                    g = (g - tintEff * 0.10f).coerceIn(0f, 1f)
                    b = (b - tempEff * 0.20f + tintEff * 0.05f).coerceIn(0f, 1f)

                    // Shadows / highlights + contrast + fade
                    val l = 0.299f * r + 0.587f * g + 0.114f * b
                    val invL = 1f - l
                    val toneDelta = grade.shadows * invL * invL * 0.30f * paramScale +
                        grade.highlights * l * l * 0.32f * paramScale
                    r = (r + toneDelta).coerceIn(0f, 1f)
                    g = (g + toneDelta).coerceIn(0f, 1f)
                    b = (b + toneDelta).coerceIn(0f, 1f)

                    val cScale = 1f + grade.contrast * paramScale
                    val fadeFloor = grade.fade * 0.45f * paramScale
                    r = fadeFloor + ((r - 0.5f) * cScale + 0.5f).coerceIn(0f, 1f) * (1f - fadeFloor)
                    g = fadeFloor + ((g - 0.5f) * cScale + 0.5f).coerceIn(0f, 1f) * (1f - fadeFloor)
                    b = fadeFloor + ((b - 0.5f) * cScale + 0.5f).coerceIn(0f, 1f) * (1f - fadeFloor)

                    // Split toning
                    val splitL = 0.299f * r + 0.587f * g + 0.114f * b
                    val splitScale = (1f - 0.58f * skin) * paramScale
                    val shW = (1f - splitL).coerceAtLeast(0.0001f).pow(1.7f) * splitScale
                    val hiW = splitL.coerceAtLeast(0.0001f).pow(1.7f) * splitScale
                    r = (r + grade.shadowTint.r * shW + grade.highlightTint.r * hiW).coerceIn(0f, 1f)
                    g = (g + grade.shadowTint.g * shW + grade.highlightTint.g * hiW).coerceIn(0f, 1f)
                    b = (b + grade.shadowTint.b * shW + grade.highlightTint.b * hiW).coerceIn(0f, 1f)

                    // Saturation / vibrance / monochrome
                    val gray = 0.36f * r + 0.54f * g + 0.10f * b
                    if (isMonochrome) {
                        r = gray + (r - gray) * 0.04f
                        g = gray + (g - gray) * 0.04f
                        b = gray + (b - gray) * 0.04f
                    } else {
                        val mx = max(r, max(g, b))
                        val mn = min(r, min(g, b))
                        val vibBoost = grade.vibrance * paramScale * (1f - (mx - mn)) * (1f - 0.60f * skin)
                        val satFactor = max(0f, 1f + grade.saturation * paramScale + vibBoost)
                        r = (gray + (r - gray) * satFactor).coerceIn(0f, 1f)
                        g = (gray + (g - gray) * satFactor).coerceIn(0f, 1f)
                        b = (gray + (b - gray) * satFactor).coerceIn(0f, 1f)
                    }

                    // Highlight glow approximation + vignette
                    if (grade.glow > 0.005f) {
                        val gl = 0.299f * r + 0.587f * g + 0.114f * b
                        if (gl > 0.58f) {
                            val boost = ((gl - 0.58f) / 0.42f) * grade.glow * 0.38f
                            r = (r + r * boost).coerceIn(0f, 1f)
                            g = (g + g * boost).coerceIn(0f, 1f)
                            b = (b + b * boost).coerceIn(0f, 1f)
                        }
                    }
                    if (grade.vignette > 0.005f) {
                        val vx = (x + 0.5f) / w - 0.5f
                        val dist = (vx * vx + vy * vy) * 2.5f
                        val vig = (1f - dist * grade.vignette).coerceIn(0.54f, 1f)
                        r *= vig; g *= vig; b *= vig
                    }

                    // Apply default intensity (0.92)
                    val t = FilterAdjuster.DEFAULT_INTENSITY
                    val outR = (r0 + (r - r0) * t).coerceIn(0f, 1f)
                    val outG = (g0 + (g - g0) * t).coerceIn(0f, 1f)
                    val outB = (b0 + (b - b0) * t).coerceIn(0f, 1f)
                    dst[idx] = (0xFF shl 24) or
                        ((outR * 255f + 0.5f).toInt() shl 16) or
                        ((outG * 255f + 0.5f).toInt() shl 8) or
                        (outB * 255f + 0.5f).toInt()
                }
            }
            result[preset] = Bitmap.createBitmap(dst, w, h, Bitmap.Config.ARGB_8888)
        }
        return result
    }
}
