package com.lumi.camera.ui

import androidx.compose.ui.geometry.Rect
import com.lumi.camera.camera.Point
import com.lumi.camera.camera.Viewfinder
import com.lumi.camera.shotplan.ProactivityMode
import com.lumi.camera.vision.CaptureAxes
import org.junit.Assert.*
import org.junit.Test

class SubjectLockTest {
    @Test fun partiallyOffScreenLocksStillHaveFourVisibleCorners() {
        val visible = listOf(Point(-18f, 40f), null, Point(65f, 240f), Point(Float.NaN, 100f))
        assertEquals(Rect(3f, 40f, 65f, 197f), visibleLockBounds(visible, 100f, 200f, 3f))
        assertEquals(Rect(3f, 3f, 97f, 197f), visibleLockBounds(
            listOf(Point(160f, 260f), Point(-20f, -40f)), 100f, 200f, 3f))
        assertNull(visibleLockBounds(visible, 0f, 200f, 3f))
        assertNull(visibleLockBounds(listOf(null), 100f, 200f, 3f))
        for (x in listOf(-1f, 4f, 112f)) {
            assertNull(visibleLockBounds(listOf(Point(x - 10, 3f), Point(x, 90f)), 100f, 200f, 3f))
        }
    }

    @Test fun theArrowPointsAtTheRingOnTheScreenAsTheWordsRotateWithThePhotograph() {
        val cues = listOf(CameraMove.RIGHT, CameraMove.UP, CameraMove.LEFT, CameraMove.DOWN)
        for (rotation in 0..3) {
            val axes = CaptureAxes(rotation)
            val right = cameraMove(Point(300f, 320f), 360f, 640f, axes)!!
            assertEquals(cues[rotation], right)
            assertEquals(0f, right.previewAngle(axes)!!, .01f)
            assertEquals(270f, cameraMove(Point(180f, 12f), 360f, 640f, axes)!!.previewAngle(axes)!!, .01f)
            assertNull(cameraMove(Point(180f, 320f), 360f, 640f, axes)!!.previewAngle(axes))
        }
        assertNull(cameraMove(Point(Float.NaN, 40f), 360f, 640f))
        assertNull(cameraMove(Point(10f, 120f), 0f, 640f))
    }

    @Test fun uncertainIdentityImmediatelySupersedesReadyLightAndCloudGuidance() {
        val frame = Viewfinder(hasTarget = true, ring = Point(300f, 320f), isOfflineBaseline = true)
        fun banner(view: Viewfinder, auto: Boolean = true, status: String? = null) =
            resolveGuidanceBanner(view, true, false, status, auto, false, ProactivityMode.MANUAL, 360f, 640f)
        val stable = GuidanceBannerStabilizer()
        assertEquals(0f, stable.update(banner(frame), 0)!!.arrowDegrees!!, .01f)
        val tentative = frame.copy(subjectTentative = true, ready = true, alignedHint = "稳住")
        val pending = stable.update(banner(tentative, status = "正在云端精修构图…"), 16)!!
        assertEquals("正在确认主体", pending.text)
        assertEquals("自动拍已暂停", pending.subtitle)
        assertFalse(pending.ready)
        assertNull(pending.arrowDegrees)
        assertNull(banner(tentative, auto = false)!!.subtitle)
        val lost = tentative.copy(subjectLost = true, ring = null)
        assertEquals("正在找回主体", stable.update(banner(lost), 32)!!.text)
        assertEquals("未检测到主体", banner(lost, status = "未检测到主体")!!.text)
        assertTrue(stable.update(banner(frame.copy(ready = true)), 48)!!.ready)
    }
}
