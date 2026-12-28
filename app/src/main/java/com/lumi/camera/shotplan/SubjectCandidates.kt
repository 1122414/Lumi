package com.lumi.camera.shotplan

import com.lumi.camera.vision.LowerBodyEvidence
import com.lumi.camera.guidance.Observation
import com.lumi.camera.guidance.RotationGuidance
import com.lumi.camera.guidance.RotationProjection
import com.lumi.camera.camera.FrameGeometry
import com.lumi.camera.vision.SceneFrame
import com.lumi.camera.guidance.Uv
import com.lumi.camera.vision.DetectedObject
import com.lumi.camera.vision.ForegroundMask
import com.lumi.camera.vision.TrackedFace
import com.lumi.camera.vision.FaceBox
import com.lumi.camera.vision.center
import java.util.Locale
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

internal data class SubjectCandidate(
    val id: Int,
    val label: String,
    val person: Boolean,
    val box: FaceBox,
    val seed: Uv,
    val isGroup: Boolean = false,
    val userPicked: Boolean = false,
    val syntheticTap: Boolean = false,
    val confidence: Float = 1f,
    val detectedBody: Boolean = false,
    val associatedFace: FaceBox? = null,
    val legs: LowerBodyEvidence? = null,
    val headEulerAngleY: Float? = null,
    val associatedTrackingId: Int? = null,
    val members: List<SubjectCandidate> = emptyList(),
    val foregroundPortrait: Boolean = false,
) {
    val trustedBody get() = person && detectedBody && !syntheticTap && confidence >= SubjectCandidates.MIN_BODY_CONFIDENCE

    // Don't name a weak category more specifically than an anonymous object.
    // Keep the raw label for instance matching and detector reconfirmation.
    val displayLabel get() = if (!person && !syntheticTap && confidence < 0.50f) "前景主体" else label

    val badgeLabel get() = if (userPicked) "${id}★" else id.toString()

    fun matchesFace(face: TrackedFace) = associatedFace == face.box &&
        (associatedTrackingId == null || associatedTrackingId == face.id)

    fun hasPersonEvidence(frame: SceneFrame): Boolean = when {
        associatedFace == null -> trustedBody
        frame.trackedFaces.isNotEmpty() -> frame.trackedFaces.any(::matchesFace)
        else -> associatedTrackingId == null && associatedFace in frame.faces
    }

    fun toSelectedSubject(nameOverride: String? = null): SelectedSubject {
        val cleanName = nameOverride?.trim()?.takeIf {
            it.codePointCount(0, it.length) in 1..6 && it.all(Char::isLetterOrDigit) &&
                it !in setOf("主体", "物体", "对象")
        } ?: displayLabel
        return SelectedSubject.fromBox(cleanName, person, box, seed)
    }
}

// A full-frame mask may describe the background. For an identified closeup,
// keep using the face if the body mask failed, or a pose box cuts into the face.
internal fun Recommendation.closeupFallback(frame: SceneFrame, missingOutline: Boolean): Recommendation? {
    val person = candidate ?: return null
    if (!isOfflineBaseline || !person.person || person.syntheticTap || person.isGroup ||
        person.associatedTrackingId == null || person.legs?.supportsFullBody == true) return null
    val face = frame.trackedFaces.singleOrNull()?.takeIf(person::matchesFace)?.box ?: return null
    val upright = frame.axes.box(face)
    if (upright.bottom - upright.top < .22 || face.left <= 0 || face.right >= 1 ||
        face.top <= 0 || face.bottom >= 1) return null

    val body = person.box
    val wideFace = upright.right - upright.left >= .50
    val coversFace = face.left >= body.left && face.right <= body.right &&
        face.top >= body.top && face.bottom <= body.bottom
    if (missingOutline) {
        // A face-only detection can produce an almost full-frame box by expansion alone.
        val expanded = !person.detectedBody && wideFace && body == SubjectCandidates.expandFaceToUpperBody(face)
        if (!coversFace || (!person.trustedBody && !expanded)) return null
    } else {
        if (!wideFace || coversFace || !person.trustedBody || person.userPicked ||
            choice != CompositionChoice.KEEP) return null
        if (face.center.x !in body.left..body.right || face.center.y !in body.top..body.bottom) return null
    }
    val anchor = FramingAnchors(ShotScale.CLOSEUP, upright)
    return copy(subject = SelectedSubject.fromBox(subject.name, true, face, face.center),
        framing = FramingGeometry(frame.axes, anchor))
}

