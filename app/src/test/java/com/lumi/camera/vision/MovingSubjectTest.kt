package com.lumi.camera.vision

import com.lumi.camera.guidance.Lens
import com.lumi.camera.guidance.Observation
import com.lumi.camera.guidance.Pose
import com.lumi.camera.guidance.RotationGuidance
import com.lumi.camera.guidance.SubjectPosition
import com.lumi.camera.guidance.Uv
import com.lumi.camera.shotplan.SelectedSubject
import org.junit.Assert.*
import org.junit.Test
import kotlin.math.abs

class MovingSubjectTest {
    private val source = Observation(0, Pose(1.0, 0.0, 0.0, 0.0), Lens(1.1, .85, .5, .5), null)
    private val width = 96
    private val height = 128
    private val origin = 18
    private fun frame(index: Int) = source.copy(timeNs = index * 40_000_000L)
    private fun box(x: Int) = FaceBox((x - 8.0) / width, .25, (x + 8.0) / width, .75)

    // The moving figure is narrower than the detector box. Static shelves, bright
    // lettering and a second figure all supply plausible background features.
    private fun scene(x: Int?, other: Int? = null, flash: Int = 0) = SubjectPixels(width, height,
        IntArray(width * height) { index ->
            val col = index % width
            val row = index / width
            fun figure(at: Int?) = at != null && row in 32..95 &&
                abs(col - at) <= when (row) { in 32..43 -> 3; in 44..72 -> 6; else -> 4 }
            val color = when {
                figure(other) -> if (row < 44) 0xb97596 else 0x52ba64
                figure(x) -> when {
                    row < 44 -> 0xb97596
                    row < 73 -> if (col < x!!) 0x5851be else 0x8847c8
                    else -> 0x33558f
                }
                row % 13 < 3 || col % 9 == 0 -> 0xd28570
                (col / 4 + row / 6) % 2 == 0 -> 0x476297
                else -> 0xa79462
            }
            color + (flash shl 16)
        })

    private fun tracker(person: Boolean = true): SubjectTracker {
        val pixels = scene(origin)
        val selected = SelectedSubject.fromBox(if (person) "人物" else "玩偶", person, box(origin),
            Uv(origin.toDouble() / width, .5))
        return SubjectTracker.from(SubjectOutline.instantBox(source, selected, pixels)!!, pixels, person)!!
    }

    @Test fun walksAcrossBusyShelvesWithoutStickingToTheInitialBackground() {
        val track = tracker()
        for (i in 1..30) {
            val shift = track.track(frame(i), scene(origin + 2*i, flash = if (i in 8..14) 14 else 0))
            assertTrue("lost at $i: $shift", shift.matched && shift.templateConsistent)
            assertEquals("center at $i", 2.0*i / width, shift.dx, .035)
            assertEquals("height at $i", 0.0, shift.dy, .035)
        }
    }

    @Test fun aLookalikeEnteringAtTheOldLocationCannotStealAConsistentlyMovingObject() {
        val original = scene(origin)
        for (flash in listOf(0, 12)) {
            val moving = List(61) { scene(origin + it, flash = flash) }
            val pair = moving.map { live ->
                SubjectPixels(width, height, IntArray(width * height) { index ->
                    val col = index % width
                    val layer = if (col < origin + 8) original else live
                    layer.pixel(col, index / width)
                })
            }
            for (person in listOf(false, true)) for (step in 1..8) {
                for (entry in listOf(16, 18, 20, 22, 24, 26, 30, 36)) {
                    val track = tracker(person)
                    for (i in 1..60 / step) {
                        val dx = i * step
                        val label = "person=$person light=$flash step=$step duplicate=$entry frame=$i"
                        val found = track.track(frame(i), if (dx < entry) moving[dx] else pair[dx])
                        assertTrue(label, found.matched)
                        assertEquals(label, dx.toDouble() / width, found.dx, if (step <= 2) .04 else .046)
                    }
                }
            }
        }
    }

