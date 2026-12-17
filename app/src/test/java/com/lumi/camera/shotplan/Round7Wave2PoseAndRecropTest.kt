package com.lumi.camera.shotplan

import com.lumi.camera.vision.*
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.sin
import org.junit.Assert.*
import org.junit.Test

class Round7Wave2PoseAndRecropTest {
    private val a = PoseSelection(1, setOf(11))
    private val b = PoseSelection(2, setOf(22))
    private val group = PoseSubjectGroup.FEMALE
    private fun plan(cue: String, outline: PoseSilhouette) =
        AiPosePlan("窗边", group, listOf(AiPoseOption("自然", cue, silhouette = outline)))

    @Test fun e5LateReplyAndCachedCueAndSilhouetteCannotCrossSelection() {
        val aRequest = PoseSceneRequest(group, false, 100, a)
        val bRequest = PoseSceneRequest(group, false, 100, b)
        val seated = plan("坐着靠窗", PoseSilhouette.SEATED_DIAGONAL)
        val standing = plan("站到窗边", PoseSilhouette.CASUAL_STAND)
        var current = a
        var latest = aRequest
        var accepted = 0
        var cache = SelectedPosePlan(seated, a, false)
        val slot = PoseRequestSlot { 101 }
        fun send(request: PoseSceneRequest) {
            slot.begin(request, {}, { result ->
                if (request.matches(latest, group, false, current)) result.onSuccess {
                    accepted++
                    cache = SelectedPosePlan(it, request.selection, false)
                }
            })
            slot.offerFrame(101) { byteArrayOf(1) }
        }
        send(aRequest)
        current = b
        slot.finish(aRequest, Result.success(seated))
        assertEquals(0, accepted)
        assertEquals(0, (1..30).count {
            cache.forScene(group, current, false)?.options?.any { it.silhouette == PoseSilhouette.SEATED_DIAGONAL } == true
        })
        assertNull(cache.forScene(group, current, false))
        assertNull(cache.forScene(group, a.copy(generation = 3), false))
        latest = bRequest
        send(bRequest)
        slot.finish(bRequest, Result.success(standing))
        assertEquals(1, accepted)
        assertEquals(standing, cache.forScene(group, b, false))
    }

    @Test fun e5RequestWaitsForAllSelectedFacesAndMarksOnlyTheirCurrentBoxes() {
        val left = TrackedFace(11, FaceBox(.15,.32,.25,.48))
        val right = TrackedFace(22, FaceBox(.75,.32,.85,.48))
        val slot = PoseRequestSlot { 102 }
        val request = PoseSceneRequest(group, false, 100, b)
        var sends = 0
        slot.begin(request, { sends++ }, { fail() })
        slot.offerFrame(101) { it.selection.markers(listOf(left))?.let { byteArrayOf(1) } }
        assertEquals(0, sends)
        slot.offerFrame(102) {
            val marker = it.selection.markers(listOf(left, right))!!.single()
            assertEquals(right.box, marker.box)
            assertTrue(marker.userPicked)
            byteArrayOf(1)
        }
        assertEquals(1, sends)
        assertNull(PoseSelection(3, setOf(11, 22)).markers(listOf(right)))
        val tracked = PoseSelection(4, emptySet(), trackedGeneration = 7)
        assertNull(tracked.markers(emptyList(), 6, left.box))
        assertEquals(left.box, tracked.markers(emptyList(), 7, left.box)!!.single().box)
    }

    private val face = FaceBox(.70, .16, .80, .29)
    private fun proposals(box: FaceBox, g: StraightenGeometry) = PostShotRecrop.generateProposals(
        g.visibleBox(SubjectCandidates.expandFaceToUpperBody(box)), g.visibleBox(box), g.aspect, eye = g.eye(box))

    @Test fun e6AutomaticCloseupContainsFourRotatedCornersWithinOneOutputPixel() {
        for (angle in listOf(10f, -10f)) for (box in listOf(face, FaceBox(.20,.16,.30,.29))) {
            val geometry = StraightenGeometry(900, 1200, angle)
            val crop = proposals(box, geometry).single { it.id == "face_closeup" }.crop
            // Independent pixel-space reference for the export transform, including integer truncation.
            val rad = Math.toRadians(angle.toDouble())
            val scale = (1.0 / (cos(rad) + 1200.0/900 * abs(sin(rad)))).toFloat()
            val w = (900 * scale).toInt()
            val h = (1200 * scale).toInt()
            val matrix = geometry.matrixValues()
            for (x in listOf(box.left, box.right)) for (y in listOf(box.top, box.bottom)) {
                val px = cos(rad) * (900*x-450) - sin(rad) * (1200*y-600) + w/2.0
                val py = sin(rad) * (900*x-450) + cos(rad) * (1200*y-600) + h/2.0
                assertEquals(px, matrix[0]*900*x + matrix[1]*1200*y + matrix[2], .001)
                assertEquals(py, matrix[3]*900*x + matrix[4]*1200*y + matrix[5], .001)
                assertTrue("x=$px crop=$crop angle=$angle", px >= crop.left*w - 1 && px <= crop.right*w + 1)
                assertTrue("y=$py crop=$crop angle=$angle", py >= crop.top*h - 1 && py <= crop.bottom*h + 1)
            }
        }
    }

    @Test fun e6ZeroDegreesKeepsOriginalAndOnlyAlgorithmSelectionFollowsAngle() {
        val original = PostShotRecrop.generateProposals(SubjectCandidates.expandFaceToUpperBody(face), face)
        val zero = proposals(face, StraightenGeometry(900, 1200, 0f))
        assertEquals(original, zero)
        val tilted = proposals(face, StraightenGeometry(900, 1200, 10f))
        val manual = NormalizedCrop(.13f, .23f, .67f, .91f)
        assertNotEquals(PostShotRecrop.selectedCrop("face_closeup", zero, manual),
            PostShotRecrop.selectedCrop("face_closeup", tilted, manual))
        for (options in listOf(zero, tilted)) {
            assertEquals(manual, PostShotRecrop.selectedCrop("custom", options, manual))
        }
    }
}
