package com.lumi.camera.vision

import com.lumi.camera.guidance.Lens
import com.lumi.camera.guidance.Observation
import com.lumi.camera.guidance.Pose
import com.lumi.camera.shotplan.SelectedSubject
import kotlin.math.cos
import kotlin.math.sin
import org.junit.Assert.*
import org.junit.Test

class SubjectReconfirmationTest {
    private val lens = Lens(1.1, 0.85, 0.5, 0.5)
    private val identity = Pose(1.0, 0.0, 0.0, 0.0)
    private val source = Observation(0L, identity, lens, null)
    private val pixels = SubjectPixels(120, 160, IntArray(120 * 160) { ((40 + (it % 120) / 2 + (it / 120) / 2) shl 16) or 0x8477 })
    private val person = SelectedSubject.parse(mapOf("name" to "人物", "kind" to "person",
        "box" to listOf(200, 250, 700, 750), "point" to listOf(450, 500)))!!
    private val outline = SubjectOutline.instantBox(source, person, pixels)!!
    private val detection = DetectedObject(outline.bounds, "person", "人物", true, 0.9f)

    @Test fun syntheticRectangleCannotLockAUniformWallOrAOneDimensionalStripe() {
        for (fill in listOf(0x808080, 0xff8080)) {
            val wall = SubjectPixels(96, 128, IntArray(96 * 128) { fill })
            assertNull(SubjectTracker.from(SubjectOutline.instantBox(source, person, wall)!!, wall))
        }
        val stripes = SubjectPixels(96, 128, IntArray(96 * 128) {
            if (it % 96 / 8 % 2 == 0) 0x408080 else 0xc08080
        })
        assertNull(SubjectTracker.from(SubjectOutline.instantBox(source, person, stripes)!!, stripes))
    }

    @Test fun stationaryBodyBoxProducesExactlyZeroShiftWithOrWithoutTemplateMatch() {
        val tracker = SubjectTracker.from(outline, pixels, targetIsPerson = true)!!
        val current = source.copy(timeNs = 100_000_000L)
        val template = tracker.track(current, pixels)
        assertTrue(template.matched)
        for (estimate in listOf(template, template.copy(matched = false), template.copy(dx = 0.01, dy = -0.02))) {
            val shift = tracker.reconfirmWithDetections(current, listOf(detection), estimate, detectedPixels = pixels)
            assertTrue(shift.matched)
            assertEquals(0.0, shift.dx, 0.0)
            assertEquals(0.0, shift.dy, 0.0)
            assertFalse(shift.faceConfirmed)
        }
    }

    @Test fun displacedBodyDetectionRecoversTranslationWithoutEnteringDirectFaceTracking() {
        val tracker = SubjectTracker.from(outline, pixels, targetIsPerson = true)!!
        val current = source.copy(timeNs = 160_000_000L)
        val b = detection.box
        val moved = detection.copy(box = FaceBox(b.left + 0.1, b.top + 0.06, b.right + 0.1, b.bottom + 0.06))
        val shift = tracker.reconfirmWithDetections(current, listOf(moved),
            TrackedShift(0.0, 0.0, lens, current.timeNs, matched = false), detectedNs = 90_000_000L, detectedPixels = pixels)
        assertTrue(shift.matched)
        assertEquals(0.1, shift.dx, 1e-12)
        assertEquals(0.06, shift.dy, 1e-12)
        assertEquals(90_000_000L, shift.timeNs)
        assertFalse(shift.faceConfirmed)
        assertNull(shift.directSubjectCenter)
    }

    @Test fun recentAsyncBoxSurvivesSmallMotionButIsDiscardedAfterTurnZoomOrExpiry() {
        val capture = 1_000_000_000L
        val pending = AsyncDetections(capture, identity, lens, listOf(detection))
        fun yaw(degrees: Double): Pose {
            val half = Math.toRadians(degrees) / 2
            return Pose(cos(half), 0.0, sin(half), 0.0)
        }
        assertTrue(pending.appliesTo(capture + 350_000_000L, yaw(3.99), lens))
        assertFalse(pending.appliesTo(capture + 10_000_000L, yaw(4.01), lens))
        assertFalse(pending.appliesTo(capture + 10_000_000L, identity, lens.copy(fx = lens.fx * 2, fy = lens.fy * 2)))
        assertFalse(pending.appliesTo(capture + 10_000_000L, identity, lens.copy(front = true)))
        assertFalse(pending.appliesTo(capture + 350_000_001L, identity, lens))
        assertFalse(pending.appliesTo(capture - 1, identity, lens))
        assertFalse(pending.copy(generation = 4).appliesTo(capture, identity, lens, currentGeneration = 5))
    }
}