    @Test fun aSuddenStopAndReversalOverrideMotionAndExitLeavesNoPredictedLock() {
        val track = tracker()
        val path = listOf(4, 8, 12, 16, 20, 24, 24, 24, 20, 16, 12, 8, 4, 0, -4)
        path.forEachIndexed { i, dx ->
            val shift = track.track(frame(i + 1), scene(origin + dx))
            assertTrue("lost at $i", shift.matched)
            assertEquals("drifted at $i", dx.toDouble() / width, shift.dx, .04)
        }
        val blank = SubjectPixels(width, height, IntArray(width * height) { 0x808080 })
        for (i in path.size + 1..path.size + 6) {
            assertFalse(track.track(frame(i), blank).matched)
        }
    }

    @Test fun aCrossingFigureCannotTakeOverTheMovingLock() {
        val track = tracker()
        for (i in 1..30) {
            val x = origin + 2*i
            val other = 78 - 2*i
            val shift = track.track(frame(i), scene(x, other))
            if (abs(x - other) <= 12) {
                if (shift.matched && shift.templateConsistent) {
                    assertEquals("occlusion at $i", 2.0*i / width, shift.dx, .05)
                }
            } else {
                assertTrue("lost at $i: $shift", shift.matched && shift.templateConsistent)
                assertEquals("recovery at $i", 2.0*i / width, shift.dx, .04)
            }
        }
    }

    @Test fun theSameShelvesCannotStandInForTheSubjectAfterAnExit() {
        val track = tracker()
        for (i in 1..6) track.track(frame(i), scene(origin + 2*i))
        for (i in 7..30) {
            val shift = track.track(frame(i), scene(null, other = origin + 12))
            assertFalse("false match at $i: $shift", shift.matched && shift.templateConsistent)
        }
    }

    @Test fun aNewDetectionAtTheOldPositionCannotConfirmDifferentClothing() {
        val track = tracker()
        val current = frame(1)
        val crossing = scene(null, other = origin)
        val estimate = track.track(current, crossing)
        val neighbor = DetectedObject(box(origin), "person", "人物", true, .98f)
        val result = track.reconfirmWithDetections(current, listOf(neighbor), estimate, detectedPixels = crossing)
        assertFalse("a category match alone is unsafe: $result", result.matched && result.templateConsistent)
        val back = track.track(frame(2), scene(origin + 3))
        assertTrue(back.matched && back.templateConsistent)
    }

    @Test fun aStrongerNeighborDetectionCannotPullAwayAValidMovingTemplate() {
        val track = tracker()
        val current = frame(1)
        val image = scene(origin + 2, other = origin + 17)
        val estimate = track.track(current, image)
        assertTrue(estimate.matched && estimate.templateConsistent)
        val neighbor = DetectedObject(box(origin + 17), "person", "人物", true, .99f)
        val result = track.reconfirmWithDetections(current, listOf(neighbor), estimate, detectedPixels = image)
        assertEquals(estimate.dx, result.dx, .001)
        assertTrue(result.matched)
    }

    @Test fun aWeakDetectionOnTheDancerCanVetoButNeverConfirmAJumpToTheNextDancer() {
        val pixels = SubjectPixels(width, height, IntArray(width * height) { 0x786396 })
        val box = FaceBox(.145, .21, .905, .77)
        val selected = SelectedSubject.fromBox("人物", true, box, box.center)
        val lead = DetectedObject(FaceBox(.12, .25, .76, .74), "person", "人物", true, .42f)
        val right = lead.copy(box = FaceBox(.55, .28, .93, .73), score = .61f)
        val left = lead.copy(box = FaceBox(.00, .28, .30, .73), score = .65f)
        val outline = SubjectOutline.instantBox(source, selected, pixels)!!
        fun check(vararg bodies: DetectedObject): TrackedShift {
            val tracker = SubjectTracker.forGuidance(outline, pixels, true, "人物")
            val estimate = tracker.track(frame(1), pixels)
            return tracker.reconfirmWithDetections(frame(1), bodies.toList(), estimate, detectedPixels = pixels)
        }
        assertFalse(check(lead).matched)
        for (result in listOf(check(left, right, lead), check(lead, right, left))) {
            assertFalse(result.matched)
            assertEquals(.0, result.dx, .001)
            assertFalse(result.confirmed)
        }
        val alone = check(left, right)
        assertTrue(alone.matched && alone.displayOnly)
        assertEquals(right.box.center.x, outline.bounds.center.x + alone.dx, .001)
        val selectedLead = check(right, lead.copy(score = .88f))
        assertEquals(lead.box.center.x, outline.bounds.center.x + selectedLead.dx, .001)
    }