// Candidate numbers belong to one detection pass. Carry identity into a fresh pass.
internal class CandidateSelection(val picked: SubjectCandidate, val source: Observation,
    val faceIds: Set<Int>, val geometry: FrameGeometry) {
    fun resolve(frame: SceneFrame, candidates: List<SubjectCandidate>, nowNs: Long = frame.capturedNs): SubjectCandidate? {
        val current = frame.observation ?: return null
        if (frame.geometry != geometry || current.timeNs < source.timeNs || source.lens.front != current.lens.front ||
            source.pose.degreesTo(current.pose) > 4.0 || abs(current.lens.fx / source.lens.fx - 1) >= 0.12) return null
        if (faceIds.isNotEmpty()) {
            return candidates.singleOrNull { candidate ->
                candidate.person && candidate.isGroup == picked.isGroup &&
                    memberIds(candidate, frame) == faceIds
            }
        }
        if ((picked.person && !picked.trustedBody) || current.timeNs != frame.capturedNs || nowNs - frame.capturedNs !in 0..RotationGuidance.FRESH_NS) return null
        val point = RotationProjection(source, current).project(picked.seed) ?: return null
        return candidates.singleOrNull {
            it.label == picked.label && it.person == picked.person && !it.isGroup && (!it.person || it.trustedBody) &&
                point.x in it.box.left..it.box.right && point.y in it.box.top..it.box.bottom
        }
    }

    fun confirm(frame: SceneFrame, candidates: List<SubjectCandidate>, nowNs: Long, install: () -> Boolean): Boolean {
        val selected = resolve(frame, candidates, nowNs) ?: return false
        return selected.userPicked && !selected.syntheticTap && install()
    }

    companion object {
        fun memberIds(candidate: SubjectCandidate, frame: SceneFrame): Set<Int> {
            val members = frame.trackedFaces.filter {
                if (candidate.isGroup) candidate.members.any { member -> member.matchesFace(it) }
                else candidate.matchesFace(it)
            }
            if (candidate.isGroup && members.size != candidate.members.size) return emptySet()
            val ids = members.mapNotNull { it.id }.toSet()
            return ids.takeIf { it.size == members.size && (!candidate.isGroup || it.size >= 2) }.orEmpty()
        }
    }
}

// Keep just the preceding detection on this analyzer. No images or IDs leave the session.
internal class PortraitContinuity {
    private data class Sample(val geometry: FrameGeometry, val timeNs: Long, val sinceNs: Long,
        val faces: Map<Int, FaceBox>)
    private var last: Sample? = null

    // The detector already supplies upright photo coordinates. Only infer an entrant when
    // every previous member is still matched and has stayed in place across multiple reads.
    fun observe(geometry: FrameGeometry, timeNs: Long, faces: List<TrackedFace>): Set<Int> {
        val before = last
        last = null
        if (faces.isEmpty()) return emptySet()
        val current = faces.associate { (it.id ?: return emptySet()) to it.box }
        if (current.size != faces.size) return emptySet()
        last = Sample(geometry, timeNs, timeNs, current)
        if (before == null || before.geometry != geometry ||
            timeNs - before.timeNs !in 1..600_000_000L) return emptySet()
        for ((id, old) in before.faces) {
            val now = current[id] ?: return emptySet()
            if (now.center.distance(old.center) > .06 ||
                (now.right - now.left) / (old.right - old.left) !in .78..1.28) return emptySet()
        }
        if (before.faces.size == current.size) {
            last = Sample(geometry, timeNs, before.sinceNs, current)
            return emptySet()
        }
        if (before.timeNs - before.sinceNs < 180_000_000L) return emptySet()
        val newcomer = current.filterKeys { it !in before.faces }.values.singleOrNull() ?: return emptySet()
        val left = newcomer.left <= .025 && newcomer.center.x <= .12
        val right = newcomer.right >= .975 && newcomer.center.x >= .88
        if (!left && !right) return emptySet()
        val originals = before.faces.keys.map { current.getValue(it) }
        val entrantWidth = newcomer.right - newcomer.left
        if (originals.none { entrantWidth / (it.right - it.left) in 0.65..1.55 }) return emptySet()
        val group = SubjectCandidates.unionOf(originals) ?: return emptySet()
        val gap = if (left) group.left - newcomer.right else newcomer.left - group.right
        if (group.center.x !in 0.28..0.72 || gap < .055) return emptySet()
        // Keep the last clean sample as the deadline. Repeated reads cannot extend it.
        last = before
        return before.faces.keys
    }
}

