package com.lumi.camera.ui

import com.lumi.camera.camera.Crop
import com.lumi.camera.camera.Extent
import com.lumi.camera.camera.FrameGeometry
import com.lumi.camera.camera.FrameMapping
import com.lumi.camera.camera.Point
import com.lumi.camera.guidance.Uv
import com.lumi.camera.shotplan.ReferenceImageLoader
import com.lumi.camera.vision.CaptureAxes
import org.junit.Assert.*
import org.junit.Test

class Round7Wave1CaptureAxesTest {
    private val viewports = listOf(Extent(600, 800), Extent(960, 540), Extent(540, 960), Extent(450, 1000))

    @Test fun c5DirectionalTextUsesPhotoAxesAfterThePreviewHasMirroredOnce() {
        val right = "镜头向右转一点"
        val left = "镜头向左转一点"
        val up = "镜头向上抬一点"
        val down = "镜头向下压一点"
        for (size in viewports) for (front in listOf(false, true)) {
            val geometry = FrameGeometry(size, Crop(0,0,size.width,size.height), 0, front)
            val map = FrameMapping(geometry, size)
            val w = size.width.toFloat()
            val h = size.height.toFloat()
            val rightSensor = Point(.70f*w, .50f*h)
            val lowSensor = Point(.50f*w, .75f*h)
            val horizontal = if (front) listOf(left, down, right, up) else listOf(right, up, left, down)
            val vertical = listOf(down, right, up, left)
            for (turns in 0..3) for ((raw, expected) in listOf(rightSensor to horizontal[turns], lowSensor to vertical[turns])) {
                val ring = map.toPreview(raw)
                assertEquals(expected, directionalMoveCue(ring, w, h, CaptureAxes(turns)))
                val tap = map.previewToAnalysis(ring)!!
                assertEquals(raw.x, tap.x, 1f)
                assertEquals(raw.y, tap.y, 1f)
            }
        }
    }

    // Independent clockwise inverse for checking endpoints in physical display pixels.
    private fun expectedPreview(x: Double, y: Double, turns: Int, size: Extent): Point {
        val uv = when (turns) {
            0 -> x to y
            1 -> (1-y) to x
            2 -> (1-x) to (1-y)
            else -> y to (1-x)
        }
        return Point((uv.first * size.width).toFloat(), (uv.second * size.height).toFloat())
    }

    @Test fun c5BothHighlightedThirdsLandWithinOnePixelInEveryOrientationAndAspect() {
        for (size in viewports) for (front in listOf(false,true)) for (turns in 0..3) {
            val map = FrameMapping(FrameGeometry(size, Crop(0,0,size.width,size.height), 0, front), size)
            for (left in listOf(true, false)) {
                val line = thirdGuide(CaptureAxes(turns), left, size.width.toFloat(), size.height.toFloat())
                for ((point, y) in listOf(line.first to 0.0, line.second to 1.0)) {
                    val expected = expectedPreview(if (left) 1.0/3 else 2.0/3, y, turns, size)
                    assertEquals(expected.x, point.x, 1f)
                    assertEquals(expected.y, point.y, 1f)
                    assertNotNull(map.previewToAnalysis(point))
                }
            }
        }
    }

    @Test fun e4LandscapeComparisonRetainsBothMarkersAfterPortraitCrop() {
        val source = IntArray(960 * 540) { i ->
            val x = i % 960
            val y = i / 960
            when {
                x in 86..105 && y in 230..249 -> 0xff0000
                x in 854..873 && y in 300..319 -> 0x0000ff
                else -> 0
            }
        }
        val view = Extent(540,960)
        for (front in listOf(false,true)) for (turns in listOf(0, 1, 2, 3, 1)) {
            val axes = CaptureAxes(turns)
            val ratio = ReferenceImageLoader.captureRatio(view.width.toFloat()/view.height, axes)
            val crop = ReferenceImageLoader.captureCrop(960, 540, ratio)
            val liveSize = axes.geometry(FrameGeometry(view, Crop(0,0,540,960), 0, front)).referenceSize
            assertEquals(liveSize.width.toDouble() / liveSize.height, crop.width.toDouble() / crop.height, .001)
            if (!axes.sideways) {
                assertEquals(304, crop.width)
                continue
            }
            assertEquals(Crop(0, 0, 960, 540), crop)
            for (edge in listOf(384, 512)) {
                val height = edge * 540 / 960
                val scaled = IntArray(edge * height) { i ->
                    val x = crop.left + (i % edge + .5) * crop.width / edge
                    val y = crop.top + (i / edge + .5) * crop.height / height
                    source[y.toInt() * 960 + x.toInt()]
                }
                assertEquals(0xff0000, scaled[(240.0 / 540 * height).toInt()*edge + (edge*.1).toInt()])
                assertEquals(0x0000ff, scaled[(310.0 / 540 * height).toInt()*edge + (edge*.9).toInt()])
            }
        }
    }

    @Test fun e4AsymmetricReferenceMarkersReprojectWithinOneDisplayPixelAcrossAllEightCases() {
        val size = Extent(540,960)
        for (front in listOf(false,true)) for (turns in 0..3) {
            val frame = FrameGeometry(size, Crop(0,0,540,960), 0, front)
            val photo = CaptureAxes(turns).geometry(frame)
            for (p in listOf(Uv(.10,.44), Uv(.90,.57))) {
                val expected = expectedPreview(p.x,p.y,turns,size)
                val overlay = CaptureAxes(turns).previewPoint(p,size.width.toFloat(),size.height.toFloat())
                assertEquals(expected.x, overlay.x, 1f)
                assertEquals(expected.y, overlay.y, 1f)
                val sensor = photo.referenceToAnalysis((p.x * photo.referenceSize.width).toFloat(),
                    (p.y * photo.referenceSize.height).toFloat())
                val live = FrameMapping(frame,size).toPreview(sensor)
                assertEquals(live.x, overlay.x, 1f)
                assertEquals(live.y, overlay.y, 1f)
            }
        }
    }
}