    @Test fun facesAtDetectionTimePreventJumpingToAdjacentBodiesWhileTheLeadIsStillVisible() {
        val pixels = SubjectPixels(width, height, IntArray(width * height) { 0x786396 })
        val box = FaceBox(.07, .23, .79, .79)
        val selected = SelectedSubject.fromBox("人物", true, box, box.center)
        val outline = SubjectOutline.instantBox(source, selected, pixels)!!
        val face = TrackedFace(3, FaceBox(.32, .26, .54, .44))
        val lead = face.copy(id = 16, box = FaceBox(.35, .26, .57, .44))
        val left = TrackedFace(12, FaceBox(.11, .33, .24, .43))
        val right = TrackedFace(23, FaceBox(.77, .33, .89, .42))
        val leftBody = DetectedObject(FaceBox(.02, .26, .36, .73), "person", "人物", true, .52f)
        val rightBody = leftBody.copy(box = FaceBox(.50, .25, .95, .71), score = .63f)
        fun update(faces: List<TrackedFace>, bodies: List<DetectedObject>): TrackedShift {
            val t = SubjectTracker.forGuidance(outline, pixels, true, "人物", face)
            t.track(frame(1), pixels)
            val estimate = t.track(frame(3), pixels)
            return t.reconfirmWithDetections(frame(3), bodies, estimate, frame(1).timeNs, pixels, faces)
        }
        val all = listOf(left, lead, right)
        val sides = listOf(leftBody, rightBody)
        assertTrue(update(emptyList(), sides).matched)
        assertFalse(update(all, sides).matched)
        val restored = update(all, sides + leftBody.copy(box = box, score = .64f))
        assertTrue(restored.matched && restored.displayOnly)
        assertEquals(box.center.x, outline.bounds.center.x + restored.dx, .001)
        assertEquals(frame(1).timeNs, restored.timeNs)
    }

    @Test fun aTurnCanRestoreTheGuideWithoutConfirmingTheShutterOrSwitchingPlans() {
        val track = tracker()
        val current = frame(1)
        val image = scene(origin + 4, flash = 14)
        val detection = DetectedObject(box(origin + 4), "person", "人物", true, .96f)
        val lost = TrackedShift(0.0, 0.0, current.lens, current.timeNs, matched = false)
        assertFalse(track.reconfirmWithDetections(current, listOf(detection), lost).matched)
        val restored = track.reconfirmWithDetections(current, listOf(detection), lost, detectedPixels = image)
        assertTrue(restored.matched)
        assertEquals(4.0 / width, restored.dx, .001)
        assertFalse(restored.confirmed)
        assertFalse(restored.faceConfirmed)
        assertNull(reanchorShift(1, 1, track.outline, track.outline, current, restored, current.timeNs))
        assertTrue(track.track(frame(2), scene(origin + 6)).confirmed)
    }

    @Test fun aLateDetectionUsesTheColoursAtCaptureAndOnlyCorrectsTheScaleResidual() {
        val track = tracker()
        val captured = frame(1)
        val texture = scene(origin)
        val image = SubjectPixels(width, height, IntArray(width * height) { i ->
            val x = origin + (i % width - origin) / 1.4
            val y = height * .5 + (i / width - height * .5) / 1.4
            texture.at(x / width, y / height)!!
        })
        val larger = FaceBox((origin - 11.2) / width, .15, (origin + 11.2) / width, .85)
        val detection = DetectedObject(larger, "person", "人物", true, .93f)
        val historical = track.track(captured, texture)
        val moving = historical.copy(dx = .12, timeNs = frame(4).timeNs, scale = 1.05)
        val corrected = track.reconfirmWithDetections(frame(4), listOf(detection), moving, captured.timeNs, image)
        assertEquals(.12, corrected.dx, .001)
        assertEquals(1.05 + .65 * .4, corrected.scale, .001)
        assertEquals(captured.timeNs, corrected.timeNs)
        assertSame(moving, track.reconfirmWithDetections(frame(4), listOf(detection), moving,
            captured.timeNs, scene(null, other = origin)))
    }

