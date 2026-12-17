package com.lumi.camera.shotplan

import com.lumi.camera.camera.FrameGeometry
import com.lumi.camera.guidance.Lens
import com.lumi.camera.guidance.Observation
import com.lumi.camera.guidance.Pose
import com.lumi.camera.guidance.RotationProjection
import com.lumi.camera.guidance.SubjectPosition
import com.lumi.camera.guidance.StepDirection
import com.lumi.camera.guidance.Uv
import com.lumi.camera.vision.center
import com.lumi.camera.vision.corners
import com.lumi.camera.vision.bounds
import com.lumi.camera.vision.BackgroundMark
import com.lumi.camera.vision.SceneFrame
import com.lumi.camera.vision.SubjectOutline
import com.lumi.camera.vision.TrackedFace
import com.lumi.camera.vision.TrackedShift

internal class RememberedComposition private constructor(val geometry: FrameGeometry,
    val observation: Observation, val backgroundSource: Observation, val marks: List<BackgroundMark>,
    val outline: SubjectOutline? = null, private val useOutlinePosition: Boolean = false,
    val choice: CompositionChoice? = null, val desiredSubjectCenter: Uv? = null,
    val originalChoice: CompositionChoice? = choice, val originalDesiredSubjectCenter: Uv? = desiredSubjectCenter,
    private val recommendedZoom: Float? = null, val directorCue: DirectorCue? = null,
    val stepDirection: StepDirection? = null, val referenceGuidance: ReferenceGuidance? = null,
    val poseSilhouette: PoseSilhouette? = null, val isOfflineBaseline: Boolean = false,
    val poseScene: PoseScene? = null, val poseGender: PoseSubjectGroup? = null,
    val poseOptions: List<AiPoseOption> = emptyList(), val groupFaceIds: Set<Int> = emptySet(),
    private val fullBody: Boolean = false, val poseOnly: Boolean = false,
    val framing: FramingGeometry = FramingGeometry(), private val sourceZoom: Float = 1f,
    private val aimInFace: Uv? = null) {

    val isCloseup get() = aimInFace != null

    private val keptPortrait = if (choice == CompositionChoice.KEEP && outline?.person == true &&
        (backgroundSource.subject?.id ?: -1) >= 0 && !isCloseup) framing.required(outline.bounds) else null

    // A live switch to scenic restores its wider framing. Keep the original zoom for returning to AUTO.
    val suggestedZoom: Float? = outline?.bounds.let { box ->
        if (choice == CompositionChoice.SCENIC_PORTRAIT && (recommendedZoom ?: 0f) > sourceZoom) null
        else recommendedZoom?.takeIf { stop -> box == null || choice == null ||
            framing.safe(backgroundSource, box, choice, (stop/sourceZoom).toDouble()) }
    }

    /** Recheck at display and at tap time: a person can approach after the initial snapshot. */
    fun liveSuggestedZoom(pose: Pose, lens: Lens, currentZoom: Float, shift: TrackedShift?): Float? {
        val stop = suggestedZoom ?: return null
        val box = outline?.bounds ?: return stop
        if (currentZoom <= 0 || shift?.matched == false) return null
        val live = backgroundSource.copy(pose = pose, lens = lens)
        val projection = RotationProjection(backgroundSource, live)
        val b = framing.required(box)
        val projectedCenter = projection.project(box.center) ?: return null
        val center = predictedSubjectCenter(pose,lens,shift) ?: return null
        val scale = (shift?.scale ?: 1.0).coerceIn(.5,2.0)
        val corners = b.corners.map {
            val p = projection.project(it) ?: return null
            Uv(center.x + scale*(p.x-projectedCenter.x), center.y + scale*(p.y-projectedCenter.y))
        }
        val factor = (stop/currentZoom).toDouble()
        val zoomed = lens.copy(fx = lens.fx*factor, fy = lens.fy*factor)
        val desired = framing.desired(box, choice,
            (box.right-box.left)*zoomed.fx/backgroundSource.lens.fx*scale,
            (box.bottom-box.top)*zoomed.fy/backgroundSource.lens.fy*scale, desiredSubjectCenter)
        val final = live.copy(pose = pose * (lens.lookAt(center) * zoomed.lookAt(desired).inverse()), lens = zoomed)
        return stop.takeIf { framing.permitted(live, final, corners.bounds(), true) }
    }

    fun withPreset(selection: PresetSelection, livePose: Pose, liveLens: Lens, shift: TrackedShift?): RememberedComposition {
        val trackedOutline = outline ?: return this
        if (selection.preset == CompositionPreset.AUTO) {
            val restored = RememberedComposition(geometry, observation, backgroundSource, marks, outline,
                useOutlinePosition, originalChoice, originalDesiredSubjectCenter, originalChoice, originalDesiredSubjectCenter, recommendedZoom, directorCue, stepDirection, referenceGuidance, poseSilhouette, isOfflineBaseline, poseScene, poseGender, poseOptions, groupFaceIds, fullBody, poseOnly, framing, sourceZoom)
            val liveTarget = restored.targetFor(livePose, liveLens, shift)
            return RememberedComposition(geometry, liveTarget, backgroundSource, marks, outline,
                useOutlinePosition, originalChoice, originalDesiredSubjectCenter, originalChoice, originalDesiredSubjectCenter, recommendedZoom, directorCue, stepDirection, referenceGuidance, poseSilhouette, isOfflineBaseline, poseScene, poseGender, poseOptions, groupFaceIds, fullBody, poseOnly, framing, sourceZoom)
        }
        val b0 = trackedOutline.bounds
        val w0 = (b0.right - b0.left).coerceIn(0.01, 1.0)
        val h0 = (b0.bottom - b0.top).coerceIn(0.01, 1.0)
        val scale = (shift?.scale ?: 1.0).coerceIn(0.5, 2.0)
        val liveW = (w0 * (liveLens.fx / backgroundSource.lens.fx) * scale).coerceIn(0.01, 1.0)
        val liveH = (h0 * (liveLens.fy / backgroundSource.lens.fy) * scale).coerceIn(0.01, 1.0)
        val liveCenter = predictedSubjectCenter(livePose, liveLens, shift)
            ?: Uv((b0.left + b0.right) / 2.0, (b0.top + b0.bottom) / 2.0)
        val liveBox = com.lumi.camera.vision.FaceBox(
            (liveCenter.x - liveW / 2.0).coerceIn(0.0, 1.0),
            (liveCenter.y - liveH / 2.0).coerceIn(0.0, 1.0),
            (liveCenter.x + liveW / 2.0).coerceIn(0.0, 1.0),
            (liveCenter.y + liveH / 2.0).coerceIn(0.0, 1.0),
        )
        val proposed = selection.preset.resolveChoice(framing.axes.box(liveBox), originalChoice, selection.thirdChoice)
            ?.withBodyEvidence(trackedOutline.person, fullBody) ?: return this
        val newChoice = proposed.takeIf { framing.safe(backgroundSource, b0, it, 1.0) } ?: CompositionChoice.KEEP
        val newDesired0 = framing.desired(b0, newChoice)
        val nextSilhouette = PoseSilhouette.inferForPortrait(newChoice, groupFaceIds.size, trackedOutline.person)
        val updated = RememberedComposition(geometry, observation, backgroundSource, marks, outline,
            useOutlinePosition, newChoice, newDesired0, originalChoice, originalDesiredSubjectCenter, recommendedZoom, directorCue.takeIf { newChoice == choice }, stepDirection.takeIf { newChoice == choice }, referenceGuidance.takeIf { newChoice == choice }, nextSilhouette, isOfflineBaseline, poseScene, poseGender, poseOptions.takeIf { newChoice == choice }.orEmpty(), groupFaceIds, fullBody, poseOnly, framing, sourceZoom)
        val liveTarget = updated.targetFor(livePose, liveLens, shift)
        return RememberedComposition(geometry, liveTarget, backgroundSource, marks, outline,
            useOutlinePosition, newChoice, newDesired0, originalChoice, originalDesiredSubjectCenter, recommendedZoom, directorCue.takeIf { newChoice == choice }, stepDirection.takeIf { newChoice == choice }, referenceGuidance.takeIf { newChoice == choice }, nextSilhouette, isOfflineBaseline, poseScene, poseGender, poseOptions.takeIf { newChoice == choice }.orEmpty(), groupFaceIds, fullBody, poseOnly, framing, sourceZoom)
    }

    fun readinessEvidence(poseTimeNs: Long?, trackedTimeNs: Long?): Long? =
        if (poseOnly) poseTimeNs else trackedTimeNs

    fun meteringFaces(current: Observation, faces: List<TrackedFace>) = meteringMembers(current, faces).map { it.box }

    fun meteringMembers(current: Observation, faces: List<TrackedFace>): List<TrackedFace> {
        val anchor = backgroundSource.subject ?: return emptyList()
        if (outline?.person == false) return emptyList()
        val predicted = RotationProjection(backgroundSource, current).project(anchor.center)
        return matchingFaces(anchor, predicted, faces, current.lens.fx / backgroundSource.lens.fx, groupFaceIds)
    }

    fun directFaceShift(current: Observation, faces: List<TrackedFace>, previous: TrackedShift?): TrackedShift? {
        val anchor = backgroundSource.subject ?: return null
        val projection = RotationProjection(backgroundSource, current)
        val predicted = projection.project(anchor.center)
        val zoomX = current.lens.fx / backgroundSource.lens.fx
        val zoomY = current.lens.fy / backgroundSource.lens.fy
        val matched = matchingFaces(anchor, predicted, faces, zoomX, groupFaceIds)
        val single = matched.singleOrNull()
        val box = single?.box ?: SubjectCandidates.unionOf(matched.map { it.box }) ?: return null
        val face = Uv((box.left + box.right) / 2, (box.top + box.bottom) / 2)
        val prev = previous?.takeIf { it.faceConfirmed && current.timeNs - it.timeNs in 0..500_000_000L }
        val scale = if (anchor.id >= 0 && single?.id == anchor.id && anchor.width > 0) {
            val ratio = ((box.right - box.left) / (anchor.width * zoomX)).coerceIn(0.5, 2.0)
            val yaw = kotlin.math.abs(single.headEulerAngleY ?: 0f)
            val weight = if (yaw >= 45f) 0.10 else if (yaw >= 30f) 0.30 else 0.65
            val prior = kotlin.math.ln(prev?.scale ?: 1.0)
            kotlin.math.exp(prior + weight * (kotlin.math.ln(ratio) - prior))
        } else 1.0
        val body = outline?.bounds?.let { Uv((it.left + it.right) / 2, (it.top + it.bottom) / 2) } ?: anchor.center
        val raw = Uv((face.x + (body.x - anchor.center.x) * zoomX * scale).coerceIn(0.02, 0.98),
            (face.y + (body.y - anchor.center.y) * zoomY * scale).coerceIn(0.02, 0.98))
        val center = prev?.directSubjectCenter?.let { Uv(it.x + 0.55 * (raw.x - it.x), it.y + 0.55 * (raw.y - it.y)) } ?: raw
        val projectedBody = projection.project(body)
        return TrackedShift(center.x - (projectedBody?.x ?: center.x), center.y - (projectedBody?.y ?: center.y),
            current.lens, current.timeNs, matched = true, scale = scale, faceConfirmed = true, directSubjectCenter = center,
            closeupTargetPose = aimInFace?.let {
                val aim = Uv(box.left + it.x * (box.right - box.left), box.top + it.y * (box.bottom - box.top))
                current.pose * (current.lens.lookAt(aim) * observation.lens.lookAt(Uv.CENTER).inverse())
            })
    }

    fun predictedSubjectCenter(livePose: Pose, liveLens: Lens, shift: TrackedShift?): Uv? {
        if (shift?.faceConfirmed == true && shift.directSubjectCenter != null) {
            return shift.directSubjectCenter
        }
        val trackedOutline = outline ?: return null
        val b = trackedOutline.bounds
        val c0 = Uv((b.left + b.right) / 2.0, (b.top + b.bottom) / 2.0)
        val liveObs = backgroundSource.copy(pose = livePose, lens = liveLens)
        val projected = RotationProjection(backgroundSource, liveObs).project(c0) ?: return null
        val shiftDx = if (shift != null) shift.dx * (liveLens.fx / shift.lens.fx) else 0.0
        val shiftDy = if (shift != null) shift.dy * (liveLens.fy / shift.lens.fy) else 0.0
        return Uv(projected.x + shiftDx, projected.y + shiftDy)
    }

    fun liveSubjectBounds(livePose: Pose, liveLens: Lens, shift: TrackedShift?): com.lumi.camera.vision.FaceBox? {
        val b0 = outline?.bounds ?: return null
        val center = predictedSubjectCenter(livePose, liveLens, shift) ?: return null
        val apparentScale = (shift?.scale ?: 1.0).coerceIn(0.5, 2.0)
        val w = ((b0.right - b0.left) * (liveLens.fx / backgroundSource.lens.fx) * apparentScale).coerceIn(0.05, 0.95)
        val h = ((b0.bottom - b0.top) * (liveLens.fy / backgroundSource.lens.fy) * apparentScale).coerceIn(0.05, 0.95)
        val left = (center.x - w / 2.0).coerceIn(0.0, 0.95)
        val top = (center.y - h / 2.0).coerceIn(0.0, 0.95)
        val right = (center.x + w / 2.0).coerceIn(left + 0.05, 1.0)
        val bottom = (center.y + h / 2.0).coerceIn(top + 0.05, 1.0)
        return com.lumi.camera.vision.FaceBox(left, top, right, bottom)
    }

    // Recompute the live target camera pose from the tracked subject position and current zoom.
    // Anchors back to the recommended 3D viewpoint if the photographer pitches or translates far away
    // so pitching down at clutter can never falsely merge the guidance ring.
    fun targetFor(livePose: Pose, liveLens: Lens, shift: TrackedShift?): Observation {
        if (isCloseup && shift?.faceConfirmed == true && shift.closeupTargetPose != null) {
            return observation.copy(pose = shift.closeupTargetPose)
        }
        val trackedOutline = outline ?: return observation
        val desired0 = desiredSubjectCenter ?: return observation
        val b0 = trackedOutline.bounds
        val c0 = Uv((b0.left + b0.right) / 2.0, (b0.top + b0.bottom) / 2.0)
        val w0 = (b0.right - b0.left).coerceIn(0.01, 1.0)
        val h0 = (b0.bottom - b0.top).coerceIn(0.01, 1.0)
        val zoomScale = (liveLens.fx / backgroundSource.lens.fx).coerceAtLeast(0.5)
        val apparentScale = (shift?.scale ?: 1.0).coerceIn(0.5, 2.0)
        val liveW = (w0 * zoomScale * apparentScale).coerceIn(0.01, 1.0)
        val liveH = (h0 * (liveLens.fy / backgroundSource.lens.fy) * apparentScale).coerceIn(0.01, 1.0)
        val desired = framing.desired(b0, choice, liveW, liveH, legacy = desired0)
        // When live ML Kit face tracking directly sees the locked person on screen right now
        // (even inside a turning bus/car or after the person walks), trust the live face center
        // directly instead of clamping to the old world compass heading.
        if (shift?.faceConfirmed == true) {
            val liveCenter = predictedSubjectCenter(livePose, liveLens, shift)
            if (liveCenter != null) {
                val aim = if (keptPortrait != null && shift.lens == liveLens && shift.matched) {
                    portraitKeepAim(desired, Uv(shift.dx, shift.dy), Uv(liveW, liveH), b0, keptPortrait)
                } else desired
                val targetPose = livePose * (liveLens.lookAt(liveCenter) * liveLens.lookAt(aim).inverse())
                return observation.copy(pose = targetPose, lens = liveLens)
            }
        }
        val anchorTargetPose = backgroundSource.pose * (backgroundSource.lens.lookAt(c0) * liveLens.lookAt(desired).inverse())
        val pitchDrift = kotlin.math.abs(livePose.elevationDeg(liveLens.front) - anchorTargetPose.elevationDeg(liveLens.front))
        if (pitchDrift >= MAX_VIEWPOINT_PITCH_DRIFT_DEG + 4.0) {
            return observation.copy(pose = anchorTargetPose, lens = liveLens)
        }
        val pitchFade = if (pitchDrift <= MAX_VIEWPOINT_PITCH_DRIFT_DEG - 2.0) {
            1.0
        } else {
            ((MAX_VIEWPOINT_PITCH_DRIFT_DEG + 4.0 - pitchDrift) / 6.0).coerceIn(0.0, 1.0)
        }
        val maxShift = MAX_PARALLAX_SHIFT * zoomScale
        val boundedShift = if (shift != null && pitchFade > 0.0) {
            val sx = shift.dx * (liveLens.fx / shift.lens.fx)
            val sy = shift.dy * (liveLens.fy / shift.lens.fy)
            val mag = kotlin.math.hypot(sx, sy)
            val clampRatio = if (mag > maxShift && mag > 1e-6) maxShift / mag else 1.0
            val totalRatio = clampRatio * pitchFade
            if (totalRatio < 0.999) {
                shift.copy(dx = shift.dx * totalRatio, dy = shift.dy * totalRatio)
            } else shift
        } else null
        val liveCenter = predictedSubjectCenter(livePose, liveLens, boundedShift)
        val targetPose = if (liveCenter != null) {
            livePose * (liveLens.lookAt(liveCenter) * liveLens.lookAt(desired).inverse())
        } else {
            anchorTargetPose
        }
        return observation.copy(pose = targetPose, lens = liveLens)
    }

    fun isViewpointDrifted(livePose: Pose, liveLens: Lens): Boolean {
        val trackedOutline = outline ?: return false
        val desired0 = desiredSubjectCenter ?: return false
        val b0 = trackedOutline.bounds
        val c0 = Uv((b0.left + b0.right) / 2.0, (b0.top + b0.bottom) / 2.0)
        val w0 = (b0.right - b0.left).coerceIn(0.01, 1.0)
        val h0 = (b0.bottom - b0.top).coerceIn(0.01, 1.0)
        val liveW = (w0 * (liveLens.fx / backgroundSource.lens.fx)).coerceIn(0.01, 1.0)
        val liveH = (h0 * (liveLens.fy / backgroundSource.lens.fy)).coerceIn(0.01, 1.0)
        val desired = framing.desired(b0, choice, liveW, liveH, legacy = desired0)
        val anchorTargetPose = backgroundSource.pose * (backgroundSource.lens.lookAt(c0) * liveLens.lookAt(desired).inverse())
        // The phone can start more than 12° from the suggested framing. Let the
        // photographer follow the ring all the way there before asking them to return.
        val start = backgroundSource.pose.elevationDeg(backgroundSource.lens.front)
        val target = anchorTargetPose.elevationDeg(liveLens.front)
        val current = livePose.elevationDeg(liveLens.front)
        return current < minOf(start, target) - MAX_VIEWPOINT_PITCH_DRIFT_DEG ||
            current > maxOf(start, target) + MAX_VIEWPOINT_PITCH_DRIFT_DEG
    }

    fun current(frame: SceneFrame): Observation? {
        val observation = frame.observation ?: return null
        if (outline == null) return observation
        val seen = frame.outline?.takeIf { frame.follower === outline }
        val verified = if (useOutlinePosition) seen?.position else observation.subject?.takeIf {
            seen?.mask?.contains(it.center) == true
        }
        return observation.copy(subject = verified, completeSubject = seen?.complete == true,
            matchedInterior = if (useOutlinePosition) seen?.matchedInterior == true else verified != null)
    }

    companion object {
        const val MAX_VIEWPOINT_PITCH_DRIFT_DEG = 12.0
        const val MAX_PARALLAX_SHIFT = 0.35
        const val SINGLE_FACE_NO_ID = -1
        const val GROUP_FACE_ID = -2
        const val BODY_OUTLINE_ID = -3

        fun matchingFaces(
            anchor: SubjectPosition?,
            predicted: Uv?,
            trackedFaces: List<TrackedFace>,
            lensScale: Double,
            groupFaceIds: Set<Int>,
        ): List<TrackedFace> {
            if (anchor == null || anchor.id == BODY_OUTLINE_ID) return emptyList()
            if (anchor.id == GROUP_FACE_ID) {
                if (groupFaceIds.size < 2) return emptyList()
                return groupFaceIds.map { id -> trackedFaces.singleOrNull { it.id == id } ?: return emptyList() }
            }

            val expectedWidth = (anchor.width * lensScale).coerceAtLeast(0.02)
            val face = if (anchor.id >= 0) {
                trackedFaces.singleOrNull { it.id == anchor.id }
            } else {
                trackedFaces.singleOrNull()
            } ?: return emptyList()
            val box = face.box
            val center = Uv((box.left + box.right) / 2, (box.top + box.bottom) / 2)
            val ratio = (box.right - box.left) / expectedWidth
            val plausible = if (anchor.id >= 0) {
                ratio in 0.40..2.5 && (predicted == null || center.distance(predicted) <= (0.65 * lensScale).coerceAtMost(0.95))
            } else {
                predicted != null && ratio in 0.65..1.5 && center.distance(predicted) <= expectedWidth * 0.5
            }
            return if (plausible) listOf(face) else emptyList()
        }

        fun matchLiveFace(
            anchor: SubjectPosition, predicted: Uv?, trackedFaces: List<TrackedFace>,
            lensScale: Double = 1.0, groupFaceIds: Set<Int> = emptySet(),
        ): Uv? {
            val faces = matchingFaces(anchor, predicted, trackedFaces, lensScale, groupFaceIds)
            val box = faces.singleOrNull()?.box ?: SubjectCandidates.unionOf(faces.map { it.box }) ?: return null
            return Uv((box.left + box.right) / 2, (box.top + box.bottom) / 2)
        }

        private fun groupIds(faces: List<TrackedFace>): Set<Int> =
            faces.mapNotNull { it.id }.toSet().takeIf { it.size == faces.size && it.size >= 2 }.orEmpty()

        fun from(frame: SceneFrame): RememberedComposition? {
            val observation = frame.observation ?: return null
            val background = frame.background ?: return null
            val face = frame.box ?: return null
            if (observation.subject == null) return null
            return RememberedComposition(frame.geometry, observation, observation, background.record(face),
                groupFaceIds = groupIds(frame.trackedFaces))
        }

        fun remembered(frame: SceneFrame): RememberedComposition? {
            val observation = frame.observation ?: return null
            val face = frame.faces.singleOrNull()
            val anchor = observation.subject ?: face?.let {
                SubjectPosition(frame.trackedFaces.singleOrNull()?.id ?: SINGLE_FACE_NO_ID,
                    Uv((it.left + it.right) / 2, (it.top + it.bottom) / 2), it.right - it.left)
            }
            val source = observation.copy(subject = anchor)
            return RememberedComposition(frame.geometry, source, source, emptyList(),
                groupFaceIds = groupIds(frame.trackedFaces), poseOnly = anchor == null && frame.faces.isEmpty())
        }

        fun closeup(frame: SceneFrame, aimUv: Uv, targetZoom: Float, currentZoom: Float = 1f,
            lockedFace: TrackedFace? = null): RememberedComposition? {
            if (lockedFace != null && lockedFace.id == null) return null
            val observed = frame.observation ?: return null
            val source = if (lockedFace != null) observed.copy(subject = SubjectPosition(
                lockedFace.id ?: SINGLE_FACE_NO_ID, lockedFace.box.center, lockedFace.box.right - lockedFace.box.left)) else observed
            val zoomed = source.lens.copy(fx = source.lens.fx * targetZoom/currentZoom, fy = source.lens.fy * targetZoom/currentZoom)
            val targetPose = source.pose * (source.lens.lookAt(aimUv) * zoomed.lookAt(Uv.CENTER).inverse())
            val targetObs = source.copy(pose = targetPose, lens = zoomed)
            return RememberedComposition(
                geometry = frame.geometry,
                observation = targetObs,
                backgroundSource = source,
                marks = emptyList(),
                recommendedZoom = targetZoom,
                aimInFace = lockedFace?.box?.let { Uv((aimUv.x - it.left) / (it.right - it.left),
                    (aimUv.y - it.top) / (it.bottom - it.top)) },
                groupFaceIds = groupIds(frame.trackedFaces),
            )
        }

        fun recommended(
            frame: SceneFrame,
            recommendation: Recommendation,
            selectedOutline: SubjectOutline?,
            currentZoom: Float = 1f,
        ): PlanResult<RememberedComposition> {
            val observation = frame.observation ?: return PlanResult.Rejected(PlanProblem.FRAME_UNAVAILABLE)
            val selected = recommendation.subject
            val outline = selectedOutline ?: return PlanResult.Rejected(PlanProblem.UNCONFIRMED_OUTLINE)
            if (!recommendation.isOfflineBaseline && recommendation.candidate == null &&
                !outline.confirmsFreeSubject(selected, frame)) return PlanResult.Rejected(PlanProblem.UNCONFIRMED_OUTLINE)
            var groupFaceIds = emptySet<Int>()
            val candidate = recommendation.candidate
            val bodyOnly = candidate?.detectedBody == true && !candidate.isGroup && candidate.associatedFace == null
            val matchedFace = if (selected.person && !bodyOnly) {
                val candidatesInFrame = if (frame.trackedFaces.isNotEmpty()) {
                    frame.trackedFaces
                } else {
                    frame.faces.map { com.lumi.camera.vision.TrackedFace(null, it) }
                }
                val insideOutline = candidatesInFrame.filter { tf ->
                    val c = Uv((tf.box.left + tf.box.right) / 2.0, (tf.box.top + tf.box.bottom) / 2.0)
                    outline.containsAtCapture(c)
                }
                val insideSelection = if (candidate?.isGroup == true) {
                    candidatesInFrame.filter { tf -> candidate.members.any { it.matchesFace(tf) } }
                } else if (candidate?.associatedFace != null) {
                    candidatesInFrame.filter(candidate::matchesFace)
                } else if (insideOutline.isNotEmpty()) insideOutline else candidatesInFrame.filter { tf ->
                    val c = Uv((tf.box.left + tf.box.right) / 2.0, (tf.box.top + tf.box.bottom) / 2.0)
                    selected.contains(c)
                }
                when {
                    candidate?.isGroup == true && (insideSelection.size < 2 || insideSelection.size != candidate.members.size) -> null
                    insideSelection.size == 1 -> {
                        val tf = insideSelection.first()
                        com.lumi.camera.guidance.SubjectPosition(
                            id = tf.id ?: SINGLE_FACE_NO_ID,
                            center = Uv((tf.box.left + tf.box.right) / 2.0, (tf.box.top + tf.box.bottom) / 2.0),
                            width = (tf.box.right - tf.box.left).coerceAtLeast(0.01),
                        )
                    }
                    insideSelection.size >= 2 -> {
                        groupFaceIds = groupIds(insideSelection)
                        val u = SubjectCandidates.unionOf(insideSelection.map { it.box })
                        u?.let {
                            com.lumi.camera.guidance.SubjectPosition(
                                id = GROUP_FACE_ID,
                                center = Uv((it.left + it.right) / 2.0, (it.top + it.bottom) / 2.0),
                                width = (it.right - it.left).coerceAtLeast(0.01),
                            )
                        }
                    }
                    candidatesInFrame.isEmpty() && candidate?.associatedFace == null -> observation.subject?.takeIf { outline.containsAtCapture(it.center) }
                    else -> null
                }
            } else null
            val measuredBox = outline.bounds
            val bodyCenter = Uv((measuredBox.left + measuredBox.right) / 2, (measuredBox.top + measuredBox.bottom) / 2)
            val anchor = matchedFace ?: when {
                !selected.person -> outline.sourceSubject
                candidate?.isGroup == true && candidate.members.size >= 2 && candidate.members.all { member ->
                    member.hasPersonEvidence(frame) && outline.containsAtCapture(member.seed)
                } -> SubjectPosition(GROUP_FACE_ID, bodyCenter, measuredBox.right - measuredBox.left)
                outline.person && bodyOnly && candidate?.trustedBody == true && selected.contains(bodyCenter) ->
                    outline.sourceSubject.copy(id = BODY_OUTLINE_ID, center = bodyCenter)
                else -> return PlanResult.Rejected(PlanProblem.UNCONFIRMED_FACE)
            }
            val source = observation.copy(subject = anchor)
            val effectivePlan = if (recommendation.choice != null) recommendation.withAnchors(frame,outline).withMeasuredBounds(outline.bounds, currentZoom = currentZoom, source = source) else recommendation
            val box = if (matchedFace != null && frame.faces.size == 1 && frame.box != null) frame.box else outline.bounds
            val clipped = PlanResult.Rejected(PlanProblem.SUBJECT_CROPPED)
            val target = effectivePlan.targetFrom(source, box, currentZoom, compositionBounds = outline.bounds) ?: return clipped
            if (selected.person && effectivePlan.targetFrom(source, outline.bounds, currentZoom) == null) return clipped
            // The model selects an instance with a loose polygon. Its padding can leave
            // the view while every measured pixel of a fully outlined object stays inside.
            if (effectivePlan.aimPoint != Uv.CENTER && (selected.person || !outline.hasFullCaptureContour)) {
                val projection = RotationProjection(source, target)
                if (selected.outline.any {
                    val point = projection.project(it)
                    point == null || point.x !in 0.0..1.0 || point.y !in 0.0..1.0
                }) return clipped
            }
            val marks = frame.background?.record(outline.bounds, wholeSubject = true).orEmpty()
            val ob = outline.bounds
            val c0 = Uv((ob.left + ob.right) / 2.0, (ob.top + ob.bottom) / 2.0)
            val desired0 = Uv(c0.x - (effectivePlan.aimPoint.x - 0.5), c0.y - (effectivePlan.aimPoint.y - 0.5))
            return PlanResult.Accepted(RememberedComposition(frame.geometry, target, source, marks,
                outline, useOutlinePosition = matchedFace == null, choice = effectivePlan.choice,
                desiredSubjectCenter = desired0, recommendedZoom = effectivePlan.suggestedZoom,
                directorCue = effectivePlan.directorCue, stepDirection = effectivePlan.stepDirection,
                referenceGuidance = effectivePlan.referenceGuidance,
                poseSilhouette = effectivePlan.poseSilhouette,
                isOfflineBaseline = effectivePlan.isOfflineBaseline,
                poseScene = effectivePlan.poseScene,
                poseGender = effectivePlan.poseGender,
                poseOptions = effectivePlan.poseOptions, groupFaceIds = groupFaceIds, fullBody = candidate?.legs?.supportsFullBody == true,
                framing = effectivePlan.framing, sourceZoom = currentZoom))
        }
    }
}