internal object SubjectCandidates {
    const val MIN_BODY_CONFIDENCE = 0.65f
    const val MAX_CANDIDATES = 4
    private val BACKGROUND_LABELS = setOf("屏幕", "电脑", "餐桌", "床", "沙发")

    // A tap always wins. An inferred foreground must never acquire a user-pick badge.
    fun framingSubject(candidates: List<SubjectCandidate>): SubjectCandidate? =
        candidates.firstOrNull { it.userPicked } ?: candidates.singleOrNull { it.foregroundPortrait }

    // Compare like with like in the upright image. An expanded face box isn't a measured body.
    private fun foregroundPeople(people: List<SubjectCandidate>): List<SubjectCandidate> {
        if (people.size < 2) return people
        val faces = people.all { it.associatedFace != null }
        if (!faces && !people.all { it.trustedBody }) return people
        fun size(person: SubjectCandidate) = areaOf(if (faces) person.associatedFace!! else person.box)
        val sorted = people.sortedByDescending(::size)
        // Require a distinct gap between neighbours. A gradual change of scale across several
        // rows of a group is not evidence that the back row should be discarded.
        val split = (1 until sorted.size).firstOrNull { size(sorted[it - 1]) >= 3.0 * size(sorted[it]) }
            ?: return people
        val near = sorted.take(split)
        if (size(near.first()) < (if (faces) 0.008 else 0.08) ||
            near.none { it.seed.x in 0.12..0.88 && it.seed.y in 0.06..0.94 }) return people
        return near
    }

    // A hand can look like a profile next to one well-supported face. Keep
    // the group selectable and only change its default rank on a second read.
    fun verifyPortraitGroup(candidates: List<SubjectCandidate>, verify: () -> List<FaceBox>?): List<SubjectCandidate> {
        val group = candidates.firstOrNull()?.takeIf { it.isGroup && it.members.size == 2 } ?: return candidates
        if (framingSubject(candidates) != null) return candidates
        val primary = group.members.singleOrNull {
            it.trustedBody && it.associatedFace != null && it.associatedTrackingId != null
        } ?: return candidates
        val face = primary.associatedFace ?: return candidates
        val other = group.members.singleOrNull { !it.detectedBody && abs(it.headEulerAngleY ?: 0f) >= 45f }
            ?.associatedFace ?: return candidates
        if (other.left > .01 && other.right < .99 && other.top < face.bottom) return candidates
        val single = candidates.singleOrNull { !it.isGroup && it.associatedFace == face &&
            it.associatedTrackingId == primary.associatedTrackingId } ?: return candidates
        val verified = verify()?.singleOrNull() ?: return candidates
        if (iou(face, verified) < .35 || contains(other, centerOf(verified))) return candidates
        return (listOf(single) + (candidates - single)).mapIndexed { index, c -> c.copy(id = index + 1) }
    }

    fun expandFaceToUpperBody(face: FaceBox): FaceBox {
        val w = (face.right - face.left).coerceAtLeast(0.02)
        val h = (face.bottom - face.top).coerceAtLeast(0.02)
        return FaceBox(
            left = (face.left - 0.48 * w).coerceIn(0.01, 0.98),
            top = (face.top - 0.35 * h).coerceIn(0.01, 0.98),
            right = (face.right + 0.48 * w).coerceIn(0.02, 0.99),
            bottom = (face.bottom + 1.85 * h).coerceIn(0.02, 0.99),
        )
    }

    fun unionOf(boxes: List<FaceBox>): FaceBox? {
        if (boxes.isEmpty()) return null
        return FaceBox(
            left = boxes.minOf { it.left }.coerceIn(0.01, 0.98),
            top = boxes.minOf { it.top }.coerceIn(0.01, 0.98),
            right = boxes.maxOf { it.right }.coerceIn(0.02, 0.99),
            bottom = boxes.maxOf { it.bottom }.coerceIn(0.02, 0.99),
        )
    }