    @Test fun consecutiveDelayedBodiesApplyTheSameDisplacementAndScaleOnlyOnce() {
        val plain = SubjectPixels(width, height, IntArray(width * height) { 0x786396 })
        val selected = SelectedSubject.fromBox("人物", true, box(origin), Uv(origin.toDouble() / width, .5))
        // Blur removes a garment's texture but leaves its overall colour.
        val textured = SubjectPixels(width, height, IntArray(width * height) { index ->
            if ((index % width / 4 + index / width / 6) % 2 == 0) 0x566396 else 0x9a6396
        })
        fun detect(x: Int, scale: Double): DetectedObject {
            val b = FaceBox((x - 8 * scale) / width, .5 - .25 * scale,
                (x + 8 * scale) / width, .5 + .25 * scale)
            return DetectedObject(b, "person", "人物", true, .9f)
        }
        for (initial in listOf(textured, plain)) {
            val outline = SubjectOutline.instantBox(source, selected, initial)!!
            val track = SubjectTracker.forGuidance(outline, initial, true, "人物")
            assertEquals(initial === plain, track.needsDetection)
            track.track(frame(1), plain)
            // Frame N is already in flight when we receive the result from N-1.
            for (i in 2..6) {
                val x = origin + if (i < 4) 8 else 10
                val scale = if (i < 4) .8 else .75
                val estimate = track.track(frame(i), plain)
                val previous = frame(i - 1).timeNs
                val actual = track.reconfirmWithDetections(frame(i), listOf(detect(x, scale)), estimate, previous, plain)
                assertEquals("frame $i", (x - origin).toDouble() / width, actual.dx, .001)
                assertEquals("frame $i", scale, actual.scale, .001)
                assertEquals(previous, actual.timeNs)
                assertEquals(track.needsDetection && i > 2, actual.confirmed)
                assertFalse(actual.faceConfirmed)
            }
        }
    }

    @Test fun oneUnconfirmedJumpIsNeverShutterEvidence() {
        val track = tracker()
        val previous = track.track(frame(1), scene(origin))
        val jump = track.track(frame(2), scene(origin + 18))
        assertEquals(previous.dx, jump.dx, .001)
        assertFalse(jump.confirmed)
    }

    @Test fun aTexturelessPortraitNeedsTwoIndependentRecentClothingChecks() {
        val plain = SubjectPixels(width, height, IntArray(width * height) { 0x786396 })
        val selected = SelectedSubject.fromBox("人物", true, box(origin), Uv(origin.toDouble() / width, .5))
        val outline = SubjectOutline.instantBox(source, selected, plain)!!
        val track = SubjectTracker.forGuidance(outline, plain, true, "人物")
        assertTrue(track.needsDetection)
        val body = DetectedObject(box(origin), "person", "人物", true, .9f)
        fun detect(i: Int): TrackedShift {
            val current = frame(i)
            return track.reconfirmWithDetections(current, listOf(body), track.track(current, plain), detectedPixels = plain)
        }
        assertFalse(detect(1).confirmed)
        assertFalse(track.track(frame(2), plain).confirmed)
        assertFalse(detect(1).confirmed)
        assertTrue(detect(5).confirmed)
        track.seed(TrackedShift(.0, .0, source.lens, frame(11).timeNs, matched = true, displayOnly = true))
        assertFalse(detect(12).confirmed)
        assertTrue(detect(13).confirmed)
    }

