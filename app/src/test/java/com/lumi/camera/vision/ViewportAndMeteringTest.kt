package com.lumi.camera.vision

import android.view.Surface
import com.lumi.camera.camera.*
import com.lumi.camera.guidance.Uv
import com.lumi.camera.shotplan.*
import org.junit.Assert.*
import org.junit.Test

class ViewportAndMeteringTest {
    @Test fun skyNightAndPinpointHighlightsDoNotOverrideTheSelectedFace() {
        val face = FaceBox(.38,.37,.62,.65)
        fun light(background: (Double) -> Int, faceY: (Double, Double) -> Int) =
            viewportLumaStats(listOf(face), YuvRange.FULL) { x,y ->
                if (x in face.left..face.right && y in face.top..face.bottom) faceY(x,y) else background(y)
            }!!.lightGuidance!!
        val sky = light({ if (it < .30) 230 else 110 }) { x, y ->
            if (kotlin.math.abs(x-.5) < .001 && kotlin.math.abs(y-.4372) < .001) 239 else 110
        }
        assertEquals(LightPosition.EVEN, sky.position)
        assertNull(sky.photographerTip)
        val night = light({ 14 }) { _,_ -> 140 }
        assertTrue(night.ambientDark)
        assertEquals(LightPosition.FRONT, night.position)
        assertEquals(LightPosition.TOP_HARSH, light({130}) { _,y -> if (y < .49) 158 else 103 }.position)
        assertEquals(LightPosition.BACKLIT, light({208}) { _,y -> if (y < .49) 158 else 103 }.position)
        val bright = light({120}) { _,_ -> 246 }
        assertEquals(LightPosition.FACE_HIGHLIGHTS, bright.position)
        assertTrue("降曝光" in bright.photographerTip!!)
    }

    @Test fun backlitFaceAndGroupSplitHaveDifferentPhotographerActions() {
        val a = FaceBox(.21,.31,.38,.54)
        val b = FaceBox(.60,.32,.77,.55)
        fun sample(selected: List<FaceBox>, first: Int, second: Int) =
            viewportLumaStats(selected, YuvRange.FULL) { x,y -> when {
                x in a.left..a.right && y in a.top..a.bottom -> first
                x in b.left..b.right && y in b.top..b.bottom -> second
                else -> 184
            } }!!.lightGuidance!!
        assertTrue("侧移" in sample(listOf(a), 48, 192).photographerTip!!)
        assertTrue("轮廓光" in sample(listOf(a), 152, 192).photographerTip!!)
        val split = sample(listOf(a,b), 48, 192)
        assertEquals(LightPosition.MIXED_GROUP, split.position)
        assertTrue("合影" in split.photographerTip!!)
        assertNotEquals(LightPosition.MIXED_GROUP, sample(listOf(a,b), 96, 192).position)
    }

    @Test fun noLightingCarryOverWhenAMemberDisappearsTheTargetChangesOrFramesExpire() {
        val face = FaceBox(.25,.25,.75,.75)
        fun light(left: Boolean) = viewportLumaStats(listOf(face), YuvRange.FULL) { x,_ ->
            if ((x < .50) == left) 148 else 106
        }!!
        val frame = SceneFrame(1, 10L, FrameGeometry(Extent(200,200), Crop(0,0,200,200), 0), null, null, null,
            lumaStats = light(true), sampledFaces = true, meteredFaces = listOf(face), meteredMemberIds = setOf(7))
        val stabilizer = LightGuidanceStabilizer()
        fun tip(f: SceneFrame?, now: Long = 20L, ids: Set<Int> = setOf(7)) =
            stabilizer.forPortrait(f, now, f?.subjectGeneration, ids)?.photographerTip
        assertTrue("左侧光" in tip(frame)!!)
        val other = frame.copy(capturedNs = 20, lumaStats = light(false))
        assertNull(tip(other))
        assertTrue("右侧光" in tip(other.copy(subjectGeneration = 2))!!)
        assertNull(tip(other, ids = setOf(7,8)))
        assertNull(tip(other.copy(meteredMemberIds = setOf(9))))
        assertNull(tip(frame, now = 250_000_011))
        assertNull(tip(null))
    }

    @Test fun phoneHeightFollowsTheLiveLineAcrossTheChosenHeadsOnly() {
        val left = FaceBox(.23,.20,.37,.44)
        val right = FaceBox(.62,.20,.75,.44)
        val lower = FaceBox(.62,.32,.75,.56)
        fun lineAt(y: Double, vararg heads: FaceBox) = viewportLumaStats(heads.toList(), YuvRange.FULL) { _, v ->
            if (v < y) 214 else 105
        }!!
        assertEquals(HeadLine.RAISE,lineAt(.26,left).headLine)
        assertEquals(HeadLine.LOWER,lineAt(.38,left).headLine)
        assertEquals(HeadLine.CHECK,lineAt(.32,left).headLine)
        assertEquals(HeadLine.RAISE,lineAt(.26,left,right).headLine)
        assertEquals(HeadLine.CHECK,lineAt(.38,left,lower).headLine)
        assertEquals(HeadLine.CHECK,lineAt(.38,lower,left).headLine)
        assertNull(lineAt(.49,left).headLine)
        assertNull(lineAt(.26).headLine)
        assertNull(headLineFor(listOf(left)) { x,y -> if (x > .55 && y < .26) 205 else 100 })
        assertNull(headLineFor(listOf(left)) { _,y -> if (y < .26) 119 else 100 })
    }