    private fun portraitPoseBounds(
        people: List<SubjectCandidate>, owner: SubjectCandidate, pose: FaceBox, legs: LowerBodyEvidence?,
    ): FaceBox {
        val face = owner.associatedFace
        if (face == null) {
            // The landmarks of a person seen from behind can start below the crown
            // and omit one shoulder. Keep the measured top and only the missing side.
            val body = owner.box
            if (!owner.trustedBody || legs?.supportsFullBody == true || body.top >= pose.top ||
                pose.top - body.top > .2 * (pose.bottom - pose.top) || iou(body, pose) < .45) return pose
            val mid = centerOf(body).x
            val quarter = (pose.right - pose.left) * .25
            val restored = when {
                mid < pose.left + quarter -> pose.copy(top = body.top, left = minOf(body.left, pose.left))
                mid > pose.right - quarter -> pose.copy(top = body.top, right = maxOf(body.right, pose.right))
                else -> pose.copy(top = body.top)
            }
            if (people.any { it !== owner && intersection(restored, it.box) > intersection(pose, it.box) }) return pose
            return restored
        }
        if (face.right - face.left >= .50 || legs?.supportsFullBody == true || areaOf(owner.box) >= .78) return pose
        if (areaOf(pose) >= .72 * areaOf(owner.box) && intersection(pose, face) >= .95 * areaOf(face)) return pose
        // Hands can hide the shoulders and leave a pose starting below the forehead.
        if (people.size == 1) return unionOf(listOf(owner.box, pose)) ?: pose
        if (!owner.detectedBody) return pose

        // Only extend an unambiguous foreground portrait. Keep the original face/body
        // assignment and score. An adjacent face limits how far a shoulder may extend.
        var box = unionOf(listOf(owner.box, face, pose)) ?: return pose
        for (person in people) {
            if (person === owner) continue
            val other = person.associatedFace ?: return pose
            if (areaOf(face) < 3.0 * areaOf(other) || contains(pose, centerOf(other))) return pose
            box = when {
                other.right <= face.left -> box.copy(left = maxOf(box.left, minOf(pose.left, other.right)))
                other.left >= face.right -> box.copy(right = minOf(box.right, maxOf(pose.right, other.left)))
                else -> return pose
            }
        }
        return box
    }