    @Test fun aRenumberedFaceMayMoveOnlyTheOverlayDuringContinuousVisibility() {
        val track = tracker()
        val face = FaceBox((origin - 3.0) / width, .25, (origin + 3.0) / width, .34)
        val anchor = SubjectPosition(7, face.center, face.right - face.left)
        val direct = TrackedShift(0.0, 0.0, source.lens, frame(1).timeNs, matched = true, faceConfirmed = true)
        val original = TrackedFace(7, face)
        val fresh = TrackedFace(8, face)
        fun follow(i: Int, faces: List<TrackedFace>, image: SubjectPixels = scene(origin), shift: TrackedShift? = null) =
            track.followFace(frame(i), image, anchor, faces, shift)
        assertNull(follow(1, listOf(fresh)))
        assertSame(direct, follow(1, listOf(original), shift = direct))
        assertNull(follow(2, emptyList()))
        assertNull(follow(3, listOf(fresh, fresh.copy(id = 9))))
        assertNull(follow(4, listOf(fresh), scene(null, other = origin)))
        assertNull(follow(5, listOf(fresh.copy(box = face.copy(left = .7, right = .8)))))
        assertNull(follow(6, listOf(original)))
        for (i in 7..21) {
            val dx = (i - 6).toDouble() / width
            val live = fresh.copy(box = face.copy(left = face.left + dx, right = face.right + dx))
            val shift = follow(i, listOf(live), scene(origin + i - 6))!!
            assertTrue(shift.matched)
            assertFalse(shift.confirmed || shift.faceConfirmed)
            assertEquals(dx, shift.dx, .001)
        }
        assertNull(follow(40, listOf(fresh)))
        assertNull(follow(41, listOf(original), shift = direct))
        val back = direct.copy(timeNs = frame(42).timeNs)
        assertSame(back, follow(42, listOf(original), shift = back))
    }

    @Test fun thePressedFaceWithoutAnIdCanCrossTheFrameOnlyOnLiveVisualEvidence() {
        val image = scene(origin)
        val subject = SelectedSubject.fromBox("人物", true, box(origin), box(origin).center)
        val outline = SubjectOutline.instantBox(source, subject, image)!!
        val tracker = SubjectTracker.forGuidance(outline, image, true, "人物")
        fun head(x: Int) = FaceBox((x - 4.0) / width, .25, (x + 4.0) / width, .34)
        val start = head(origin)
        val anchor = SubjectPosition(-1, start.center, start.right - start.left)
        var checks = 0
        for (i in 1..18) {
            val x = origin + 2 * i
            val live = if (i >= 6) listOf(TrackedFace(11, head(x))) else emptyList()
            val shift = tracker.followTapFace(frame(i * 3), scene(x), anchor, live) {
                checks++
                listOf(head(x))
            }
            assertTrue("step $i", shift.matched && shift.displayOnly)
            assertFalse(shift.confirmed || shift.faceConfirmed)
            assertEquals(head(x), shift.displayFace)
            assertEquals((x - origin).toDouble() / width, shift.dx, .001)
        }
        assertEquals(5, checks)
        val hidden = tracker.followTapFace(frame(57), scene(origin + 38), anchor, emptyList()) { emptyList() }
        assertFalse(hidden.matched)
        val stranger = tracker.followTapFace(frame(58), scene(origin + 40),
            anchor, listOf(TrackedFace(11, head(origin + 40)), TrackedFace(12, head(origin + 41)))) {
            error("Two possible identities")
        }
        assertFalse(stranger.matched)
        val gone = tracker.followTapFace(frame(74), scene(origin + 40),
            anchor, listOf(TrackedFace(11, head(origin + 40)))) { error("Expired") }
        assertFalse(gone.matched)
    }

