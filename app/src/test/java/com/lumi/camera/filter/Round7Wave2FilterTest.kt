package com.lumi.camera.filter

import com.lumi.camera.camera.LiveTelemetry
import com.lumi.camera.vision.SubjectPixels
import com.lumi.camera.vision.YuvRange
import com.lumi.camera.vision.viewportLumaStats
import org.junit.Assert.*
import org.junit.Test

class Round7Wave2FilterTest {
    private fun stats(y: Int, range: YuvRange) = viewportLumaStats(emptyList(), range) { _, _ -> y }!!

    @Test fun d3BothWhiteEndpointsClipAll36PointsAndMatchNeutralRgb() {
        for ((range, y) in listOf(YuvRange.LIMITED to 235, YuvRange.FULL to 255)) {
            var count = 0
            val stats = viewportLumaStats(emptyList(), range) { _, _ -> count++; y }!!
            assertEquals(36, count)
            assertEquals(255, stats.meanLuma)
            assertEquals(100, stats.highlightClipPct)
            assertEquals(-1, SubjectPixels(1, 1, intArrayOf((y shl 16) or 0x8080), range).argb().single())
            val delta = FilterAdjuster.telemetryDelta(FilterPreset.OXYGEN,
                LiveTelemetry(meanLuma = stats.meanLuma, highlightClipPct = stats.highlightClipPct))
            assertTrue(delta.highlights < 0 && delta.glow < 0)
        }
    }

    @Test fun d3Limited218AndFull235AreBelowWhiteClippingAndBlackLevelsMatch() {
        assertEquals(YuvRange.LIMITED, YuvRange.fromDataSpace(android.hardware.DataSpace.DATASPACE_BT709))
        assertEquals(YuvRange.FULL, YuvRange.fromDataSpace(android.hardware.DataSpace.DATASPACE_JFIF))
        assertEquals(YuvRange.LIMITED, YuvRange.fromDataSpace(android.hardware.DataSpace.DATASPACE_UNKNOWN))
        assertEquals(0, stats(218, YuvRange.LIMITED).highlightClipPct)
        assertEquals(0, stats(235, YuvRange.FULL).highlightClipPct)
        assertEquals(100, stats(242, YuvRange.FULL).highlightClipPct)
        assertEquals(0, stats(16, YuvRange.LIMITED).meanLuma)
        assertEquals(16, stats(16, YuvRange.FULL).meanLuma)
        assertEquals(100, stats(0, YuvRange.FULL).shadowClipPct)
    }

    private val a = FaceLightKey(1, null, setOf(11))
    private val b = a.copy(lockedIds = setOf(22))

    @Test fun d4TenIntermittentBacklightCyclesNeverSwitchPreset() {
        val memory = FaceContrastMemory()
        var t = 0L
        val presets = buildList {
            repeat(10) {
                for (diff in listOf(-32, null, -32)) {
                    t += 100_000_000L
                    memory.observe(a, t, diff != null, diff)
                    add(FilterAdjuster.resolve(FilterSelectionMode.AI_SMART, FilterPreset.ORIGINAL, 1f, true, null,
                        LiveTelemetry(ambientLux = 5000f, meanLuma = 122, hasPerson = true,
                            subjectVsBgDiff = memory.value(a, t))).resolvedPreset)
                }
            }
        }
        assertEquals(FilterPreset.GOLDEN, presets.first())
        assertEquals(0, presets.zipWithNext().count { (old, new) -> old != new })
    }

    @Test fun d4MeasuredFlatLightAbsenceExpiryAndReselectionInvalidateOldContrast() {
        val memory = FaceContrastMemory()
        memory.observe(a, 0, true, -32)
        assertNull(memory.value(b, 1))
        assertNull(memory.value(a.copy(tapNs = 10), 1))
        assertNotNull(memory.value(a, 800_000_000))
        assertNull(memory.value(a, 800_000_001))
        memory.observe(b, 900_000_000, false, null)
        assertNull(memory.value(b, 900_000_000))
        memory.observe(b, 910_000_000, true, 0)
        assertEquals(0, memory.value(b, 910_000_000))
        memory.observe(b, 920_000_000, true, null)
        assertNull(memory.value(b, 920_000_000))
    }

    @Test fun d6PreviewAndExportVignetteUseVisibleQuadAtNinePointsWithAndWithoutCrop() {
        // Follow the varying actually consumed by each compiled shader source. Using sample UV
        // for the vignette would change the cropped left-edge multiplier from .8125 to .9325.
        fun multiplier(oes: Boolean, x: Double, y: Double, l: Double, r: Double): Double {
            val shader = FilterShader.fragmentShader(oes)
            val coord = Regex("""vec2 centered = (\w+) - vec2""").find(shader)!!.groupValues[1]
            assertTrue("texture2D(uTexture, vTexCoord)" in shader)
            assertTrue("vTexCoord = (uTexMatrix * aTexCoord).xy" in FilterShader.VERTEX_SHADER)
            val u = when (coord) {
                "vTexCoord" -> l + (r - l) * x
                "vFrameCoord" -> { assertTrue("vFrameCoord = aTexCoord.xy" in FilterShader.VERTEX_SHADER); x }
                else -> error("Unexpected vignette coordinate")
            }
            return (1.0 - 2.5 * ((u-.5)*(u-.5) + (y-.5)*(y-.5)) * .30).coerceIn(.54, 1.0)
        }
        for (x in listOf(0.0, .5, 1.0)) for (y in listOf(0.0, .5, 1.0)) {
            val edgeCount = listOf(x,y).count { it != .5 }
            val expected = listOf(1.0, .8125, .625)[edgeCount]
            val export = multiplier(false, x, y, 0.0, 1.0)
            assertEquals(expected, export, 1e-8)
            assertEquals(export, multiplier(true, x, y, .2, .8), .00099)
            assertEquals(export, multiplier(true, x, y, 0.0, 1.0), .00099)
        }
    }
}
