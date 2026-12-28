package com.lumi.camera.vision

import androidx.camera.core.ImageProxy
import com.lumi.camera.camera.*
import com.lumi.camera.guidance.*
import com.lumi.camera.shotplan.PendingRecommendationFrame
import com.lumi.camera.shotplan.RecommendationRequests
import com.lumi.camera.shotplan.SelectedSubject
import com.lumi.camera.shotplan.SubjectCandidates
import java.lang.reflect.Proxy
import java.nio.ByteBuffer
import java.util.concurrent.FutureTask
import kotlin.math.hypot
import org.junit.Assert.*
import org.junit.Test

class RecognitionFrameTest {
    private val source = Observation(0L, Pose(1.0,0.0,0.0,0.0), Lens(1.0,.85,.5,.5), null)

    // Encode the raw pixel address in three strided YUV planes. U/V are shared by each 2x2 block.
    private fun sourceImage(w: Int, h: Int): ImageProxy {
        fun plane(width: Int, height: Int, step: Int, value: (Int, Int) -> Int): ImageProxy.PlaneProxy {
            val stride = width * step + 8
            val data = ByteBuffer.allocate(stride * height)
            for (y in 0 until height) for (x in 0 until width) data.put(y * stride + x * step, value(x,y).toByte())
            val type = ImageProxy.PlaneProxy::class.java
            return Proxy.newProxyInstance(type.classLoader, arrayOf(type)) { _, method, _ ->
                when (method.name) {
                    "getBuffer" -> data
                    "getRowStride" -> stride
                    "getPixelStride" -> step
                    else -> error(method.name)
                }
            } as ImageProxy.PlaneProxy
        }
        val planes = arrayOf(plane(w, h, 1) { x,y -> (x % 128) * 2 + y % 2 },
            plane(w/2, h/2, 2) { _,y -> y % 256 },
            plane(w/2, h/2, 2) { x,y -> x / 64 + 8 * (y / 256) })
        val type = ImageProxy::class.java
        return Proxy.newProxyInstance(type.classLoader, arrayOf(type)) { _, method, _ ->
            when (method.name) {
                "getWidth" -> w
                "getHeight" -> h
                "getPlanes" -> planes
                else -> error(method.name)
            }
        } as ImageProxy
    }

    @Test fun requestAndSourceRoiMapActualYuvSamplesWithinOneSourcePixelInAllOrientations() {
        val image = sourceImage(672, 512)
        for (rotation in listOf(0,90,180,270)) for (mirror in listOf(false,true)) {
            val frame = FrameGeometry(Extent(672,512), Crop(13,97,653,385), rotation, mirror)
            val map = FrameMapping(frame, frame.referenceSize)
            val region = DetectionRegion.around(frame, FaceBox(.25,.21,.61,.64))
            for (roi in listOf(null, region)) {
                val output = SubjectPixels.readRequest(image, roi?.frame ?: frame)
                if (roi == null) {
                    assertEquals(320, maxOf(output.width, output.height))
                    assertEquals(144, minOf(output.width, output.height))
                }
                var worst = 0.0
                for (row in 0 until output.height) for (col in 0 until output.width) {
                    val u = (col + .5) / output.width
                    val v = (row + .5) / output.height
                    val color = output.at(u,v)!!
                    val luma = color ushr 16
                    val chroma = color and 255
                    val x = luma / 2 + (chroma % 8) * 128
                    val y = (color ushr 8 and 255) * 2 + luma % 2 + (chroma / 8) * 512
                    val reference = map.toReference(Point(x + .5f, y + .5f))
                    val point = FaceBox(u,v,u,v)
                    val expected = roi?.toViewport(point) ?: point
                    worst = maxOf(worst, hypot(reference.x - expected.left * frame.referenceSize.width,
                        reference.y - expected.top * frame.referenceSize.height))
                }
                assertTrue("rotation=$rotation mirror=$mirror ROI=${roi != null} worst=$worst px", worst <= .71)
            }
            assertEquals(128, SubjectPixels.read(image, frame, 128).height)
        }
    }