    @Test fun aPatchOnTheBackgroundOrASimilarFaceAboveADifferentShirtCannotRestoreATappedFace() {
        val image = scene(origin)
        val subject = SelectedSubject.fromBox("人物", true, box(origin), box(origin).center)
        val outline = SubjectOutline.instantBox(source, subject, image)!!
        val tracker = SubjectTracker.forGuidance(outline, image, true, "人物")
        val face = FaceBox((origin - 4.0) / width, .25, (origin + 4.0) / width, .34)
        val anchor = SubjectPosition(-1, face.center, face.right - face.left)
        assertFalse(tracker.followTapFace(frame(3), scene(null, origin), anchor,
            listOf(TrackedFace(10, face))) { emptyList() }.matched)
        val distant = FaceBox(.6, .24, .69, .34)
        assertFalse(tracker.followTapFace(frame(6), image, anchor, emptyList()) { listOf(distant) }.matched)
        assertFalse(tracker.followTapFace(frame(7), image, anchor, emptyList()) { error("Throttled") }.matched)
        assertFalse(tracker.followTapFace(frame(8).copy(lens = source.lens.copy(front = true)),
            image, anchor, emptyList()) { error("Different lens") }.matched)
    }

    @Test fun onlyRepeatedTravelKeepsTheSearchAliveDuringATurnAndNoneOfItDrawsAPrediction() {
        fun photo(x: Int) = SubjectPixels(width, height, IntArray(width * height) { i ->
            val u = i % width - x
            val v = i / width
            if (abs(u) <= 7 && v in 31..90) {
                if (Math.floorMod(3 * u + v, 7) < 3) 0xc958ae else 0x6271ba
            } else 0x376e6f
        })
        val start = 58
        val image = photo(start)
        val subject = SelectedSubject.fromBox("人物", true, box(start), box(start).center)
        val outline = SubjectOutline.instantBox(source, subject, image)!!
        fun head(x: Int) = FaceBox((x - 5.0) / width, .26, (x + 5.0) / width, .35)
        val anchor = SubjectPosition(-1, head(start).center, 10.0 / width)
        fun turning(speed: Int, age: Int, interrupted: Boolean = false): TrackedShift {
            val tracker = SubjectTracker.forGuidance(outline, image, true, "人物")
            for (i in 0..4) {
                val drift = tracker.followTapFace(frame(i * 3 + 1), photo(start - i * speed), anchor, emptyList()) { emptyList() }
                assertFalse(drift.matched)
            }
            if (interrupted) {
                // After a missed frame, a second moving texture at the old position must
                // not cancel the earlier direction before the real face reappears.
                assertFalse(tracker.followTapFace(frame(20), photo(start - 4 * speed), anchor, emptyList()) { emptyList() }.matched)
            }
            val at = start - (if (interrupted) 8 else 7) * speed
            return tracker.followTapFace(frame(age), photo(at), anchor, listOf(TrackedFace(5, head(at)))) { emptyList() }
        }
        val found = turning(2, 22)
        assertTrue(found.matched && found.displayOnly && !found.confirmed)
        assertTrue(turning(2, 24, interrupted = true).matched)
        assertFalse(turning(0, 22).matched)
        assertFalse(turning(2, 32).matched)
    }

    @Test fun firstFrameAfterAnAnalysisGapRechecksThePersonEvenIfThePreviousTemplateMatched() {
        val track = tracker()
        val at = frame(1)
        assertTrue(track.track(at, scene(origin)).confirmed)
        val deadline = at.timeNs + RotationGuidance.FRESH_NS
        assertFalse(track.needsPortraitRecheck(deadline))
        assertTrue(track.needsPortraitRecheck(deadline + 1))
        assertFalse(tracker(person = false).needsPortraitRecheck(deadline + 1))
        assertTrue(track.track(frame(9), scene(origin)).confirmed)
        assertFalse(track.needsPortraitRecheck(frame(10).timeNs))
    }

    @Test fun aBodyFromBeforeAnAnalysisGapCannotExpireANewlyConfirmedPortrait() {
        val track = tracker()
        val before = frame(1)
        val now = frame(9)
        assertTrue(now.timeNs - before.timeNs in (RotationGuidance.FRESH_NS + 1)..SubjectTracker.RECHECK_WINDOW_NS)
        track.track(before, scene(origin))
        val fresh = track.track(now, scene(origin))
        assertTrue(fresh.confirmed)
        val body = DetectedObject(box(origin + 5), "person", "人物", true, .96f)
        val corrected = track.reconfirmWithDetections(now, listOf(body), fresh, before.timeNs, scene(origin + 5))
        assertSame(fresh, corrected)
        assertFalse(track.needsPortraitRecheck(frame(10).timeNs))
    }