    fun build(
        faces: List<FaceBox>,
        objects: List<FaceBox>,
        tapUv: Uv? = null,
        detectedObjects: List<DetectedObject> = emptyList(),
        poseBodyBox: FaceBox? = null,
        legs: LowerBodyEvidence? = null,
        trackedFaces: List<TrackedFace> = emptyList(),
        forReconfirmation: Boolean = false,
        establishedIds: Set<Int> = emptySet(),
        probe: ((Uv) -> ForegroundMask?)? = null,
    ): List<SubjectCandidate> {
        val byBox = trackedFaces.groupBy { it.box }
        val observations = faces.filter(::isValidBox).distinct().sortedWith(boxOrder).flatMap { box ->
            byBox[box]?.distinctBy { it.id }?.sortedBy { it.id } ?: listOf(TrackedFace(null, box))
        }
        val validFaces = observations.map { it.box }
        val bodies = detectedObjects.filter { it.isPerson && isValidBox(it.box) && areaOf(it.box) in 0.008..0.96 }
            .sortedWith(compareByDescending<DetectedObject> { it.score }.thenBy(boxOrder) { it.box }).take(6)
        val matches = matchFaces(validFaces, bodies)
        val people = mutableListOf<SubjectCandidate>()
        for ((index, face) in validFaces.withIndex()) {
            val body = bodies.getOrNull(matches[index])
            val box = body?.box ?: expandFaceToUpperBody(face)
            people += SubjectCandidate(0, "人物", true, box, clampSeed(centerOf(face), box),
                confidence = body?.score ?: 0.70f, detectedBody = body != null, associatedFace = face,
                headEulerAngleY = observations[index].headEulerAngleY, associatedTrackingId = observations[index].id)
        }
        for ((index, body) in bodies.withIndex()) {
            if (index in matches) continue
            val box = body.box
            people += SubjectCandidate(0, "人物", true, box, Uv(centerOf(box).x, box.top + (box.bottom - box.top) * 0.32),
                confidence = body.score, detectedBody = true)
        }
        if (poseBodyBox != null && isValidBox(poseBodyBox)) {
            val owners = people.mapIndexedNotNull { index, candidate ->
                val overlap = iou(candidate.box, poseBodyBox)
                val face = candidate.associatedFace
                if (face != null && !contains(poseBodyBox, centerOf(face))) null
                else if (candidate.detectedBody && overlap < 0.35) null
                else index to (overlap + (face?.let { faceFit(it, poseBodyBox) } ?: 0.0) * 0.15)
            }.sortedByDescending { it.second }
            val owner = owners.firstOrNull()
            if (owner != null && owner.second - (owners.getOrNull(1)?.second ?: -1.0) > 0.015) {
                val c = people[owner.first]
                val box = portraitPoseBounds(people, c, poseBodyBox, legs)
                people[owner.first] = c.copy(box = box, seed = clampSeed(c.seed, box),
                    detectedBody = true, legs = legs)
            }
        }

        val supported = people.filter { it.associatedFace != null || it.trustedBody }
        val byScale = foregroundPeople(supported)
        val near = if (byScale.size == supported.size && tapUv == null && !forReconfirmation &&
            establishedIds.isNotEmpty() && supported.size == establishedIds.size + 1 &&
            supported.all { it.associatedTrackingId != null }) {
            supported.filter { it.associatedTrackingId in establishedIds }
                .takeIf { members -> members.mapNotNull { it.associatedTrackingId }.toSet() == establishedIds } ?: byScale
        } else byScale
        val separated = near.size < supported.size
        val raw = people.map { person ->
            if (separated && person == near.singleOrNull()) person.copy(foregroundPortrait = true) else person
        }.toMutableList()
        fun addGroup(members: List<SubjectCandidate>, foreground: Boolean) {
            if (members.size < 2) return
            val union = unionOf(members.map { it.box }) ?: return
            if (areaOf(union) > 0.95) return
            val seed = members.minBy { it.seed.distance(centerOf(union)) }.seed
            raw += SubjectCandidate(0, "合照", true, union, seed, isGroup = true,
                confidence = members.map { it.confidence }.average().toFloat(),
                detectedBody = members.all { it.trustedBody }, members = members, foregroundPortrait = foreground)
        }
        if (separated) addGroup(near, foreground = true)
        addGroup(supported, foreground = false)

        val suppressed = mutableListOf<DetectedObject>()
        for (det in detectedObjects) {
            if (det.isPerson || !isValidBox(det.box)) continue
            val area = areaOf(det.box)
            if (det.labelZh in BACKGROUND_LABELS && area > 0.58) {
                suppressed += det
                continue
            }
            val minimum = if (det.score >= 0.80f) 0.005 else 0.008
            if (area in minimum..0.78) {
                raw += SubjectCandidate(0, det.labelZh, false, det.box, centerOf(det.box), confidence = det.score)
            }
        }
        // Resolve the anonymous detector's instances before ranking or hit testing.
        val known = suppressed.map { it.box } + raw.filterNot { it.isGroup }.map { it.box } + bodies.map { it.box }
        for (box in objects) {
            if (isValidBox(box) && areaOf(box) in 0.008..0.78 && known.none { iou(it, box) > 0.55 }) {
                raw += SubjectCandidate(0, "物体", false, box, centerOf(box), confidence = 0.50f)
            }
        }

        val tap = tapUv?.takeIf { it.x in 0.0..<1.0 && it.y in 0.0..<1.0 }
        val hits = if (tap != null) raw.filter { !it.isGroup && contains(it.box, tap) } else emptyList()
        val hit = hits.singleOrNull() ?: hits.singleOrNull { c ->
            tap != null && c.associatedFace?.let { contains(it, tap) } == true
        }
        val picked = when {
            tap != null && hit != null -> hit.copy(seed = tap, userPicked = true)
            tap != null || raw.isEmpty() -> {
                val seed = tap ?: Uv.CENTER
                val mask = probe?.invoke(seed)?.takeIf { it.contains(seed) }
                val surface = mask?.let { measured -> suppressed.maxByOrNull { iou(it.box, measured.bounds) }
                    ?.takeIf { iou(it.box, measured.bounds) > 0.55 } }
                val selectedSurface = surface != null && tap != null
                val confirmed = if (mask != null && (selectedSurface || surface == null && areaOf(mask.bounds) <= 0.78)) {
                    val box = mask.bounds
                    // A detector can trim a sleeve from the body box. Require a
                    // single measured person inside this very same component.
                    val shoulder = if (tap != null && hits.isEmpty() && !selectedSurface) {
                        raw.singleOrNull { c ->
                            c.trustedBody && !c.isGroup && mask.contains(c.seed) && mask.contains(centerOf(c.box))
                        }?.takeIf { c ->
                            val nearest = Uv(seed.x.coerceIn(c.box.left, c.box.right),
                                seed.y.coerceIn(c.box.top, c.box.bottom))
                            iou(c.box, box) >= .50 && seed.distance(nearest) <= .03
                        }
                    } else null
                    val compatible = (shoulder?.let(::listOf) ?: hits)
                        .filter { it.associatedFace == null || mask.contains(centerOf(it.associatedFace)) }
                    val ranked = compatible.map { it to iou(it.box, box) }.sortedByDescending { it.second }
                    val owner = ranked.firstOrNull()?.takeIf {
                        it.second >= 0.30 && it.second - (ranked.getOrNull(1)?.second ?: 0.0) >= 0.10
                    }?.first
                    if (owner != null) raw.remove(owner)
                    when {
                        owner != null -> owner.copy(box = box, seed = seed, userPicked = tap != null)
                        hits.size > 1 -> null
                        else -> SubjectCandidate(0, surface?.labelZh ?: "前景主体", false, box, seed,
                            userPicked = tap != null, confidence = surface?.score ?: 0.72f)
                    }
                } else null
                confirmed ?: tap?.let {
                    // A marker conveys the user's intent until the component is confirmed.
                    val box = FaceBox(max(0.0, it.x - 0.015), max(0.0, it.y - 0.015),
                        min(1.0, it.x + 0.015), min(1.0, it.y + 0.015))
                    SubjectCandidate(0, "待确认", false, box, it, userPicked = true, syntheticTap = true, confidence = 0f)
                }
            }
            else -> null
        }

        val ranked = mutableListOf<SubjectCandidate>()
        val order = compareByDescending<SubjectCandidate> { it.foregroundPortrait }.thenByDescending(::score)
        for (c in listOfNotNull(picked) + raw.sortedWith(order)) {
            val duplicate = ranked.any { other ->
                when {
                    c.isGroup != other.isGroup || c.person != other.person || c.label != other.label -> false
                    c.isGroup -> c.members == other.members
                    c.person -> c.box == other.box && c.associatedFace == other.associatedFace &&
                        c.associatedTrackingId == other.associatedTrackingId
                    else -> !forReconfirmation && iou(c.box, other.box) > 0.55
                }
            }
            if (!duplicate) ranked += c
            if (!forReconfirmation && ranked.size == MAX_CANDIDATES) break
        }
        return ranked.mapIndexed { index, c ->
            // Repair the selected portrait only after hit testing and deduplication.
            val box = if (poseBodyBox == null && c.userPicked && c.foregroundPortrait && c.detectedBody) {
                pickedPortraitBounds(c, people)
            } else c.box
            c.copy(id = index + 1, box = box)
        }
    }