    @Test fun originalBitmapTapRegionMapsToExactlyThePressedFaceInEveryOrientation() {
        for (rotation in listOf(0, 90, 180, 270)) for (mirror in listOf(false, true)) {
            val frame = FrameGeometry(Extent(672, 512), Crop(13, 97, 652, 386), rotation, mirror)
            for (tap in listOf(Uv(.825, .26), Uv(.19, .72), Uv(.5, .5), Uv(.999, .002))) {
                val region = DetectionRegion.atTap(frame, tap)
                val crop = region.frame.crop
                assertTrue(crop.left >= frame.crop.left && crop.right <= frame.crop.right)
                assertTrue(crop.top >= frame.crop.top && crop.bottom <= frame.crop.bottom)
                assertEquals(frame.crop.width * .75, crop.width.toDouble(), 1.0)
                assertEquals(frame.crop.height * .75, crop.height.toDouble(), 1.0)
                // Model boxes use upright coordinates in an unmirrored bitmap cut from the sensor.
                val raw = frame.referenceToAnalysis((tap.x * frame.referenceSize.width).toFloat(),
                    (tap.y * frame.referenceSize.height).toFloat())
                val local = region.bitmapFrame
                val p = FrameMapping(local.copy(mirrored = false), local.referenceSize)
                    .toReference(Point(raw.x - crop.left, raw.y - crop.top))
                val face = local.visibleBox(p.x - 16, p.y - 18, p.x + 16, p.y + 18, requireCenter = true)!!
                val box = region.toViewport(face)
                assertTrue(tap.x in box.left..box.right && tap.y in box.top..box.bottom)
                assertEquals(maxOf(0.0, tap.x - 16.0 / frame.referenceSize.width), box.left, 1e-6)
                assertEquals(minOf(1.0, tap.y + 18.0 / frame.referenceSize.height), box.bottom, 1e-6)
            }
        }
    }

    @Test fun localVerificationRequiresAnUnambiguousFaceUnderTheFingerAndNeverClaimsATrackingId() {
        val person = TrackedFace(null, FaceBox(.77, .20, .89, .32), 14f)
        val tap = Uv(.825, .26)
        val wheel = Uv(.455, .407)
        val neighbor = person.copy(box = FaceBox(.14, .25, .22, .34))
        fun recover(point: Uv, vararg faces: TrackedFace) =
            verifyTapFace(emptyList(), point) { faces.toList() }
        assertTrue(recover(wheel, person).isEmpty())
        assertTrue(recover(tap).isEmpty())
        assertTrue(recover(tap, person, person.copy(box = FaceBox(.81, .2, .92, .36))).isEmpty())
        val original = listOf(person.copy(id = 7))
        assertSame(original, verifyTapFace(original, tap) { error("Already identified") })
        assertTrue(verifyTapFace(emptyList(), null) { error("No tap") }.isEmpty())
        val recovered = recover(tap, person.copy(id = 13), neighbor)
        assertEquals(listOf(person), recovered)
        val car = DetectedObject(FaceBox(.08, .03, .89, .98), "car", "汽车", false, .54f)
        val picked = SubjectCandidates.build(recovered.map { it.box }, emptyList(), tap,
            detectedObjects = listOf(car), trackedFaces = recovered).first()
        assertTrue(picked.userPicked && picked.person && !picked.syntheticTap)
        assertEquals(person.box, picked.associatedFace)
        assertEquals(14f, picked.headEulerAngleY)
        assertNull(picked.associatedTrackingId)
    }

    private fun image(width: Int = 120, height: Int = 160, value: (Int, Int) -> Int) =
        SubjectPixels(width, height, IntArray(width * height) { value(it % width, it / width) })

    private val segmentPainted: SegmentAt = { pixels, seed ->
        val bytes = ByteArray(pixels.width * pixels.height) { i ->
            val color = pixels.at((i % pixels.width + .5) / pixels.width, (i / pixels.width + .5) / pixels.height)
            if (color == 0xdd9988) 0 else -1
        }
        ForegroundMask.at(pixels.width, pixels.height, bytes, seed)
    }

