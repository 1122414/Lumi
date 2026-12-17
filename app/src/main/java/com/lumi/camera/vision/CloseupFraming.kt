package com.lumi.camera.vision

import com.lumi.camera.guidance.Lens
import com.lumi.camera.guidance.Observation
import com.lumi.camera.guidance.Pose
import com.lumi.camera.guidance.RotationProjection
import com.lumi.camera.guidance.Uv
import com.lumi.camera.shotplan.FramingGeometry
import java.util.Locale
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.round

internal enum class CloseupKind(val id: String, val label: String) {
    HALF_BODY("half_body", "半身特写"),
    FACE("face", "脸部特写"),
}

internal data class CloseupProposal(
    val id: String,
    val kind: CloseupKind,
    val box: FaceBox,
    val targetZoom: Float,
    val aimUv: Uv = Uv((box.left + box.right) / 2.0, (box.top + box.bottom) / 2.0),
) {
    val chipLabel: String
        get() {
            val z = String.format(Locale.ROOT, "%.1f", targetZoom).removeSuffix(".0")
            return "${kind.label} · ${z}×"
        }
}

internal object CloseupFraming {
    private const val MAX_WIDE_ZOOM = 1.35f
    private const val DISTANT_FACE_MAX_W = 0.24
    private const val DISTANT_FACE_MAX_H = 0.26

    fun snapZoomToOpticalStop(
        desiredZoom: Float,
        currentZoom: Float,
        zoomStops: List<Float>,
        maxZoom: Float,
    ): Float {
        val safeMax = max(maxZoom, currentZoom)
        val safeMin = min(max(currentZoom + 0.4f, 1.5f), safeMax)
        val clamped = desiredZoom.coerceIn(safeMin, safeMax)
        val higherStops = zoomStops.filter { it > currentZoom + 0.35f && it <= safeMax }
        val nearestOptical = higherStops.minByOrNull { abs(it - clamped) }
        if (nearestOptical != null && abs(nearestOptical - clamped) / clamped <= 0.34f) {
            return nearestOptical
        }
        return (round(clamped * 2f) / 2f).coerceIn(min(1.5f, safeMax), safeMax)
    }

    // Strict rule: only suggest portrait close-up boxes AFTER AI composition has selected a real person
    // who appears distant in a wide/standard shot. Never draw boxes on idle views, desks, or objects.
    fun generateForSelectedPerson(
        selectedPersonBounds: FaceBox?,
        faces: List<FaceBox>,
        currentZoom: Float,
        zoomStops: List<Float>,
        maxZoom: Float,
        lockedFace: FaceBox? = null,
        lens: Lens = Lens(1.0, 1.0, .5, .5),
        axes: CaptureAxes = CaptureAxes(),
    ): List<CloseupProposal> {
        if (selectedPersonBounds == null) return emptyList()
        if (currentZoom > MAX_WIDE_ZOOM || maxZoom < currentZoom + 0.5f) return emptyList()
        if (faces.isEmpty()) return emptyList()

        // Match a detected face belonging to (or overlapping) the AI-selected person.
        val selectedFace = lockedFace ?: faces.filter { face ->
            val fcx = (face.left + face.right) / 2.0
            val fcy = (face.top + face.bottom) / 2.0
            val padX = (selectedPersonBounds.right - selectedPersonBounds.left) * 0.15
            val padY = (selectedPersonBounds.bottom - selectedPersonBounds.top) * 0.15
            fcx in (selectedPersonBounds.left - padX)..(selectedPersonBounds.right + padX) &&
                fcy in (selectedPersonBounds.top - padY)..(selectedPersonBounds.bottom + padY)
        }.singleOrNull() ?: return emptyList()
        if (selectedFace !in faces) return emptyList()
        val matchingFace = axes.box(selectedFace)

        val fw = (matchingFace.right - matchingFace.left).coerceIn(0.03, 0.95)
        val fh = (matchingFace.bottom - matchingFace.top).coerceIn(0.03, 0.95)
        if (fw > DISTANT_FACE_MAX_W || fh > DISTANT_FACE_MAX_H) return emptyList()

        val fcx = (matchingFace.left + matchingFace.right) / 2.0
        val fcy = (matchingFace.top + matchingFace.bottom) / 2.0
        val proposals = mutableListOf<CloseupProposal>()

        val source = Observation(0, Pose(1.0,0.0,0.0,0.0), lens, null)
        val geometry = FramingGeometry(axes)
        val whole = FaceBox(0.0,0.0,1.0,1.0)
        fun propose(kind: CloseupKind, size: Double, offset: Double) {
            val zoom = snapZoomToOpticalStop(currentZoom / size.toFloat(), currentZoom, zoomStops, maxZoom)
            if (proposals.any { abs(it.targetZoom - zoom) < .4f }) return
            val factor = (zoom/currentZoom).toDouble()
            // Move the aim toward the face if the snapped lens would cut the hairline or chin.
            for (n in 10 downTo 0) {
                val aim = axes.inverse.point(Uv(fcx, (fcy + offset * fh * n / 10).coerceIn(0.0,1.0)))
                val target = geometry.target(source, selectedFace, null, factor, aim)
                if (!geometry.permitted(source, target, selectedFace, true)) continue
                val inverse = RotationProjection(target, source)
                val footprint = whole.corners.map { inverse.project(it) ?: return }.bounds()
                proposals += CloseupProposal("closeup_${kind.id}", kind, footprint, zoom, aim)
                return
            }
        }
        propose(CloseupKind.HALF_BODY, max(fw * 3.1, fh * 2.7).coerceIn(.42,.62), .72)
        if (fw <= .20 && fh <= .22) propose(CloseupKind.FACE, max(fw*2.1,fh*1.9).coerceIn(.26,.40), .12)
        return proposals
    }
}
