package com.lumi.camera.shotplan

import com.lumi.camera.filter.AiFilterSuggestion
import com.lumi.camera.guidance.Observation
import com.lumi.camera.guidance.RotationProjection
import com.lumi.camera.guidance.StepDirection
import com.lumi.camera.guidance.Uv
import com.lumi.camera.guidance.Lens
import com.lumi.camera.guidance.Pose
import com.lumi.camera.vision.*

internal enum class PlanProblem(val notice: String) {
    INCOMPLETE("模型只返回了主体，构图未返回完整"),
    INVALID_FIELDS("模型返回的构图格式有误"),
    INVALID_OUTLINE("模型未给出可用的主体轮廓"),
    INVALID_AIM("模型给出的取景中心无效"),
    CONFLICTING_AIM("模型给出的两个取景位置不一致"),
    LOW_CONFIDENCE("模型对这次构图把握不足"),
    UNCONFIRMED_OUTLINE("主体边缘暂未确认"),
    UNCONFIRMED_FACE("尚未确认所选人物的脸部"),
    FRAME_UNAVAILABLE("推荐画面的取景信息不完整"),
    SUBJECT_CROPPED("推荐角度会裁掉主体"),
}

internal sealed interface PlanResult<out T> {
    data class Accepted<T>(val value: T) : PlanResult<T>
    data class Rejected(val problem: PlanProblem) : PlanResult<Nothing>
}