    private inner class OutfitScene {
        fun lighting(u: Int) = SubjectPixels(width, height, IntArray(width * height) { 0x600080 + (u shl 8) })
        val base = lighting(100)
        val selected = SelectedSubject.fromBox("人物", true, box(origin), box(origin).center)
        val tracker = SubjectTracker.forGuidance(
            SubjectOutline.instantBox(source, selected, base)!!, base, true, "人物")
        val face = FaceBox((origin - 3.0) / width, .25, (origin + 3.0) / width, .34)
        val anchor = SubjectPosition(7, face.center, face.right - face.left)
        val original = TrackedFace(7, face)
        val next = TrackedFace(9, face)
        fun observe(i: Int, u: Int, faces: List<TrackedFace> = listOf(next), proof: TrackedShift? = null) =
            tracker.followFace(frame(i), lighting(u), anchor, faces, proof)
        val confirmed = TrackedShift(.0, .0, source.lens, frame(1).timeNs, matched = true,
            faceConfirmed = true, directSubjectCenter = box(origin).center)
    }

    @Test fun theInitialSelectedFaceCanBridgeARenumberingBeforeTheFirstLiveMatch() = with(OutfitScene()) {
        val outline = SubjectOutline.instantBox(source, selected, base)!!
        fun follow(first: TrackedFace?, delay: Int, colour: Int = 100, faces: List<TrackedFace> = listOf(next)) =
            SubjectTracker.forGuidance(outline, base, true, "人物", first)
                .followFace(frame(delay), lighting(colour), anchor, faces, null)

        val initial = requireNotNull(follow(original, 14))
        assertTrue(initial.matched && initial.displayOnly)
        assertFalse(initial.confirmed || initial.faceConfirmed)
        assertNull(follow(original, 17))
        assertNull(follow(null, 4))
        assertNull(follow(original.copy(id = null), 4))
        assertNull(follow(original, 4, colour = 155))
        assertNull(follow(original, 4, faces = listOf(next, next.copy(id = 10))))
        assertNull(follow(original.copy(box = FaceBox(.6, .25, .7, .34)), 4))
    }

    @Test fun aFaceReturningAfterADroppedFrameMustAgreeWithPriorTravelAndBothOutfits() = with(OutfitScene()) {
        fun at(x: Double) = original.copy(box = face.copy(left = face.left + x, right = face.right + x))
        observe(1, 100, listOf(original), confirmed)
        val moved = confirmed.copy(timeNs = frame(2).timeNs, dx = .008,
            directSubjectCenter = Uv(box(origin).center.x + .008, .5))
        observe(2, 100, listOf(at(.008)), moved)
        val ahead = at(.048).copy(id = 12)
        assertNull(observe(7, 100, listOf(at(-.032).copy(id = 13))))
        assertNull(observe(7, 100, listOf(ahead, at(.007).copy(id = 13))))
        assertNull(observe(7, 145, listOf(ahead)))
        assertNull(observe(7, 100, listOf(ahead.copy(box = ahead.box.copy(right = ahead.box.right + .023)))))
        val bridge = requireNotNull(observe(7, 100, listOf(ahead)))
        assertEquals(.048, bridge.dx, .001)
        assertTrue(bridge.displayOnly && !bridge.confirmed)
    }

    @Test fun aBriefProfileCannotSetTheWidthForTheNextFrontalFace() = with(OutfitScene()) {
        val frontal = original.copy(headEulerAngleY = 5f)
        val side = original.copy(box = face.copy(left = face.left + .014, right = face.right - .014),
            headEulerAngleY = 31f)
        val turned = next.copy(box = face.copy(left = face.left + .024, right = face.right + .024),
            headEulerAngleY = -4f)
        assertSame(confirmed, observe(1, 100, listOf(frontal), confirmed))
        val sideProof = confirmed.copy(timeNs = frame(5).timeNs, scale = .78)
        assertSame(sideProof, observe(5, 100, listOf(side), sideProof))
        assertNull(observe(6, 100, listOf(turned, turned.copy(id = 10))))
        assertNull(observe(7, 150, listOf(turned)))
        assertNull(observe(8, 100, listOf(turned.copy(headEulerAngleY = 42f))))
        val provisional = requireNotNull(observe(9, 100, listOf(turned)))
        assertEquals(.024, provisional.dx, .001)
        assertTrue(provisional.matched && provisional.displayOnly)
        assertFalse(provisional.confirmed || provisional.faceConfirmed)
    }