    private fun pickedPortraitBounds(owner: SubjectCandidate, people: List<SubjectCandidate>): FaceBox {
        val face = owner.associatedFace ?: return owner.box
        val body = owner.box
        if (body.top <= face.top || face.right - face.left >= .50) return body
        // A torso detection can start partway down the face. Keep its measured
        // bottom and limit the estimated shoulders to the gap between neighbours.
        val shoulders = expandFaceToUpperBody(face)
        var left = minOf(body.left, shoulders.left)
        var right = maxOf(body.right, shoulders.right)
        for (person in people) {
            if (person.associatedFace == face) continue
            val other = person.associatedFace ?: person.box
            when {
                other.right <= face.left -> left = maxOf(left, minOf(body.left, other.right))
                other.left >= face.right -> right = minOf(right, maxOf(body.right, other.left))
                else -> return body
            }
        }
        return body.copy(top = face.top, left = left, right = right)
    }

    private val boxOrder = compareBy<FaceBox>({ it.left }, { it.top }, { it.right }, { it.bottom })

    private fun faceFit(face: FaceBox, body: FaceBox): Double {
        val p = centerOf(face)
        if (!contains(body, p)) return 0.0
        val x = (p.x - body.left) / (body.right - body.left)
        val y = (p.y - body.top) / (body.bottom - body.top)
        val coverage = intersection(face, body) / areaOf(face)
        return coverage * (1 - abs(x - 0.5)) * (1 - abs(y - 0.18))
    }