internal data class Recommendation(
    val aimPoint: Uv,
    val confidence: Double,
    val alreadyGood: Boolean,
    val reason: String,
    val subject: SelectedSubject,
    val choice: CompositionChoice? = null,
    val suggestedZoom: Float? = null,
    val candidate: SubjectCandidate? = null,
    val directorCue: DirectorCue? = null,
    val stepDirection: StepDirection? = null,
    val exposureSuggestion: AiExposureSuggestion? = null,
    val referenceGuidance: ReferenceGuidance? = null,
    val filterSuggestion: AiFilterSuggestion? = null,
    val poseSilhouette: PoseSilhouette? = null,
    val isOfflineBaseline: Boolean = false,
    val poseScene: PoseScene? = null,
    val poseGender: PoseSubjectGroup? = null,
    val poseOptions: List<AiPoseOption> = emptyList(),
    val framing: FramingGeometry = FramingGeometry(anchors = FramingAnchors.from(candidate, CaptureAxes())),
) {
    val candidateId get() = candidate?.id

    fun withAnchors(frame: SceneFrame, outline: SubjectOutline, autoPortrait: Boolean = false): Recommendation {
        val axes = frame.axes
        val inside = frame.faces.filter { subject.contains(it.center) }
        val locked = candidate?.associatedFace ?: inside.singleOrNull()
        val anchors = when {
            subject.person && candidate == null && inside.size >= 2 -> FramingAnchors(ShotScale.GROUP,
                required = (inside + subject.bounds).map(axes::box))
            subject.person && framing.anchors?.face == null && candidate?.isGroup != true && locked != null &&
                candidate?.detectedBody != true -> FramingAnchors(ShotScale.HALF_BODY, axes.box(locked),
                    required = listOf(axes.box(locked), axes.box(subject.bounds)))
            !subject.person && candidate == null && choice == CompositionChoice.LEADING_FRAME -> {
                val horizon = frame.pixels?.let { horizonLine(it,axes) }
                FramingAnchors(ShotScale.SCENERY, focalPoint = horizon?.let { Uv(axes.box(outline.bounds).center.x,it) })
            }
            !subject.person && outline.measuredCentroid != null -> FramingAnchors(ShotScale.STILL_LIFE,
                focalPoint = outline.measuredCentroid?.let(axes::point))
            else -> framing.anchors
        }
        val scene = if (autoPortrait && choice in setOf(CompositionChoice.KEEP, CompositionChoice.SCENIC_PORTRAIT))
            portraitBackdrop(frame, candidate, axes.box(outline.bounds)) else null
        return copy(framing = FramingGeometry(axes, if (scene != null) anchors?.copy(scenicCenter = scene) else anchors))
    }

    fun withMeasuredBounds(
        bounds: FaceBox,
        autoPortrait: Boolean = false,
        currentZoom: Float = 1f,
        zoomStops: List<Float> = emptyList(),
        source: Observation = Observation(0, Pose(1.0,0.0,0.0,0.0), Lens(1.0,1.0,0.5,0.5), null),
        preferredChoice: CompositionChoice? = null,
    ): Recommendation {
        val requested = preferredChoice ?: choice ?: return this
        val selected = when {
            !subject.person && requested in setOf(CompositionChoice.GROUP_BALANCE, CompositionChoice.SCENIC_PORTRAIT) -> CompositionChoice.CENTER
            requested == CompositionChoice.GROUP_BALANCE && candidate?.associatedFace != null && !candidate.isGroup -> CompositionChoice.CENTER
            else -> requested.withBodyEvidence(subject.person, candidate?.legs?.supportsFullBody == true)
        }
        val photo = framing.axes.box(bounds)
        val w = photo.right - photo.left
        val h = photo.bottom - photo.top
        val keepScene = selected == CompositionChoice.KEEP && framing.anchors?.scenicCenter != null
        val small = autoPortrait && !keepScene && selected != CompositionChoice.SCENIC_PORTRAIT &&
            candidate?.isGroup != true && subject.person && OnDeviceCompositionAdvisor.isSmallPortrait(w, h)
        val balanced = if (small) OnDeviceCompositionAdvisor.smallPortraitFraming(photo) else null
        var final = if (balanced != null && framing.axes.point(framing.desired(bounds, selected)).y > photo.center.y)
            balanced else selected
        if (!framing.safe(source, bounds, final, 1.0)) final = CompositionChoice.KEEP
        val zoom = (if (small) OnDeviceCompositionAdvisor.safePortraitZoom(w,h,currentZoom,zoomStops) else suggestedZoom)
            ?.takeIf { (final != CompositionChoice.SCENIC_PORTRAIT || it <= currentZoom) &&
                currentZoom > 0 && framing.safe(source, bounds, final, (it/currentZoom).toDouble()) }
        val aim = framing.aim(bounds, final)
        val changed = final != choice
        return copy(aimPoint = aim, alreadyGood = aim == Uv.CENTER, choice = final, suggestedZoom = zoom,
            reason = if (changed) final.label else reason, directorCue = directorCue.takeUnless { changed },
            stepDirection = stepDirection.takeUnless { changed }, referenceGuidance = referenceGuidance.takeUnless { changed },
            poseSilhouette = if (changed) PoseSilhouette.inferForPortrait(final, if (candidate?.isGroup == true) 2 else 1, subject.person) else poseSilhouette,
            poseOptions = if (changed) emptyList() else poseOptions)
    }

    val caption: String = run {
        val named = when {
            subject.name in reason -> reason
            "主体" in reason -> reason.replace("主体", subject.name)
            else -> subject.name + "·" + reason
        }
        if (named.codePointCount(0, named.length) <= 10) named else {
            val clause = named.takeWhile { it !in "，。；！？、,;.!?" }.trim()
            if (subject.name in clause && clause.codePointCount(0, clause.length) <= 10) clause
            else {
                val short = named.substring(0, named.offsetByCodePoints(0, 9))
                if (subject.name in short) "$short…" else {
                    val withNameFirst = subject.name + "·" + named.substringBefore(subject.name)
                    withNameFirst.substring(0, withNameFirst.offsetByCodePoints(0, 9)) + "…"
                }
            }
        }
    }

    companion object {
        // Android JsonReader also accepts e.g. TRUE and non-JSON string escapes in strict mode.
        private val jsonToken = java.util.regex.Pattern.compile(
            """[ \t\r\n]+|[{}\[\],:]|true|false|null|-?(?:0|[1-9][0-9]*)(?:\.[0-9]+)?(?:[eE][+-]?[0-9]+)?|(?:"(?:[^"\\\x00-\x1f]++|\\(?:["\\/bfnrt]|u[0-9a-fA-F]{4}))*+")""")

        private val candidateAllowedKeys = setOf("candidate", "subject", "choice", "reason", "name", "zoom", "confidence", "focus", "tip", "step", "exposure", "pose_cue", "pose_options", "beyond_tip", "filter", "pose_silhouette", "pose_scene", "pose_gender")
        private val choiceAllowedKeys = setOf("subject", "choice", "confidence", "reason", "zoom", "focus", "tip", "step", "exposure", "pose_cue", "pose_options", "beyond_tip", "filter", "pose_silhouette", "pose_scene", "pose_gender")

        fun offline(
            aimPoint: Uv,
            reason: String,
            subject: SelectedSubject,
            choice: CompositionChoice,
            suggestedZoom: Float? = null,
            directorCue: DirectorCue? = null,
            poseSilhouette: PoseSilhouette? = null,
            candidate: SubjectCandidate? = null,
        ): Recommendation = Recommendation(
            aimPoint = aimPoint,
            confidence = 0.85,
            alreadyGood = aimPoint == Uv.CENTER,
            reason = reason,
            subject = subject,
            choice = choice,
            suggestedZoom = suggestedZoom,
            directorCue = directorCue,
            poseSilhouette = poseSilhouette,
            isOfflineBaseline = true,
            candidate = candidate,
        )

        fun hasJsonTokens(text: String): Boolean = checkedJsonTokens(text, allowWideFieldComma = false) != null

        internal fun checkedJsonTokens(text: String, allowWideFieldComma: Boolean): String? {
            if (text.length > 8192 || !text.trimStart().startsWith('{')) return null
            val tokens = jsonToken.matcher(text)
            var corrected: StringBuilder? = null
            var end = 0
            while (tokens.find()) {
                if (tokens.start() != end) {
                    // Only between a complete string and the next quoted key. Never edit a string's contents.
                    if (!allowWideFieldComma || tokens.start() != end + 1 || text[end] != '，' ||
                        text.getOrNull(end - 1) != '"' || text[tokens.start()] != '"' ||
                        text.getOrNull(tokens.end()) != ':') return null
                    if (corrected == null) corrected = StringBuilder(text)
                    corrected[end] = ','
                }
                end = tokens.end()
            }
            if (end != text.length) return null
            return corrected?.toString() ?: text
        }

        private fun filterSafeZoomSuggestion(
            suggestedZoom: Float?,
            currentZoom: Float,
            bounds: FaceBox,
        ): Float? {
            if (suggestedZoom == null) return null
            if (currentZoom <= 0 || !currentZoom.isFinite()) return null
            val factor = (suggestedZoom / currentZoom).toDouble()
            if ((bounds.right-bounds.left)*factor > 1.0 || (bounds.bottom-bounds.top)*factor > .96) return null
            return suggestedZoom
        }

        private fun parseValidReason(raw: Any?): String? {
            val reason = (raw as? String)?.trim() ?: return null
            if (reason.isEmpty() || reason.length > 80 ||
                reason.any { it.isISOControl() || it == '\u2028' || it == '\u2029' }) return null
            return reason
        }

        private fun parseCandidateId(raw: Any?): Int? {
            val num = (raw as? Number)?.toDouble() ?: return null
            if (!num.isFinite() || num != num.toInt().toDouble()) return null
            return num.toInt()
        }

        private fun isReasonableFreeBox(box: FaceBox): Boolean {
            val w = box.right - box.left
            val h = box.bottom - box.top
            val area = w * h
            return w >= 0.04 && h >= 0.04 && area in 0.008..0.92
        }

        fun evaluateCandidate(
            fields: Map<String, Any?>,
            candidates: List<SubjectCandidate>,
            zoomStops: List<Float> = emptyList(),
            currentZoom: Float = 1f,
        ): PlanResult<Recommendation> {
            val malformed = PlanResult.Rejected(PlanProblem.INVALID_FIELDS)
            if (candidates.isEmpty() || !fields.keys.all { it in candidateAllowedKeys }) return malformed
            if ("candidate" !in fields || "choice" !in fields || "reason" !in fields) return malformed
            val id = parseCandidateId(fields["candidate"]) ?: return malformed
            val requestedChoice = CompositionChoice.parse(fields["choice"]) ?: return malformed
            val reason = parseValidReason(fields["reason"]) ?: return malformed
            val nameOverride = fields["name"]?.let { it as? String ?: return malformed }
            val confidence = if ("confidence" in fields && fields["confidence"] != null) {
                (fields["confidence"] as? Number)?.toDouble()?.takeIf { it in 0.0..1.0 } ?: return malformed
            } else 1.0
            val target = SubjectCandidates.framingSubject(candidates)
            if (target?.syntheticTap == true || confidence < 0.40 || (target != null && id != target.id)) {
                return PlanResult.Rejected(PlanProblem.LOW_CONFIDENCE)
            }
            val subject: SelectedSubject
            val candidate: SubjectCandidate?
            if (id == 0) {
                val parsedFree = SelectedSubject.parse(fields["subject"])
                if (parsedFree != null && isReasonableFreeBox(parsedFree.bounds)) {
                    candidate = SubjectCandidates.matchingGroup(parsedFree, candidates)
                    subject = candidate?.toSelectedSubject() ?: parsedFree
                } else {
                    // Guardrail: invalid/hallucinated free box falls back to the top on-device candidate.
                    val fallback = candidates.first()
                    val local = fallback.toSelectedSubject()
                    return PlanResult.Accepted(offline(Uv.CENTER, CompositionChoice.KEEP.label, local,
                        CompositionChoice.KEEP, candidate = fallback))
                }
            } else {
                val picked = candidates.firstOrNull { it.id == id } ?: return malformed
                subject = picked.toSelectedSubject(nameOverride)
                candidate = picked
            }
            val choice = requestedChoice.withBodyEvidence(subject.person, candidate?.legs?.supportsFullBody == true)
            val rawSuggestedZoom = SubjectCandidates.resolveSuggestedZoom(fields["zoom"], zoomStops, currentZoom)
            val directorCue = DirectorCue.parse(fields["focus"], fields["tip"]).takeIf { choice == requestedChoice }
            val stepDirection = StepDirection.parse(fields["step"]).takeIf { requestedChoice == choice }
            val exposureSuggestion = AiExposureSuggestion.parse(fields["exposure"])
            val referenceGuidance = ReferenceGuidance.parse(fields["pose_cue"], fields["beyond_tip"]).takeIf { requestedChoice == choice }
            val filterSuggestion = AiFilterSuggestion.parse(fields["filter"])
            val poseScene = PoseScene.parse(fields["pose_scene"])
            val poseGender = PoseSubjectGroup.parse(fields["pose_gender"])
            val suggestedZoom = filterSafeZoomSuggestion(rawSuggestedZoom, currentZoom,
                // A face-only detection has an estimated torso. The measured outline is checked again
                // against the real lens before guidance. KEEP must fit the whole current framing.
                candidate?.associatedFace?.takeUnless { candidate.detectedBody || choice == CompositionChoice.KEEP } ?: subject.bounds)
            val poseSilhouette = PoseSilhouette.parse(fields["pose_silhouette"]).takeIf { choice == requestedChoice }
                ?: PoseSilhouette.inferForPortrait(choice, faceCount = candidate?.members.orEmpty().size, isPerson = subject.person)
            val poseOptions = PoseDirectorProtocol.parseOptionsList(
                fields["pose_options"],
                poseGender ?: PoseSubjectGroup.FEMALE,
            )
            val aim = CompositionChoice.aimPointFor(subject.bounds, choice)
            return PlanResult.Accepted(
                Recommendation(
                    aim, confidence, aim == Uv.CENTER, if (choice == requestedChoice) reason else if (subject.person) "半身居中" else choice.label, subject, choice, suggestedZoom,
                    candidate = candidate, directorCue = directorCue, stepDirection = stepDirection,
                    exposureSuggestion = exposureSuggestion, referenceGuidance = referenceGuidance,
                    filterSuggestion = filterSuggestion, poseSilhouette = poseSilhouette,
                    poseScene = poseScene, poseGender = poseGender, poseOptions = poseOptions.takeIf { requestedChoice == choice }.orEmpty(),
                ),
            )
        }

        fun evaluate(
            fields: Map<String, Any?>,
            subject: SelectedSubject?,
            zoomStops: List<Float> = emptyList(),
            currentZoom: Float = 1f,
        ): PlanResult<Recommendation> {
            val malformed = PlanResult.Rejected(PlanProblem.INVALID_FIELDS)
            if (fields.keys.all { it in choiceAllowedKeys } &&
                setOf("subject", "choice", "confidence", "reason").all { it in fields }) {
                if (subject == null) return PlanResult.Rejected(PlanProblem.INVALID_OUTLINE)
                val requestedChoice = CompositionChoice.parse(fields["choice"]) ?: return malformed
                val choice = requestedChoice.withBodyEvidence(subject.person, fullBody = false)
                val confidence = (fields["confidence"] as? Number)?.toDouble() ?: return malformed
                val reason = parseValidReason(fields["reason"]) ?: return malformed
                if (confidence !in 0.0..1.0) return malformed
                if (confidence < 0.70) return PlanResult.Rejected(PlanProblem.LOW_CONFIDENCE)
                val suggestedZoom = filterSafeZoomSuggestion(
                    SubjectCandidates.resolveSuggestedZoom(fields["zoom"], zoomStops, currentZoom),
                    currentZoom,
                    subject.bounds,
                )
                val directorCue = DirectorCue.parse(fields["focus"], fields["tip"]).takeIf { requestedChoice == choice }
                val stepDirection = StepDirection.parse(fields["step"]).takeIf { requestedChoice == choice }
                val exposureSuggestion = AiExposureSuggestion.parse(fields["exposure"])
                val referenceGuidance = ReferenceGuidance.parse(fields["pose_cue"], fields["beyond_tip"]).takeIf { requestedChoice == choice }
                val filterSuggestion = AiFilterSuggestion.parse(fields["filter"])
                val poseScene = PoseScene.parse(fields["pose_scene"])
                val poseGender = PoseSubjectGroup.parse(fields["pose_gender"])
                val poseSilhouette = PoseSilhouette.parse(fields["pose_silhouette"]).takeIf { requestedChoice == choice }
                    ?: PoseSilhouette.inferForPortrait(choice, faceCount = if (subject.person) 1 else 0, isPerson = subject.person)
                val poseOptions = PoseDirectorProtocol.parseOptionsList(
                    fields["pose_options"],
                    poseGender ?: PoseSubjectGroup.FEMALE,
                )
                val aim = CompositionChoice.aimPointFor(subject.bounds, choice)
                return PlanResult.Accepted(
                    Recommendation(
                        aim, confidence, aim == Uv.CENTER, if (choice == requestedChoice) reason else if (subject.person) "半身居中" else choice.label, subject, choice, suggestedZoom,
                        directorCue = directorCue, stepDirection = stepDirection,
                        exposureSuggestion = exposureSuggestion, referenceGuidance = referenceGuidance,
                        filterSuggestion = filterSuggestion, poseSilhouette = poseSilhouette,
                        poseScene = poseScene, poseGender = poseGender, poseOptions = poseOptions.takeIf { requestedChoice == choice }.orEmpty(),
                    ),
                )
            }
            if (fields.keys != setOf("aimPoint", "confidence", "alreadyGood", "reason", "subject")) return malformed
            if (subject == null) return PlanResult.Rejected(PlanProblem.INVALID_OUTLINE)
            val aim = fields["aimPoint"] as? Map<*, *> ?: return malformed
            if (aim.keys != setOf("x", "y")) return malformed
            val x = (aim["x"] as? Number)?.toDouble() ?: return malformed
            val y = (aim["y"] as? Number)?.toDouble() ?: return malformed
            val confidence = (fields["confidence"] as? Number)?.toDouble() ?: return malformed
            val good = fields["alreadyGood"] as? Boolean ?: return malformed
            val reason = parseValidReason(fields["reason"]) ?: return malformed
            if (confidence !in 0.0..1.0) return malformed
            if (x !in 0.0..1.0 || y !in 0.0..1.0) return PlanResult.Rejected(PlanProblem.INVALID_AIM)
            if (good && (x != 0.5 || y != 0.5)) return PlanResult.Rejected(PlanProblem.CONFLICTING_AIM)
            if (confidence < 0.70) return PlanResult.Rejected(PlanProblem.LOW_CONFIDENCE)
            return PlanResult.Accepted(Recommendation(Uv(x, y), confidence, good, reason, subject))
        }
    }

    fun targetFrom(source: Observation, box: FaceBox, currentZoom: Float = 1f, compositionBounds: FaceBox = box): Observation? {
        val face = source.subject ?: return null
        if (box.left !in 0.0..1.0 || box.right !in 0.0..1.0 || box.top !in 0.0..1.0 ||
            box.bottom !in 0.0..1.0 || box.left >= box.right || box.top >= box.bottom) return null
        val factor = suggestedZoom?.let { (it / currentZoom).toDouble() } ?: 1.0
        if (!factor.isFinite() || factor <= 0) return null
        if (aimPoint == Uv.CENTER && factor == 1.0) return source
        val final = framing.target(source, compositionBounds, choice, factor, aimPoint)
        if (!framing.permitted(source, final, box, factor != 1.0)) return null
        // Guidance starts at the current focal length. The live ring recomputes this same
        // target with the actual lens when the photographer accepts the zoom.
        val target = framing.target(source, compositionBounds, choice, 1.0, aimPoint)
        val projection = RotationProjection(source, target)
        val center = projection.project(face.center) ?: return null
        val corners = box.corners.map { projection.project(it) ?: return null }.bounds()
        return target.copy(subject = face.copy(center = center, width = corners.right - corners.left))
    }
}