    @Test fun squareClipsFacesAndUsesTheSamePixelsForPreviewModelAndFeet() {
        val square = FrameGeometry(Extent(1080, 1440), Crop(0, 180, 1080, 1260), 0)
        val mapping = FrameMapping(square, square.referenceSize)
        val hidden = square.visibleBox(480f, 80f, 560f, 145f)
        assertNull(square.visibleBox(480f, 20f, 560f, 211f, requireCenter = true))
        val partial = square.visibleBox(480f, 150f, 560f, 230f, requireCenter = true)
        val inside = square.visibleBox(480f, 540f, 560f, 625f)
        assertNull(hidden)
        assertEquals(0.0, partial!!.top, 0.0)
        assertEquals(1.0 / 3, inside!!.top, 1e-6)
        val candidates = SubjectCandidates.build(listOfNotNull(hidden, partial, inside), emptyList())
        assertEquals(setOf(partial, inside), candidates.mapNotNull { it.associatedFace }.toSet())
        assertNull(mapping.previewToAnalysis(Point(510f, -5f)))
        val foot = mapping.previewToAnalysis(Point(540f, 1080f * 0.92f))!!
        assertEquals(180 + 1080 * 0.92, foot.y.toDouble(), 0.001)
        assertTrue(foot.y < square.crop.bottom)
        assertEquals(1080, square.referenceSize.height)
    }

    @Test fun physicalLandscapeDetectionReturnsToTheSamePreviewFaceForEitherLens() {
        for (front in listOf(false, true)) {
            val frame = FrameGeometry(Extent(1080, 1440), Crop(0, 180, 1080, 1260), 0, front)
            val upright = frame.visibleBox(160f, 400f, 320f, 560f)
            assertEquals(upright, frame.visibleBox(880f, 160f, 1040f, 320f, detectorRotation = 90))
            assertEquals(upright, frame.visibleBox(400f, 760f, 560f, 920f, detectorRotation = 270))
        }
    }

    @Test fun edgeFacesAreMappedOnceAndFullUsesActualJpegDimensions() {
        val portrait = ShotViewport.fromOutput(Surface.ROTATION_0, 3840, 2160, 90)
        assertEquals(9f / 16, portrait.imageAspect, 0f)
        for (x in listOf(0.0, 0.05, 0.20, 0.95)) for (y in listOf(0.0, 0.95)) {
            val face = FaceBox(x, y, x + 0.05, y + 0.05)
            assertEquals(face, portrait.map(face))
        }
        val full = ShotViewport.fromOutput(Surface.ROTATION_90, 2340, 1080, 0)
        assertEquals(2340f / 1080, full.imageAspect, 0f)
        assertEquals(FaceBox(0.25, 0.4, 0.75, 0.8), full.map(FaceBox(0.20, 0.25, 0.60, 0.75)))
        assertNull(full.map(FaceBox(-0.3, 0.2, -0.1, 0.35)))
    }

    @Test fun smallTappedFaceMetersAgainstItsNeighborsAndKeepsItsId() {
        val small = FaceBox(0.46, 0.30, 0.54, 0.38)
        val big = FaceBox(0.68, 0.25, 0.98, 0.60)
        val faces = listOf(TrackedFace(9, big), TrackedFace(7, small))
        val tap = TapMetering(Uv(0.5, 0.34), 10L)
        assertEquals(7, tap.match(20L, faces)?.id)
        assertNull(tap.match(500_000_010L, faces))
        assertNull(tap.copy(id = 7).match(20L, faces.take(1)))
        val contrast = faceContrast(small) { x, y -> if (x in small.left..small.right && y in small.top..small.bottom) 50 else 200 }
        assertEquals(-150, contrast)
        assertEquals(LightPosition.BACKLIT, LightFinder.analyze(LightSample(190, 190, 190, 190, 190,
            subjectVsBgDiff = contrast, hasFace = true)).position)
    }

    @Test fun onlyStrongWideBackgroundEdgeThroughHeadProducesHeightCue() {
        val face = FaceBox(0.46, 0.30, 0.54, 0.38)
        assertTrue(horizonCrossesHead(face) { _, y -> if (y < 0.34) 200 else 100 })
        assertFalse(horizonCrossesHead(face) { _, y -> if (y < 0.34) 125 else 100 })
        assertFalse(horizonCrossesHead(face) { x, y -> if (x < 0.3 && y < 0.34) 200 else 100 })
        assertFalse(horizonCrossesHead(face) { _, y -> if (y < 0.6) 200 else 100 })
        assertTrue(horizonCrossesHead(face, sideways = true) { x, _ -> if (x < 0.50) 200 else 100 })
    }
}
