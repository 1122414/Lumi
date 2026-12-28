package com.lumi.camera.vision

import com.lumi.camera.camera.Crop
import com.lumi.camera.camera.Extent
import com.lumi.camera.camera.FrameGeometry
import com.lumi.camera.guidance.Uv
import com.lumi.camera.shotplan.PendingRecommendationFrame
import com.lumi.camera.shotplan.RecommendationRequests
import org.junit.Assert.*
import org.junit.Test

class PressMotionTest {
    private val frame = FrameGeometry(Extent(96, 128), Crop(0, 0, 96, 128), 0)
    private val point = Uv(40.0 / 96, .45)
    private fun at(ms: Int) = 1_000_000L * ms

    private fun scene(dx: Int, visible: Boolean = true) = SubjectPixels(96, 128, IntArray(96 * 128) { i ->
        val x = i % 96 - dx
        val y = i / 96
        when {
            visible && x in 34..50 && y in 51..90 -> when {
                x in 38..39 || y in 59..60 -> 0xb86494
                y < 56 -> 0x786187
                else -> 0x4458ae
            }
            (i / 3 + y) % 7 < 3 -> 0x688b63
            else -> 0xa6925f
        }
    })
    private fun follow() = PressMotion(point, frame, 0L).also { press ->
        for (i in 0..6) press.observe(at(80 * i), frame, scene(i * 2))
    }

    @Test fun theSelectedShoulderMovesAwayDuringTheLongPress() {
        val picked = follow().resolve(at(500), frame, point)
        assertEquals(point.x + .125, picked.x, .001)
        assertEquals(point.y, picked.y, .001)
        assertTrue(point.x < (34.0 + 12) / 96)
    }

    @Test fun earlyFramesDoNotMoveOrExtendAShortOrStalePress() {
        val press = PressMotion(point, frame, 0L)
        press.observe(0, frame, scene(0))
        assertFalse(press.wantsFrame(at(40), frame))
        press.observe(at(90), frame, scene(4))
        assertEquals(point, press.resolve(at(100), frame, point))
        val moving = follow()
        assertEquals(point, moving.resolve(at(800), frame, point))
        assertFalse(moving.wantsFrame(at(1300), frame))
        assertEquals(point, moving.resolve(at(200), frame, point))
    }

    @Test fun onlyTheClaimedCameraFrameCanFinishTheLongPressAndNeverASecondTap() {
        val pending = PendingRecommendationFrame()
        val requests = RecommendationRequests()
        val first = requests.begin(at(500), point)
        val second = requests.begin(at(520), point)
        val motion = follow()
        pending.await(first, motion)
        assertNull(pending.takeMotion(first))
        pending.await(second, motion)
        assertTrue(pending.claim(second, at(560), at(585)))
        assertNull(pending.takeMotion(first))
        val claimed = pending.takeMotion(second)!!
        claimed.observe(at(560), frame, scene(14))
        assertEquals(point.x + 14.0 / 96, claimed.resolve(at(560), frame, point).x, .001)
        assertNull(pending.takeMotion(second))
        pending.await(first, motion)
        pending.await(null)
        assertNull(pending.takeMotion(first))
    }

    @Test fun aNewTouchCropOrOrientationCannotInheritTheEarlierMotion() {
        val press = follow()
        val moved = point.copy(y = .60)
        assertEquals(moved, press.resolve(at(500), frame, moved))
        for (other in listOf(null, frame.copy(rotation = 90), frame.copy(crop = Crop(6, 8, 90, 120)))) {
            assertEquals(point, press.resolve(at(500), other, point))
        }
    }

    @Test fun analysisGapsStopSamplingUntilANewGesture() {
        val press = PressMotion(point, frame, 0L)
        assertFalse(press.wantsFrame(at(221), frame))
        press.observe(at(50), frame, scene(0))
        assertTrue(press.wantsFrame(at(270), frame))
        assertFalse(press.wantsFrame(at(271), frame))
        press.observe(at(280), frame, scene(4))
        assertFalse(press.wantsFrame(at(360), frame))
        assertEquals(point, press.resolve(at(500), frame, point))
    }

    @Test fun noMovementOnStaticTextureWhenTheTargetDisappearsOrAtTheImageEdge() {
        for (start in listOf(point, Uv(.01, .01), Uv(.99, .99))) {
            for (disappears in listOf(false, true)) {
                val press = PressMotion(start, frame, 0L)
                press.observe(0, frame, scene(0))
                for (i in 1..6) press.observe(at(i * 80), frame, scene(0, !disappears))
                assertEquals(start, press.resolve(at(500), frame, start))
            }
        }
    }
}
