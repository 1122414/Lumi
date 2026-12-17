package com.lumi.camera.shotplan

import com.lumi.camera.camera.Crop
import com.lumi.camera.camera.Extent
import com.lumi.camera.camera.FrameGeometry
import com.lumi.camera.camera.FrameMapping
import com.lumi.camera.camera.Point
import com.lumi.camera.guidance.SubjectPosition
import com.lumi.camera.guidance.Uv
import com.lumi.camera.vision.FaceBox
import com.lumi.camera.vision.TrackedFace
import org.junit.Assert.*
import org.junit.Test

class PoseSilhouetteLayoutTest {
    private val geometry = FrameGeometry(Extent(600, 800), Crop(0, 0, 600, 800), 0)
    private val view = Extent(480, 800)
    private val face = TrackedFace(7, FaceBox(0.25, 0.40, 0.40, 0.55))
    private val other = TrackedFace(8, FaceBox(0.50, 0.10, 0.95, 0.55))
    private val lock = SubjectPosition(7, Uv(0.325, 0.475), 0.15)

    @Test fun seatedHeadAndShouldersFollowTheMeasuredFaceAfterFillCrop() {
        val anchors = lockedPoseAnchors(lock, emptySet(), null, 1.0, listOf(other, face), FrameMapping(geometry, view))
        val layout = PoseSilhouette.SEATED_DIAGONAL.layout(anchors.single())
        // FILL crops 60 px from the left. Seated face eye line falls well below 18% of this view.
        val eye = layout.strokes.first()
        assertEquals(135f, (eye.start.x + eye.end.x) / 2, 0.001f)
        assertEquals(375.2f, eye.start.y, 0.001f)
        assertEquals(90f, layout.headWidth, 0.001f)
        assertEquals(eye.start.y, layout.headTopLeft.y + layout.headHeight * 0.46f, 0.001f)
        assertTrue(layout.strokes[1].end.y > layout.headTopLeft.y + layout.headHeight)

        val shifted = PoseSilhouette.SEATED_DIAGONAL.layout(PoseFaceAnchor(Point(110f, 360f), Point(200f, 480f)))
        for ((old, new) in layout.strokes.zip(shifted.strokes)) {
            assertEquals(20f, new.end.x - old.end.x, 0.001f)
            assertEquals(40f, new.end.y - old.end.y, 0.001f)
        }
    }

    @Test fun zoomDoublesAllTemplateOffsetsAboutTheEyeLine() {
        val template = PoseSilhouette.SEATED_DIAGONAL
        val a = template.layout(PoseFaceAnchor(Point(100f, 240f), Point(150f, 310f)))
        val b = template.layout(PoseFaceAnchor(Point(200f, 480f), Point(300f, 620f)))
        assertEquals(2 * a.headWidth, b.headWidth, 0.001f)
        assertEquals(2 * a.headHeight, b.headHeight, 0.001f)
        for ((old, new) in a.strokes.zip(b.strokes)) {
            assertEquals(old.end.x * 2, new.end.x, 0.001f)
            assertEquals(old.end.y * 2, new.end.y, 0.001f)
        }
    }

    @Test fun frontCameraMirrorsTheDetectedFaceExactlyOnce() {
        fun layout(front: Boolean): PoseLayout {
            val frame = geometry.copy(mirrored = front)
            val left = frame.uprightToReference(Point(150f, 320f))
            val right = frame.uprightToReference(Point(240f, 440f))
            val referenceBox = FaceBox(minOf(left.x, right.x) / 600.0, left.y / 800.0,
                maxOf(left.x, right.x) / 600.0, right.y / 800.0)
            val anchor = lockedPoseAnchors(lock, emptySet(), null, 1.0, listOf(face.copy(box = referenceBox)), FrameMapping(frame, view))
            return PoseSilhouette.SEATED_DIAGONAL.layout(anchor.single())
        }
        val rear = layout(false)
        val front = layout(true)
        assertEquals(view.width - rear.headTopLeft.x - rear.headWidth, front.headTopLeft.x, 0.001f)
        assertEquals(rear.headTopLeft.y, front.headTopLeft.y, 0.001f)
        for ((a, b) in rear.strokes.zip(front.strokes)) {
            assertEquals(view.width - a.end.x, b.end.x, 0.001f)
            assertEquals(a.end.y, b.end.y, 0.001f)
        }
    }

    @Test fun standalonePanelUsesRealFacesAndLaysTheTorsoDownhillOnBothSides() {
        val anchor = previewPoseAnchors(listOf(face), FrameMapping(geometry, view)).single()
        val right = PoseSilhouette.CASUAL_STAND.layout(anchor, 90)
        val left = PoseSilhouette.CASUAL_STAND.layout(anchor, 270)
        for ((layout, sign) in listOf(right to 1, left to -1)) {
            val eye = layout.strokes.first()
            assertEquals(eye.start.x, eye.end.x, 0.001f)
            assertTrue((layout.strokes[1].end.x - eye.start.x) * sign > 0)
            assertTrue(layout.headWidth > layout.headHeight)
        }
    }

    @Test fun lostLockAndAmbiguousFacesNeverSwitchToBystander() {
        val map = FrameMapping(geometry, view)
        val matched = lockedPoseAnchors(lock, emptySet(), lock.center, 1.0, listOf(face), map)
        assertEquals(matched, lockedPoseAnchors(lock, emptySet(), lock.center, 1.0, listOf(other, face), map))
        assertTrue(lockedPoseAnchors(lock, emptySet(), lock.center, 1.0, listOf(other), map).isEmpty())
        assertTrue(lockedPoseAnchors(null, emptySet(), lock.center, 1.0, listOf(face), map).isEmpty())
        val noId = lock.copy(id = RememberedComposition.SINGLE_FACE_NO_ID)
        assertTrue(lockedPoseAnchors(noId, emptySet(), lock.center, 1.0, listOf(face, other), map).isEmpty())
        val group = lock.copy(id = RememberedComposition.GROUP_FACE_ID)
        val ids = setOf(7, 9)
        for (replacement in listOf(listOf(other, face), listOf(other, face.copy(id = 10)), listOf(face))) {
            assertTrue(lockedPoseAnchors(group, ids, null, 1.0, replacement, map).isEmpty())
            assertNull(RememberedComposition.matchLiveFace(group, null, replacement, groupFaceIds = ids))
        }
        val originalGroup = listOf(other, face, other.copy(id = 9))
        assertEquals(2, lockedPoseAnchors(group, ids, null, 1.0, originalGroup, map).size)
        assertNotNull(RememberedComposition.matchLiveFace(group, null, originalGroup, groupFaceIds = ids))
    }
}