// An identified subject can survive a rejected composition, but can never confer readiness.
internal data class ModelReply(
    val name: String,
    val subject: SelectedSubject?,
    val decision: PlanResult<Recommendation>,
    val rawContent: String = "",
    val rawAimPoint: Uv? = null,
    val rawChoice: CompositionChoice? = null,
    val candidateId: Int? = null,
    val suggestedZoom: Float? = null,
    val usedFallback: Boolean = false,
) {
    // A redraw can match a group. Only an invalid redraw substituted the offline default.
    val unconfirmedFallback: Boolean
        get() = usedFallback && (decision as? PlanResult.Accepted)?.value?.isOfflineBaseline == true

    fun toPreview(axes: CaptureAxes, candidates: List<SubjectCandidate>): ModelReply {
        val inverse = axes.inverse
        val candidate = candidates.firstOrNull { it.id == candidateId }
        val mapped = subject?.map(inverse)
        val accepted = (decision as? PlanResult.Accepted)?.value
        val framing = FramingGeometry(axes, FramingAnchors.from(candidate, axes)
            ?: if (mapped?.person == true) FramingAnchors(ShotScale.HALF_BODY) else null)
        return copy(subject = mapped, rawAimPoint = rawAimPoint?.let(inverse::point),
            decision = if (accepted == null || mapped == null) decision else PlanResult.Accepted(accepted.copy(
                subject = mapped, candidate = candidate, aimPoint = inverse.point(accepted.aimPoint), framing = framing)))
    }

    companion object {
        fun from(
            fields: Map<String, Any?>,
            complete: Boolean,
            rawContent: String = "",
            candidates: List<SubjectCandidate> = emptyList(),
            zoomStops: List<Float> = emptyList(),
            currentZoom: Float = 1f,
        ): ModelReply? {
            if ("candidate" in fields && candidates.isNotEmpty()) {
                val id = (fields["candidate"] as? Number)?.toDouble()
                    ?.takeIf { it.isFinite() && it == it.toInt().toDouble() }?.toInt()
                val picked = id?.let { cid -> candidates.firstOrNull { it.id == cid } }
                val nameOverride = fields["name"] as? String
                val decision = if (complete) {
                    Recommendation.evaluateCandidate(fields, candidates, zoomStops, currentZoom)
                } else {
                    PlanResult.Rejected(PlanProblem.INCOMPLETE)
                }
                val acceptedSubject = (decision as? PlanResult.Accepted)?.value?.subject
                val subject = acceptedSubject ?: picked?.toSelectedSubject(nameOverride)
                val choice = CompositionChoice.parse(fields["choice"])
                val suggestedZoom = SubjectCandidates.resolveSuggestedZoom(fields["zoom"], zoomStops, currentZoom)
                val rawAim = if (choice != null && subject != null) CompositionChoice.aimPointFor(subject.bounds, choice) else null
                return ModelReply(
                    name = subject?.name ?: picked?.label ?: "主体",
                    subject = subject,
                    decision = decision,
                    rawContent = rawContent,
                    rawAimPoint = rawAim,
                    rawChoice = choice,
                    candidateId = (decision as? PlanResult.Accepted)?.value?.candidateId ?: id?.takeIf { it != 0 },
                    suggestedZoom = suggestedZoom,
                    usedFallback = id == 0,
                )
            }

            val name = SelectedSubject.nameOf(fields["subject"]) ?: return null
            val subject = SelectedSubject.parse(fields["subject"])
            val decision = if (SubjectCandidates.framingSubject(candidates) != null) {
                PlanResult.Rejected(PlanProblem.UNCONFIRMED_OUTLINE)
            } else if (complete) {
                Recommendation.evaluate(fields, subject, zoomStops, currentZoom)
            } else {
                PlanResult.Rejected(PlanProblem.INCOMPLETE)
            }
            val choice = CompositionChoice.parse(fields["choice"])
            val suggestedZoom = SubjectCandidates.resolveSuggestedZoom(fields["zoom"], zoomStops, currentZoom)
            val rawAim = (fields["aimPoint"] as? Map<*, *>)?.let { aim ->
                val x = (aim["x"] as? Number)?.toDouble()
                val y = (aim["y"] as? Number)?.toDouble()
                if (x != null && y != null && x.isFinite() && y.isFinite()) Uv(x, y) else null
            } ?: if (choice != null && subject != null) CompositionChoice.aimPointFor(subject.bounds, choice) else null
            return ModelReply(
                name = name,
                subject = subject,
                decision = decision,
                rawContent = rawContent,
                rawAimPoint = rawAim,
                rawChoice = choice,
                candidateId = null,
                suggestedZoom = suggestedZoom,
                usedFallback = true,
            )
        }
    }
}
