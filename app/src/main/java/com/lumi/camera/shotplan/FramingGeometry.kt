package com.lumi.camera.shotplan

import com.lumi.camera.guidance.Observation
import com.lumi.camera.guidance.RotationProjection
import com.lumi.camera.guidance.Uv
import com.lumi.camera.vision.CaptureAxes
import com.lumi.camera.vision.FaceBox
import com.lumi.camera.vision.center
import com.lumi.camera.vision.corners
import com.lumi.camera.vision.bounds

internal enum class ShotScale { CLOSEUP, HALF_BODY, FULL_BODY, GROUP, STILL_LIFE, SCENERY }

/** All evidence here is in upright photograph coordinates. The lens and IMU stay in preview axes. */
internal data class FramingAnchors(val scale: ShotScale, val face: FaceBox? = null,
    val eyeY: Double? = face?.let { it.top + 0.42 * (it.bottom - it.top) },
    val required: List<FaceBox> = listOfNotNull(face), val focalPoint: Uv? = null,
    val scenicCenter: Uv? = null) {
    companion object {
        fun from(c: SubjectCandidate?, axes: CaptureAxes): FramingAnchors? {
            val subject = c?.let(axes::candidate) ?: return null
            val face = subject.associatedFace
            val scale = when {
                subject.isGroup -> ShotScale.GROUP
                !subject.person -> ShotScale.STILL_LIFE
                subject.legs?.supportsFullBody == true -> ShotScale.FULL_BODY
                face != null && face.bottom - face.top > 0.5 * (subject.box.bottom - subject.box.top) -> ShotScale.CLOSEUP
                else -> ShotScale.HALF_BODY
            }
            return FramingAnchors(scale, face, required = buildList {
                if (subject.person) add(subject.box)
                face?.let(::add)
                for (member in subject.members) { add(member.box); member.associatedFace?.let(::add) }
            })
        }
    }
}

internal data class FramingGeometry(val axes: CaptureAxes = CaptureAxes(), val anchors: FramingAnchors? = null) {
    fun desired(box: FaceBox, choice: CompositionChoice?, width: Double = box.right - box.left,
        height: Double = box.bottom - box.top, legacy: Uv? = null): Uv =
        axes.inverse.point(CompositionChoice.desiredCenterFor(axes.box(box), choice,
            if (axes.sideways) height else width, if (axes.sideways) width else height,
            legacy?.let(axes::point), anchors))

    fun aim(box: FaceBox, choice: CompositionChoice): Uv {
        val d = desired(box, choice)
        return Uv(0.5 + (box.center.x - d.x), 0.5 + (box.center.y - d.y))
    }

    fun target(source: Observation, box: FaceBox, choice: CompositionChoice?, factor: Double, aim: Uv): Observation {
        val lens = source.lens.copy(fx = source.lens.fx * factor, fy = source.lens.fy * factor)
        val rotation = if (choice != null) {
            val desired = desired(box, choice, (box.right-box.left)*factor, (box.bottom-box.top)*factor)
            source.lens.lookAt(box.center) * lens.lookAt(desired).inverse()
        } else source.lens.lookAt(aim) * lens.lookAt(Uv.CENTER).inverse()
        return source.copy(lens = lens, pose = source.pose * rotation)
    }

    fun permitted(source: Observation, target: Observation, required: FaceBox, zoomChange: Boolean): Boolean {
        val projection = RotationProjection(source, target)
        val points = required.corners.map { projection.project(it)?.let(axes::point) ?: return false }
        return points.all { it.x in -1e-9..1.000000001 && it.y in -1e-9..1.000000001 } &&
            (!zoomChange || points.maxOf { it.y } - points.minOf { it.y } <= 0.960000001)
    }

    fun required(bounds: FaceBox): FaceBox =
        (listOf(bounds) + anchors?.required.orEmpty().map(axes.inverse::box)).flatMap { it.corners }.bounds()

    fun safe(source: Observation, bounds: FaceBox, choice: CompositionChoice, factor: Double): Boolean {
        if (!factor.isFinite() || factor <= 0) return false
        val b = required(bounds)
        val t = target(source, bounds, choice, factor, aim(bounds, choice))
        if (!permitted(source, t, b, factor != 1.0)) return false
        if (choice == CompositionChoice.KEEP || anchors?.scale !in portraitScales) return true
        val projected = RotationProjection(source,t)
        val after = b.corners.map { projected.project(it) ?: return false }.bounds()
        // Compare each crowded edge with KEEP at the same focal length.
        val keep = RotationProjection(source, target(source,bounds,CompositionChoice.KEEP,factor,Uv.CENTER))
        val before = b.corners.map { keep.project(it) ?: return false }.bounds()
        fun worse(original: Double, keep: Double, proposed: Double) =
            original < 0.12 - 1e-9 && proposed + 0.002 < minOf(original, keep)
        return !(worse(b.left,before.left,after.left) || worse(1-b.right,1-before.right,1-after.right) ||
            worse(b.top,before.top,after.top) || worse(1-b.bottom,1-before.bottom,1-after.bottom))
    }
    companion object {
        fun feasibleChoices(frame: com.lumi.camera.vision.SceneFrame, candidates: List<SubjectCandidate>): Set<CompositionChoice> {
            val source = frame.observation ?: return CompositionChoice.entries.toSet()
            val eligible = SubjectCandidates.framingSubject(candidates)?.let(::listOf) ?: candidates
            if (eligible.isEmpty()) return CompositionChoice.entries.toSet()
            return eligible.flatMap { c ->
                val geometry = FramingGeometry(frame.axes, FramingAnchors.from(c,frame.axes))
                CompositionChoice.entries.filter { geometry.safe(source,c.box,it,1.0) }
            }.toSet()
        }

        private val portraitScales = setOf(ShotScale.CLOSEUP, ShotScale.HALF_BODY, ShotScale.FULL_BODY, ShotScale.GROUP)
    }
}