    @Test fun aLongProfileCannotReuseAnExpiredFaceWidth() = with(OutfitScene()) {
        observe(1, 100, listOf(original.copy(headEulerAngleY = 0f)), confirmed)
        val side = original.copy(box = face.copy(left = face.left + .014, right = face.right - .014),
            headEulerAngleY = 31f)
        observe(17, 100, listOf(side), confirmed.copy(timeNs = frame(17).timeNs))
        assertNull(observe(18, 100, listOf(next.copy(headEulerAngleY = 2f))))
    }

    @Test fun recentOutfitCanBridgeOneShortOcclusionWithoutTrainingOnProvisionalFrames() = with(OutfitScene()) {
        assertSame(confirmed, observe(1, 126, listOf(original), confirmed))
        assertNull(observe(2, 131, listOf(next, next.copy(id = 10))))
        assertNull(observe(3, 157))
        assertNull(observe(4, 75))
        assertNull(observe(5, 131, emptyList()))
        for (i in 6..17) {
            val shift = observe(i, 131)!!
            assertTrue(shift.displayOnly && shift.matched)
            assertFalse(shift.faceConfirmed || shift.confirmed)
        }
        assertNull(observe(18, 131))
        assertNull(observe(19, 138))
        assertTrue(observe(20, 100)!!.displayOnly)
        val returned = confirmed.copy(timeNs = frame(21).timeNs)
        assertSame(returned, observe(21, 100, listOf(original), returned))
        assertNull(observe(22, 131))
    }

    @Test fun aContinuingIdCanUseRecentClothingWhereANewNumberNeedsBothObservations() = with(OutfitScene()) {
        observe(1, 114, listOf(original), confirmed)
        assertNull(observe(2, 131))
        assertTrue(observe(3, 103)!!.displayOnly)
        assertTrue(observe(4, 131)!!.displayOnly)
        assertNull(observe(5, 131, listOf(next.copy(id = 11))))
        assertNull(observe(6, 135))
        assertNull(observe(7, 75))
    }

    @Test fun aBackFacingSubjectMayBorrowMotionFromOneNewlyVisibleFace() {
        val track = tracker()
        val seen = TrackedShift(0.0, 0.0, source.lens, frame(1).timeNs, matched = true)
        val lost = seen.copy(matched = false)
        fun face(x: Int, id: Int = 3) = TrackedFace(id, FaceBox((x - 4.0) / width, .25, (x + 4.0) / width, .34))
        val first = listOf(face(origin))
        assertSame(lost, track.followBody(frame(1), scene(origin), first, lost))
        assertSame(seen, track.followBody(frame(1), scene(origin), first + face(origin + 1, 5), seen))
        assertSame(lost, track.followBody(frame(2), scene(origin), first, lost))
        assertSame(seen, track.followBody(frame(2), scene(origin), first, seen))
        assertSame(lost, track.followBody(frame(3), scene(origin), listOf(face(origin, 5)), lost))
        for (i in 3..20) {
            val x = origin + 2 * (i - 2)
            val shifted = track.followBody(frame(i), scene(x), listOf(face(x)), lost)
            assertTrue(shifted.matched)
            assertFalse(shifted.confirmed || shifted.faceConfirmed)
            assertEquals((x - origin).toDouble() / width, shifted.dx, .001)
        }
        val last = listOf(face(origin + 36))
        assertSame(lost, track.followBody(frame(21), scene(null), emptyList(), lost))
        assertSame(lost, track.followBody(frame(40), scene(origin + 36), last, lost))
    }
}