    // Maximum total face/body affinity. EfficientDet returns at most six bodies (64 subsets).
    private fun matchFaces(faces: List<FaceBox>, bodies: List<DetectedObject>): IntArray {
        val states = 1 shl bodies.size
        val choices = Array(faces.size) { IntArray(states) { -1 } }
        var next = DoubleArray(states)
        for (i in faces.indices.reversed()) {
            val scores = bodies.map { body -> faceFit(faces[i], body.box) * (0.8 + 0.2 * body.score) }
            val best = next.copyOf()
            for (mask in 0 until states) for (j in bodies.indices) {
                val bit = 1 shl j
                if (mask and bit != 0 || scores[j] <= 0.0) continue
                val total = scores[j] + next[mask or bit]
                if (total > best[mask]) {
                    best[mask] = total
                    choices[i][mask] = j
                }
            }
            next = best
        }
        var mask = 0
        return IntArray(faces.size) { i ->
            val body = choices[i][mask]
            if (body >= 0) mask = mask or (1 shl body)
            body
        }
    }

    fun resolveSuggestedZoom(rawZoom: Any?, allowedStops: List<Float>, currentZoom: Float): Float? {
        if (allowedStops.size < 2 || rawZoom == null) return null
        val requested = when (rawZoom) {
            is Number -> rawZoom.toFloat()
            is String -> rawZoom.trim().removeSuffix("x").removeSuffix("X").removeSuffix("×").toFloatOrNull()
            else -> null
        } ?: return null
        if (!requested.isFinite() || requested <= 0f) return null
        val matched = allowedStops.minByOrNull { abs(it - requested) } ?: return null
        if (abs(matched - requested) > 0.16f) return null
        if (abs(matched - currentZoom) <= 0.15f) return null
        return matched
    }

    fun formatZoomLabel(ratio: Float): String =
        String.format(Locale.ROOT, "%.1f", ratio).removeSuffix(".0") + "×"

    private fun score(c: SubjectCandidate): Double {
        val prior = when {
            c.isGroup -> 1.5
            c.person -> 0.65
            c.label in BACKGROUND_LABELS -> -2.2
            c.label == "物体" -> -0.25
            else -> 0.0
        }
        val confidence = if (c.associatedFace != null) max(c.confidence, 0.70f) else c.confidence
        return prior + 3.0 * confidence + areaOf(c.box).coerceAtMost(0.45) - centerOf(c.box).distance(Uv.CENTER)
    }

    private fun isValidBox(b: FaceBox): Boolean =
        b.left in 0.0..1.0 && b.right in 0.0..1.0 && b.top in 0.0..1.0 && b.bottom in 0.0..1.0 &&
            b.right - b.left >= 0.03 && b.bottom - b.top >= 0.03

    private fun areaOf(b: FaceBox): Double = (b.right - b.left) * (b.bottom - b.top)
    private fun centerOf(b: FaceBox): Uv = Uv((b.left + b.right) / 2.0, (b.top + b.bottom) / 2.0)
    private fun contains(b: FaceBox, p: Uv): Boolean = p.x in b.left..b.right && p.y in b.top..b.bottom

    private fun clampSeed(p: Uv, b: FaceBox): Uv {
        val padX = min(0.01, (b.right - b.left) * 0.15)
        val padY = min(0.01, (b.bottom - b.top) * 0.15)
        return Uv(
            p.x.coerceIn(b.left + padX, b.right - padX),
            p.y.coerceIn(b.top + padY, b.bottom - padY),
        )
    }

    // A free portrait can redraw an existing group. A mask seeded on just one member
    // would discard the other identities before the next frame can reconfirm them.
    fun matchingGroup(subject: SelectedSubject, candidates: List<SubjectCandidate>): SubjectCandidate? {
        if (!subject.person) return null
        return candidates.singleOrNull { group ->
            group.isGroup && group.members.size >= 2 && iou(group.box, subject.bounds) > 0.55 &&
                group.members.all { it.associatedFace?.center?.let(subject::contains) == true } &&
                group.members.mapNotNull { it.associatedTrackingId }.toSet().size == group.members.size
        }
    }

    private fun intersection(a: FaceBox, b: FaceBox): Double {
        val ix = max(0.0, min(a.right, b.right) - max(a.left, b.left))
        val iy = max(0.0, min(a.bottom, b.bottom) - max(a.top, b.top))
        return ix * iy
    }

    private fun iou(a: FaceBox, b: FaceBox): Double {
        val inter = intersection(a, b)
        if (inter <= 0.0) return 0.0
        val union = areaOf(a) + areaOf(b) - inter
        return if (union <= 0.0) 0.0 else inter / union
    }
}