    @Test fun thinRodInLooseBoxProducesRealOutlineWithinTwoCalls() {
        val pixels = image { x,y -> if (x in 56..58 && y in 30..128) 0xdd9988 else 0 }
        val subject = SelectedSubject.fromBox("细杆", false, FaceBox(.30,.16,.66,.84), Uv(.475,.55))
        var calls = 0
        val attempt = SubjectOutline.diagnose(source, subject, pixels, { p, seed ->
            calls++
            segmentPainted(p, seed)
        }, allowBoxFallback = true)
        assertEquals("OK", attempt.status)
        val box = attempt.outline!!.bounds
        assertTrue(box.right - box.left < .03)
        assertTrue(box.bottom - box.top > .60)
        assertEquals(1, calls)
        var intersection = 0
        var union = 0
        for (y in 0 until pixels.height) for (x in 0 until pixels.width) {
            val expected = x in 56..58 && y in 30..128
            val actual = attempt.outline.containsAtCapture(Uv((x + .5)/pixels.width, (y + .5)/pixels.height))
            if (actual && expected) intersection++
            if (actual || expected) union++
        }
        assertEquals(1.0, intersection.toDouble()/union, 0.0)
    }

    @Test fun centralProbeKeepsSeedInsideConcavityAndSharesBudgetWithLaterRefinement() {
        val pixels = image(100,100) { x,y ->
            if (x in 45..51 && y in 32..73 || x in 45..76 && y in 66..73) 0xdd9988 else 0
        }
        var calls = 0
        val segment: SegmentAt = { p, seed -> calls++; segmentPainted(p, seed) }
        val budget = RequestSegmentation()
        var measured: ForegroundMask? = null
        val candidate = SubjectCandidates.build(emptyList(), emptyList(), probe = { point ->
            budget.run(pixels, point, segment).also { measured = it }
        }).single()
        assertEquals(Uv.CENTER, candidate.seed)
        val box = candidate.box
        assertFalse(measured!!.contains(Uv((box.left + box.right)/2, (box.top + box.bottom)/2)))
        val diagnosed = SubjectOutline.diagnose(source, candidate.toSelectedSubject(), pixels, segment,
            budget = budget, measured = measured)
        assertTrue(diagnosed.outline!!.containsAtCapture(diagnosed.usedSeed!!))
        assertEquals(1, calls)
        val other = SelectedSubject.fromBox("杯子", false, FaceBox(.05,.05,.30,.30), Uv(.12,.12))
        assertNull(SubjectOutline.diagnose(source, other, pixels, segment, budget = budget).outline)
        assertEquals(2, calls)
        assertEquals(0, budget.remaining)
    }

    @Test fun aCompleteMissConsumesAtMostTwoSeedAttempts() {
        val pixels = image { _,_ -> 0 }
        val shape = SelectedSubject.fromBox("玩偶", false, FaceBox(.20,.20,.75,.75), Uv(.25,.40))
        var calls = 0
        assertNull(SubjectOutline.diagnose(source, shape, pixels, { _,_ -> calls++; null }).outline)
        assertEquals(2, calls)
    }

    private val textured = image { x,y -> ((40 + x / 2 + y / 2) shl 16) or 0x8477 }
    private val selection = SelectedSubject.fromBox("猫", false, FaceBox(.2,.25,.7,.75), Uv(.45,.5))
    private val outline = SubjectOutline.instantBox(source, selection, textured)!!
    private fun tracker() = SubjectTracker.from(outline, textured, targetCategoryZh = "猫")!!
    private fun cat(dx: Double, score: Float = .95f): DetectedObject {
        val b = outline.bounds
        return DetectedObject(b.copy(left=b.left+dx, right=b.right+dx), "cat", "猫", false, score)
    }

    @Test fun delayedBoxPreservesMotionAndPropagatesOnlyItsCaptureTimeResidual() {
        val tracker = tracker()
        val detectionFrame = source.copy(timeNs = 50_000_000L)
        val historical = tracker.track(detectionFrame, textured)
        assertTrue(historical.matched)
        val current = source.copy(timeNs = 350_000_000L)
        val moving = TrackedShift(.12, 0.0, current.lens, current.timeNs, true)
        val aligned = tracker.reconfirmWithDetections(current, listOf(cat(historical.dx)), moving, detectionFrame.timeNs)
        assertEquals(.12, aligned.dx, 1e-10)
        val corrected = tracker.reconfirmWithDetections(current, listOf(cat(historical.dx + .06)), moving, detectionFrame.timeNs)
        assertEquals(.12 + .65 * .06, corrected.dx, 1e-8)
        assertEquals(detectionFrame.timeNs, corrected.timeNs)
        assertSame(moving, tracker.reconfirmWithDetections(current.copy(timeNs=400_000_001L),
            listOf(cat(.06)), moving, detectionFrame.timeNs))
        assertSame(moving, tracker.reconfirmWithDetections(current, listOf(cat(.06)), moving, 1L))
    }

    @Test fun translatedPixelSequenceKeepsTenFramesOfMotionAfterDelayedDetection() {
        val width = 160
        fun moved(offset: Int) = image(width, 180) { x,y ->
            val local = x - offset
            if (local in 42..88 && y in 37..130) {
                val light = 65 + ((local / 5 + y / 7) % 4) * 40
                (light shl 16) or (0x38 + local % 53 shl 8) or (0x77 + y % 31)
            } else 0x228080
        }
        val initial = moved(0)
        val box = FaceBox(42.0/width, 37.0/180, 89.0/width, 131.0/180)
        val target = SelectedSubject.fromBox("猫", false, box, Uv(.40,.48))
        val track = SubjectTracker.from(SubjectOutline.instantBox(source,target,initial)!!, initial,
            targetCategoryZh = "猫")!!
        val captured = 30_000_000L
        for (i in 1..11) {
            val current = source.copy(timeNs=i * captured)
            val live = track.track(current, moved(2 * i))
            assertTrue("lost at frame $i", live.matched)
            if (i == 11) {
                assertEquals(22.0/width, live.dx, .025)
                val detection = DetectedObject(box.copy(left=box.left + 2.0/width, right=box.right + 2.0/width),
                    "cat", "猫", false, .95f)
                val fused = track.reconfirmWithDetections(current, listOf(detection), live, captured)
                assertEquals(live.dx, fused.dx, .006)
            }
        }
    }

    @Test fun crossingRejectsWeakNeighborWrongSizeAndAmbiguousRunnerUp() {
        val current = source.copy(timeNs=90_000_000L)
        val lost = TrackedShift(0.0, 0.0, current.lens, current.timeNs, false)
        val tracker = tracker()
        val decoy = cat(.02,.35f)
        val right = cat(.12)
        for (order in listOf(listOf(decoy,right), listOf(right,decoy))) {
            val accepted = tracker.reconfirmWithDetections(current, order, lost)
            assertTrue(accepted.matched)
            assertEquals(.12, accepted.dx, 1e-8)
        }
        assertSame(lost, tracker.reconfirmWithDetections(current, listOf(cat(.10),cat(-.10)), lost))
        assertFalse(tracker.reconfirmWithDetections(current, listOf(cat(.10),cat(-.10)), lost.copy(matched=true)).matched)
        assertEquals(.12, tracker.reconfirmWithDetections(current, listOf(cat(.02,.55f), right), lost).dx, 1e-8)
        assertSame(lost, tracker.reconfirmWithDetections(current, listOf(decoy), lost))
        assertSame(lost, tracker.reconfirmWithDetections(current, listOf(right.copy(box=FaceBox(.44,.49,.46,.51))), lost))
    }

    @Test fun retriedCaptureSharesTheTokensTwoCallsAndRemainingDeadline() {
        val requests = RecommendationRequests()
        val token = requests.begin(0L, timeoutNs = 400_000_000L)
        val slot = PendingRecommendationFrame()
        slot.await(token)
        var calls = 0
        repeat(3) { i ->
            val capture = (i + 1) * 30_000_000L
            val claimed = slot.forCapture(capture)!!
            assertTrue(slot.claim(claimed, capture, capture))
            claimed.segmentation.run(textured, Uv.CENTER) { _,_ -> calls++; null }
            slot.retry(claimed)
        }
        assertEquals(2, calls)
        assertEquals(50L, token.waitMs(350_000_000L, 450))
        assertEquals(0L, token.waitMs(410_000_000L, 450))
    }

    @Test fun ordinaryFramesCannotScheduleASecondInFlightRecheck() {
        val slot = SubjectTrackingSlot()
        var submissions = 0
        val inFlight = FutureTask { true }
        repeat(30) { slot.schedule(slot.current.generation) { submissions++; inFlight } }
        assertEquals(1, submissions)
        inFlight.run()
        slot.schedule(slot.current.generation) { submissions++; FutureTask { true } }
        assertEquals(2, submissions)
    }
}
