package com.lumi.camera.vision

import com.lumi.camera.guidance.Lens
import com.lumi.camera.guidance.Pose
import com.lumi.camera.guidance.Observation
import com.lumi.camera.guidance.RotationGuidance
import com.lumi.camera.guidance.RotationProjection
import com.lumi.camera.guidance.SubjectPosition
import com.lumi.camera.guidance.Uv
import kotlin.math.abs
import kotlin.math.hypot

internal data class TrackedShift(
    val dx: Double,
    val dy: Double,
    val lens: Lens,
    val timeNs: Long,
    val matched: Boolean,
    val scale: Double = 1.0,
    val faceConfirmed: Boolean = false,
    val directSubjectCenter: Uv? = null,
    val templateConsistent: Boolean = true,
    val closeupTargetPose: Pose? = null,
    // A plausible location may keep the guide visible without proving the subject is still there.
    val displayOnly: Boolean = false,
    val displayFace: FaceBox? = null,
) {
    val confirmed get() = matched && !displayOnly
}

// Candidate IDs identify an instance only within the same captured candidate list.
internal fun reanchorShift(previousId: Int?, nextId: Int?, previous: SubjectOutline?, next: SubjectOutline?,
    live: Observation?, shift: TrackedShift?, nowNs: Long): TrackedShift? {
    if (previousId == null || previousId != nextId || previous == null || next == null || live == null ||
        previous.sourceObservation != next.sourceObservation || shift?.confirmed != true ||
        nowNs - shift.timeNs !in 0..RotationGuidance.FRESH_NS) return null
    val projection = RotationProjection(previous.sourceObservation, live)
    val oldAnchor = projection.project(previous.bounds.center) ?: return null
    val newAnchor = projection.project(next.bounds.center) ?: return null
    val center = shift.directSubjectCenter ?: Uv(oldAnchor.x + shift.dx * live.lens.fx / shift.lens.fx,
        oldAnchor.y + shift.dy * live.lens.fy / shift.lens.fy)
    return shift.copy(dx = center.x - newAnchor.x, dy = center.y - newAnchor.y, lens = live.lens)
}

private fun FaceBox.center() = Uv(left + (right - left) * 0.5, top + (bottom - top) * 0.5)

// IMU-assisted 2D translation and apparent-scale tracker.
// Compensates close-up parallax, distance change (e.g. stepping back after 2x zoom), and AE shifts.
internal class SubjectTracker private constructor(
    val outline: SubjectOutline,
    sourcePixels: SubjectPixels,
    private val samples: List<Sample>,
    private val center: Uv,
    private val targetIsPerson: Boolean = false,
    private val targetCategoryZh: String? = null,
) {
    private val source = outline.sourceObservation
    private val appearance = if (targetIsPerson && targetCategoryZh != "合照") {
        SubjectAppearance(sourcePixels, outline.bounds)
    } else null
    private data class Sample(val p: Uv, val color: Int, val weight: Double, val interior: Boolean)
    private data class ProjectedSample(val ox: Double, val oy: Double, val color: Int, val weight: Double, val interior: Boolean)
    private data class EvalResult(val cost: Double, val interiorError: Double, val totalError: Double)

    private var lastDx = 0.0
    private var lastDy = 0.0
    private var lastScale = 1.0
    private var lastLensFx = source.lens.fx
    private var lastLensFy = source.lens.fy
    private var lastTimeNs = source.timeNs
    val needsDetection get() = samples.isEmpty()
    private var needsRecheck = false
    fun needsPortraitRecheck(atNs: Long) = appearance != null && !needsDetection &&
        (needsRecheck || atNs - lastTimeNs > RotationGuidance.FRESH_NS)
    private var wasMatched = !needsDetection
    private var lastDisplayOnly = false
    private var lastBodyDetectionNs: Long? = null
    private var pendingJumpDx: Double? = null
    private var pendingJumpDy: Double? = null
    private data class Travel(val dx: Double, val dy: Double, val intervalNs: Long)
    private var travel: Travel? = null

    private data class FaceSample(val observation: Observation, val face: TrackedFace, val scale: Double,
        val offset: Uv, val referenceWidth: Double, val confirmedLook: SubjectAppearance? = null,
        val lastAnchorNs: Long = observation.timeNs)
    private var recentFace: FaceSample? = null
    private var priorFace: FaceSample? = null
    private var frontalFace: FaceSample? = null

    private data class Snapshot(val observation: Observation, val center: Uv, val scale: Double)
    private val history = ArrayDeque<Snapshot>().apply { add(Snapshot(source, center, 1.0)) }

    private fun rememberConfirmed(sample: FaceSample) {
        priorFace = recentFace?.takeIf { it.face.id == sample.face.id }
        recentFace = sample
        if (abs(sample.face.headEulerAngleY ?: 90f) <= 15f) frontalFace = sample
    }

    // A face detector can assign a new number across a short occlusion. Continue the
    // outline only when a single, nearby face and the outfit still agree.
    // This never changes the stored face ID, metering target or shutter authorization.
    fun followFace(current: Observation, image: SubjectPixels, anchor: SubjectPosition,
        faces: List<TrackedFace>, direct: TrackedShift?): TrackedShift? {
        if (anchor.id < 0 || anchor.width <= 0.0 || appearance == null) return null
        if (direct?.faceConfirmed == true) {
            if (!direct.confirmed || direct.timeNs != current.timeNs || direct.lens != current.lens) return null
            val face = faces.singleOrNull { it.id == anchor.id } ?: return null
            val confirmed = direct.directSubjectCenter?.let { liveBounds(current, it, direct.scale) }
            rememberConfirmed(FaceSample(current, face, direct.scale,
                Uv(center.x - anchor.center.x, center.y - anchor.center.y), anchor.width,
                confirmed?.let { SubjectAppearance(image, it) }))
            seed(direct)
            return direct
        }
        if (faces.any { it.id == anchor.id }) return null
        return continueWithFace(current, image, faces, allowIdChange = true)
    }

    private class TapMotion(source: Observation, anchor: SubjectPosition) {
        var seen = source
        var width = anchor.width
        var scale = 1.0
        var position = anchor.center
        var sample: SubjectPixels? = null
        var sampleNs = source.timeNs
        var probeNs = source.timeNs
        var verifiedPoint = anchor.center
        var moves = 0
        var movementNs = source.timeNs

        // Keep the search alive across a short turn only while the patch travels
        // consistently. A stationary background cannot extend the face window.
        fun searchPoint(now: Long): Uv? {
            val elapsed = movementNs - seen.timeNs
            val gap = now - movementNs
            val distance = position.distance(verifiedPoint)
            if (moves < 2 || elapsed <= 0L || gap !in 0..480_000_000L || distance < .35 * width) return null
            val ratio = minOf(gap.toDouble() / elapsed, width / distance)
            return Uv(position.x + (position.x - verifiedPoint.x) * ratio,
                position.y + (position.y - verifiedPoint.y) * ratio)
        }

        fun advance(current: Observation, image: SubjectPixels) {
            val since = current.timeNs - sampleNs
            val before = sample
            if (before != null) {
                // Do not seed the next match at a stale location after missing a frame.
                if (since !in 60_000_000L..220_000_000L) return
                // Search only. A moving hand or the stationary car door can also match this patch.
                val next = PatchMotion.FACE.follow(before, image, position) ?: return
                if (next != position) {
                    val aligned = (next.x - position.x) * (position.x - verifiedPoint.x) +
                        (next.y - position.y) * (position.y - verifiedPoint.y) > 0
                    moves = if (aligned) moves + 1 else 1
                    movementNs = current.timeNs
                    position = next
                }
            }
            sample = image
            sampleNs = current.timeNs
        }
    }
    private var tapMotion: TapMotion? = null

    // The accurate one-shot detector has no live ID. Never promote a nearby ID to
    // the original lock. Only a measured face and the selected outfit may move this overlay.
    fun followTapFace(current: Observation, image: SubjectPixels, anchor: SubjectPosition,
        faces: List<TrackedFace>, verify: (Uv) -> List<FaceBox>): TrackedShift {
        fun missing() = TrackedShift(0.0, 0.0, current.lens, current.timeNs, matched = false)
        if (appearance == null || anchor.width <= 0 || current.lens != source.lens) return missing()
        val motion = tapMotion ?: TapMotion(source, anchor).also { tapMotion = it }
        val age = current.timeNs - motion.seen.timeNs
        if (age !in 1L..1_200_000_000L) return missing()
        motion.advance(current, image)
        val ahead = motion.searchPoint(current.timeNs)
        if (age > FACE_BRIDGE_NS && ahead == null) return missing()
        val radius = (.6 * motion.width).coerceIn(.025, .12)
        fun near(box: FaceBox) = box.center.distance(motion.position) <= radius ||
            (ahead != null && box.center.distance(ahead) <= radius)
        val nearby = faces.filter { near(it.box) }
        val face = when {
            nearby.size == 1 -> nearby.single().box
            nearby.isNotEmpty() || current.timeNs - motion.probeNs < 110_000_000L -> return missing()
            else -> {
                motion.probeNs = current.timeNs
                verify(motion.position).singleOrNull(::near) ?: return missing()
            }
        }
        val width = face.right - face.left
        if (width / motion.width !in .60..1.85 || width / anchor.width !in .55..1.95) return missing()
        val scale = motion.scale + .35 * (width / anchor.width - motion.scale)
        val x = face.center.x + (center.x - anchor.center.x) * scale
        val y = face.center.y + (center.y - anchor.center.y) * scale
        val body = liveBounds(current, Uv(x, y), scale) ?: return missing()
        if (appearance.difference(image, body) > MAX_APPEARANCE_ERROR) return missing()
        val origin = RotationProjection(source, current).project(center) ?: return missing()
        motion.seen = current
        motion.verifiedPoint = face.center
        motion.moves = 0
        motion.width = width
        motion.scale = scale
        motion.position = face.center
        motion.sample = image
        motion.sampleNs = current.timeNs
        return TrackedShift(x - origin.x, y - origin.y, current.lens, current.timeNs,
            matched = true, scale = scale, displayOnly = true, displayFace = face)
    }

    // A back-facing person has no face ID in the plan. Once a uniquely associated
    // face appears, use its relative position between reliable body measurements.
    fun followBody(current: Observation, image: SubjectPixels, faces: List<TrackedFace>,
        estimate: TrackedShift): TrackedShift {
        if (appearance == null || faces.isEmpty()) return estimate
        if (!estimate.matched) return continueWithFace(current, image, faces, allowIdChange = false) ?: estimate
        if (current.timeNs - estimate.timeNs !in 0..RotationGuidance.FRESH_NS) return estimate
        val live = snapshot(current, estimate) ?: return estimate
        val sx = current.lens.fx / source.lens.fx * live.scale
        val sy = current.lens.fy / source.lens.fy * live.scale
        val width = (outline.bounds.right - outline.bounds.left) * sx
        val height = (outline.bounds.bottom - outline.bounds.top) * sy
        val face = faces.singleOrNull {
            abs(it.box.center().x - live.center.x) <= .45 * width &&
                abs(it.box.center().y - live.center.y) <= .48 * height
        }?.takeIf { it.id != null } ?: return estimate
        val point = face.box.center()
        recentFace = FaceSample(current, face, live.scale,
            Uv((live.center.x - point.x) / sx, (live.center.y - point.y) / sy),
            (face.box.right - face.box.left) / sx)
        return estimate
    }

    private fun liveBounds(current: Observation, at: Uv, scale: Double): FaceBox? {
        val halfW = (outline.bounds.right - outline.bounds.left) * .5 * current.lens.fx / source.lens.fx * scale
        val halfH = (outline.bounds.bottom - outline.bounds.top) * .5 * current.lens.fy / source.lens.fy * scale
        return FaceBox(maxOf(0.0, at.x - halfW), maxOf(0.0, at.y - halfH),
            minOf(1.0, at.x + halfW), minOf(1.0, at.y + halfH))
            .takeIf { it.left < it.right && it.top < it.bottom }
    }

    // Search along a measured trajectory for a short gap. The extrapolated
    // point only gates the search and is never displayed as an observation.
    private fun travelHint(last: FaceSample, current: Observation, at: Uv, width: Double): Uv? {
        val previous = priorFace ?: return null
        val gap = current.timeNs - last.observation.timeNs
        val dt = last.observation.timeNs - previous.observation.timeNs
        if (gap !in 75_000_000L..RotationGuidance.FRESH_NS || dt !in 1..RotationGuidance.FRESH_NS ||
            previous.observation.lens != current.lens) return null
        val before = RotationProjection(previous.observation, current).project(previous.face.box.center) ?: return null
        val distance = at.distance(before)
        if (distance <= .01 * width || distance > .5 * width) return null
        val scale = minOf(gap.toDouble() / dt, 4.0, .50 * width / distance)
        return Uv(at.x + (at.x - before.x) * scale, at.y + (at.y - before.y) * scale)
    }

    private fun continueWithFace(current: Observation, image: SubjectPixels, faces: List<TrackedFace>,
        allowIdChange: Boolean): TrackedShift? {
        val last = recentFace ?: return null
        if (appearance == null || current.timeNs - last.observation.timeNs !in 1L..FACE_BRIDGE_NS ||
            current.lens != last.observation.lens) return null
        val old = last.face.box
        val predicted = RotationProjection(last.observation, current).project(old.center()) ?: return null
        val oldWidth = old.right - old.left
        // A profile or a hand across the face can halve the final measured
        // width. Use only a recent, confirmed frontal view at this focal length.
        val frontal = frontalFace?.takeIf {
            allowIdChange && abs(last.face.headEulerAngleY ?: 0f) >= 18f &&
                it.observation.lens == current.lens &&
                current.timeNs - it.observation.timeNs in 1L..FACE_BRIDGE_NS
        }
        val fullWidth = frontal?.face?.box?.let { it.right - it.left }?.takeIf { oldWidth < .70 * it }
        fun radius(width: Double) = (width * .55).coerceIn(.03, .13)
        val ahead = if (allowIdChange && fullWidth == null) travelHint(last, current, predicted, oldWidth) else null
        val next = faces.singleOrNull {
            it.box.center.distance(predicted) < radius(fullWidth ?: oldWidth) ||
                (ahead != null && it.box.center.distance(ahead) < .35 * oldWidth)
        }?.takeIf { it.id != null && (allowIdChange || it.id == last.face.id) } ?: return null
        val w = next.box.right - next.box.left
        val recovering = w / oldWidth !in .70..1.40 || next.box.center().distance(predicted) >= radius(oldWidth)
        if (recovering) {
            if (fullWidth == null && ahead == null) return null
            if (fullWidth != null && (next.headEulerAngleY ?: 90f) !in -15f..15f) return null
            if (w / (fullWidth ?: oldWidth) !in .80..1.25) return null
        }
        val zoomX = current.lens.fx / source.lens.fx
        val zoomY = current.lens.fy / source.lens.fy
        val ratio = (w / (last.referenceWidth * zoomX)).coerceIn(MIN_SCALE, MAX_SCALE)
        val scale = last.scale + .35 * (ratio - last.scale)
        val x = next.box.center().x + last.offset.x * zoomX * scale
        val y = next.box.center().y + last.offset.y * zoomY * scale
        val body = liveBounds(current, Uv(x, y), scale) ?: return null
        val error = appearance.difference(image, body)
        val originalMatch = error <= MAX_APPEARANCE_ERROR
        if (recovering) {
            val look = (if (fullWidth != null) frontal else last)?.confirmedLook ?: return null
            if (!originalMatch || look.difference(image, body) > MAX_APPEARANCE_ERROR) return null
        }
        if (!originalMatch) {
            // A change in light or a raised arm may hide part of the initial outfit.
            // Only a confirmed ID can supply this second palette. A provisional match
            // cannot refresh the palette or extend its own time limit.
            val recent = last.confirmedLook ?: return null
            if (faces.size != 1 || current.timeNs - last.lastAnchorNs !in 1L..FACE_BRIDGE_NS ||
                w / oldWidth !in .80..1.25 || next.box.center().distance(predicted) > .35 * oldWidth ||
                error > 1.5 * MAX_APPEARANCE_ERROR) return null
            val recentError = recent.difference(image, body)
            // Changing numbers requires agreement across both observations.
            val combined = if (next.id == last.face.id) recentError else (error + recentError) * .5
            if (combined > MAX_APPEARANCE_ERROR) return null
        }
        val origin = RotationProjection(source, current).project(center) ?: return null
        priorFace = null
        recentFace = last.copy(observation = current, face = next, scale = scale,
            lastAnchorNs = if (originalMatch) current.timeNs else last.lastAnchorNs)
        return TrackedShift(x - origin.x, y - origin.y, current.lens, current.timeNs,
            matched = true, scale = scale, displayOnly = true).also(::seed)
    }

    fun track(current: Observation, image: SubjectPixels): TrackedShift {
        val shift = if (needsDetection) {
            TrackedShift(lastDx * current.lens.fx / lastLensFx, lastDy * current.lens.fy / lastLensFy,
                current.lens, lastTimeNs, matched = wasMatched && current.timeNs - lastTimeNs in
                    0..RotationGuidance.FRESH_NS, scale = lastScale, displayOnly = lastDisplayOnly)
        } else trackTemplate(current, image)
        needsRecheck = appearance != null && !shift.confirmed
        snapshot(current, shift)?.let {
            while (history.isNotEmpty() && current.timeNs - history.first().observation.timeNs > RECHECK_WINDOW_NS) {
                history.removeFirst()
            }
            history.addLast(it)
        }
        return shift
    }

    fun seed(shift: TrackedShift) {
        travel = null
        lastDx = shift.dx
        lastDy = shift.dy
        lastScale = shift.scale
        lastLensFx = shift.lens.fx
        lastLensFy = shift.lens.fy
        lastTimeNs = shift.timeNs
        wasMatched = shift.matched
        lastDisplayOnly = shift.displayOnly
        pendingJumpDx = null
        pendingJumpDy = null
        needsRecheck = appearance != null && !shift.confirmed
    }

    private fun snapshot(current: Observation, shift: TrackedShift): Snapshot? {
        val anchor = if (current.pose == source.pose && current.lens == source.lens) center
            else RotationProjection(source, current).project(center) ?: return null
        return Snapshot(current, Uv(anchor.x + shift.dx, anchor.y + shift.dy), shift.scale)
    }

    private fun trackTemplate(current: Observation, image: SubjectPixels): TrackedShift {
        val projection = RotationProjection(source, current)
        val projectedCenter = projection.project(center)
        val initDx = lastDx * (current.lens.fx / lastLensFx)
        val initDy = lastDy * (current.lens.fy / lastLensFy)
        val initScale = lastScale.coerceIn(MIN_SCALE, MAX_SCALE)
        val elapsed = current.timeNs - lastTimeNs
        val recent = wasMatched && pendingJumpDx == null && elapsed in 1..RotationGuidance.FRESH_NS
        // Only centre the search on predicted travel. Never show, meter or
        // release the shutter on motion without a matching image.
        val hint = travel?.takeIf { recent && lastLensFx == current.lens.fx && lastLensFy == current.lens.fy &&
            elapsed <= 150_000_000L && elapsed <= 2 * it.intervalNs }
        travel = null
        val ratio = if (hint != null) elapsed.toDouble() / hint.intervalNs else 0.0
        val nearDx = initDx + ((hint?.dx ?: 0.0) * ratio).coerceIn(-.12, .12)
        val nearDy = initDy + ((hint?.dy ?: 0.0) * ratio).coerceIn(-.12, .12)
        if (projectedCenter == null) {
            return TrackedShift(initDx, initDy, current.lens, current.timeNs, matched = false, scale = initScale)
        }
        val projected = ArrayList<ProjectedSample>(samples.size)
        var projectedInterior = 0
        for (s in samples) {
            val p = projection.project(s.p) ?: continue
            projected.add(ProjectedSample(p.x - projectedCenter.x, p.y - projectedCenter.y, s.color, s.weight, s.interior))
            if (s.interior) projectedInterior++
        }
        if (projected.size < 6 || projectedInterior < 4) {
            return TrackedShift(initDx, initDy, current.lens, current.timeNs, matched = false, scale = initScale)
        }

        val scaleRatio = current.lens.fx / source.lens.fx
        val minInterior = maxOf(4, projectedInterior / 4)
        var bestCost = Double.POSITIVE_INFINITY
        var bestInteriorError = Double.POSITIVE_INFINITY
        var bestTotalError = Double.POSITIVE_INFINITY
        var bestDx = initDx
        var bestDy = initDy
        var bestScale = initScale
        val colors = IntArray(projected.size)

        fun scoreAt(
            dx: Double,
            dy: Double,
            relScale: Double,
            withMotionPenalty: Boolean,
            minVisRatio: Double = 0.25,
        ): EvalResult? {
            val cx = projectedCenter.x + dx
            val cy = projectedCenter.y + dy
            if (cx !in -0.18..1.18 || cy !in -0.18..1.18) return null
            val requiredInterior = maxOf(minInterior, (projectedInterior * minVisRatio).toInt())

            // Pass 1: estimate bounded exposure shift (deltaY) over visible interior samples.
            var interiorVisible = 0
            var yDiffSum = 0.0
            for (i in projected.indices) {
                val s = projected[i]
                val color = image.smoothYuv(cx + s.ox * relScale, cy + s.oy * relScale)
                colors[i] = color
                if (color < 0 || !s.interior) continue
                interiorVisible++
                yDiffSum += ((color shr 16) - (s.color shr 16)).toDouble()
            }
            if (interiorVisible < requiredInterior) return null
            val deltaY = if (withMotionPenalty) {
                (yDiffSum / interiorVisible).coerceIn(-MAX_EXPOSURE_SHIFT, MAX_EXPOSURE_SHIFT)
            } else {
                (yDiffSum / interiorVisible).coerceIn(-14.0, 14.0)
            }

            // Pass 2: compute exposure-compensated color & chroma match across interior + boundary ring.
            var visibleWeight = 0.0
            var error = 0.0
            var interiorError = 0.0
            for (i in projected.indices) {
                val color = colors[i]
                if (color < 0) continue
                val s = projected[i]
                val diff = colorError(color, s.color, deltaY).coerceAtMost(90.0)
                visibleWeight += s.weight
                error += s.weight * diff
                if (s.interior) interiorError += diff
            }
            if (visibleWeight <= 0.0) return null
            val meanError = error / visibleWeight
            val meanInterior = interiorError / interiorVisible
            val visibilityPenalty = 24.0 * (1.0 - interiorVisible.toDouble() / projectedInterior)
            val exposurePenalty = (if (withMotionPenalty) 0.14 else 0.35) * abs(deltaY)
            val scalePenalty = if (withMotionPenalty) {
                10.0 * abs(relScale - 1.0) + 6.0 * abs(relScale - initScale)
            } else {
                8.0 * abs(relScale - 1.0)
            }
            val motionPenalty = if (withMotionPenalty) {
                10.0 * hypot(dx - initDx, dy - initDy) + 2.5 * hypot(dx, dy) / scaleRatio.coerceAtLeast(0.5)
            } else 0.0
            val cost = meanError + visibilityPenalty + exposurePenalty + scalePenalty + motionPenalty
            return EvalResult(cost, meanInterior, meanError)
        }

        fun evaluate(
            dx: Double,
            dy: Double,
            relScale: Double,
            withMotionPenalty: Boolean,
            minVisRatio: Double = 0.25,
        ) {
            val res = scoreAt(dx, dy, relScale, withMotionPenalty, minVisRatio) ?: return
            if (res.cost < bestCost) {
                bestCost = res.cost
                bestInteriorError = res.interiorError
                bestTotalError = res.totalError
                bestDx = dx
                bestDy = dy
                bestScale = relScale
            }
        }

        val baseline = scoreAt(initDx, initDy, initScale, withMotionPenalty = true)
        if (baseline != null) {
            bestCost = baseline.cost
            bestInteriorError = baseline.interiorError
            bestTotalError = baseline.totalError
        }

        fun search(
            aroundDx: Double,
            aroundDy: Double,
            scales: List<Double>,
            reach: Int,
            step: Double,
            withMotionPenalty: Boolean = true,
        ) {
            for (relScale in scales) {
                for (iy in -reach..reach) {
                    val dy = aroundDy + iy * step
                    for (ix in -reach..reach) {
                        evaluate(aroundDx + ix * step, dy, relScale, withMotionPenalty)
                    }
                }
            }
        }

        val coarseScales = buildList {
            add(initScale)
            val smaller = (initScale * 0.84).coerceIn(MIN_SCALE, MAX_SCALE)
            val larger = (initScale * 1.18).coerceIn(MIN_SCALE, MAX_SCALE)
            if (abs(smaller - initScale) > 0.03) add(smaller)
            if (abs(larger - initScale) > 0.03) add(larger)
            if (abs(1.0 - initScale) > 0.08) add(1.0)
        }

        // Look nearby first. A good, recent match should never compete with a
        // duplicate entering at the original position on the other side of the frame.
        val exact = recent && bestCost < .01
        fun strongNearbyMatch() = bestInteriorError <= EARLY_REACQUIRE_ERROR &&
            bestTotalError <= REACQUIRE_TOTAL_ERROR &&
            templateConsistent(projected, image, projectedCenter.x + bestDx, projectedCenter.y + bestDy, bestScale)
        var local = exact
        if (recent && !local) {
            search(nearDx, nearDy, listOf(initScale), reach = 3, step = .014)
            local = strongNearbyMatch()
            if (!local) {
                // A coarse sample can straddle a high-contrast edge. Test the
                // nearest whole-pixel translations before widening the search.
                val x = kotlin.math.round(nearDx * image.width)
                val y = kotlin.math.round(nearDy * image.height)
                for (j in -2..2) for (i in -2..2) {
                    evaluate((x+i) / image.width, (y+j) / image.height, 1.0, withMotionPenalty = true)
                }
                local = strongNearbyMatch()
            }
        }
        if (!local) {
            search(initDx, initDy, coarseScales, reach = 7, step = 0.028)
            if (hypot(initDx, initDy) > 0.045 && bestInteriorError > EARLY_REACQUIRE_ERROR) {
                search(0.0, 0.0, listOf(1.0, initScale), reach = 4, step = 0.028)
            }
        }

        var reacquired = false
        if (!bestCost.isFinite() || bestInteriorError > EARLY_REACQUIRE_ERROR) {
            // Fast full-frame coarse re-acquisition scan whenever local error climbs (prevents sticking to dark/text background).
            val localCost = bestCost
            val localInterior = bestInteriorError
            val localTotal = bestTotalError
            val localDx = bestDx
            val localDy = bestDy
            val localScale = bestScale
            bestCost = Double.POSITIVE_INFINITY
            bestInteriorError = Double.POSITIVE_INFINITY
            bestTotalError = Double.POSITIVE_INFINITY
            val reacquireScales = if (scaleRatio > 1.35) listOf(1.0, 0.76) else listOf(1.0)
            for (relScale in reacquireScales) {
                var cy = 0.06
                while (cy <= 0.94) {
                    var cx = 0.06
                    while (cx <= 0.94) {
                        evaluate(cx - projectedCenter.x, cy - projectedCenter.y, relScale, withMotionPenalty = false, minVisRatio = 0.50)
                        cx += 0.055
                    }
                    cy += 0.055
                }
            }
            if (bestCost.isFinite() && bestInteriorError <= REACQUIRE_INTERIOR_ERROR &&
                (!localCost.isFinite() || bestInteriorError < localInterior - 3.0)
            ) {
                reacquired = true
            } else if (localCost.isFinite() && localInterior <= MAX_INTERIOR_ERROR) {
                bestCost = localCost
                bestInteriorError = localInterior
                bestTotalError = localTotal
                bestDx = localDx
                bestDy = localDy
                bestScale = localScale
            } else {
                reacquired = true
            }
        }
        val acceptInterior = if (reacquired) REACQUIRE_INTERIOR_ERROR else MAX_INTERIOR_ERROR
        val acceptTotal = if (reacquired) REACQUIRE_TOTAL_ERROR else MAX_TOTAL_ERROR
        if (!bestCost.isFinite() || bestInteriorError > acceptInterior || bestTotalError > acceptTotal) {
            wasMatched = false
            pendingJumpDx = null
            pendingJumpDy = null
            return TrackedShift(initDx, initDy, current.lens, current.timeNs, matched = false, scale = initScale)
        }

        // Fine pass around coarse optimum (translation + fine scale).
        val coarseDx = bestDx
        val coarseDy = bestDy
        val coarseScale = bestScale
        val fineScales = buildList {
            add(coarseScale)
            val lo = (coarseScale - 0.06).coerceIn(MIN_SCALE, MAX_SCALE)
            val hi = (coarseScale + 0.06).coerceIn(MIN_SCALE, MAX_SCALE)
            if (abs(lo - coarseScale) > 0.01) add(lo)
            if (abs(hi - coarseScale) > 0.01) add(hi)
        }
        if (!exact) search(coarseDx, coarseDy, fineScales, reach = if (local) 2 else 3,
            step = 0.006, withMotionPenalty = !reacquired)
        if (!bestCost.isFinite() || bestInteriorError > acceptInterior || bestTotalError > acceptTotal) {
            wasMatched = false
            pendingJumpDx = null
            pendingJumpDy = null
            return TrackedShift(initDx, initDy, current.lens, current.timeNs, matched = false, scale = initScale)
        }

        val moveDist = hypot(bestDx - initDx, bestDy - initDy)
        val scaleDist = abs(bestScale - initScale)

        // Hysteresis guard against ping-pong on repetitive/screen textures:
        // 1) Small moves within deadband stay anchored when improvement is marginal.
        // 2) Large sudden jumps (> 0.09) while currently locked require either a decisive cost win
        //    over baseline or confirmation below before moving the displayed location.
        if (!reacquired && baseline != null && baseline.interiorError <= MAX_INTERIOR_ERROR) {
            val improvement = baseline.cost - bestCost
            if (moveDist < 0.032 && scaleDist < 0.05 && improvement < 2.2) {
                bestDx = initDx
                bestDy = initDy
                bestScale = initScale
            } else if (moveDist > 0.085 && improvement < 4.5) {
                bestDx = initDx
                bestDy = initDy
                bestScale = initScale
            }
        }

        if (!outline.person && lostObjectContrast(projected, image, projectedCenter.x + bestDx,
                projectedCenter.y + bestDy, bestScale)) {
            wasMatched = false
            pendingJumpDx = null
            pendingJumpDy = null
            return TrackedShift(initDx, initDy, current.lens, current.timeNs, matched = false, scale = initScale)
        }
        val postGuardDist = hypot(bestDx - initDx, bestDy - initDy)
        val jumpGuardThreshold = 0.14 * scaleRatio.coerceAtLeast(1.0)
        if (wasMatched && postGuardDist > jumpGuardThreshold) {
            val prevPendingX = pendingJumpDx
            val prevPendingY = pendingJumpDy
            val nearPending = prevPendingX != null && prevPendingY != null &&
                hypot(bestDx - prevPendingX, bestDy - prevPendingY) <= 0.09 * scaleRatio.coerceAtLeast(1.0)
            if (!nearPending) {
                pendingJumpDx = bestDx
                pendingJumpDy = bestDy
                return TrackedShift(initDx, initDy, current.lens, lastTimeNs, matched = true,
                    scale = initScale, displayOnly = true)
            }
        }
        pendingJumpDx = null
        pendingJumpDy = null

        val consistent = templateConsistent(projected, image, projectedCenter.x + bestDx, projectedCenter.y + bestDy, bestScale)
        // A cheap colour match on the background must not move the search origin
        // while we wait for a detector measurement from the same camera frame.
        if (appearance != null && !consistent) {
            wasMatched = false
            return TrackedShift(initDx, initDy, current.lens, lastTimeNs, matched = false,
                scale = initScale, templateConsistent = false)
        }
        val dtMs = ((current.timeNs - lastTimeNs) / 1_000_000.0).coerceIn(1.0, 250.0)
        if (recent && consistent && !reacquired && postGuardDist in 0.004..0.125 && elapsed in 8_000_000L..150_000_000L) {
            travel = Travel(bestDx - initDx, bestDy - initDy, elapsed)
        }
        val alpha = if (reacquired && !wasMatched) 1.0
            else (1.0 - kotlin.math.exp(-dtMs / 32.0)).coerceIn(0.32, 0.88)
        val scaleAlpha = if (reacquired && !wasMatched) 0.75 else (alpha * 0.60).coerceIn(0.22, 0.60)
        lastDx = initDx + alpha * (bestDx - initDx)
        lastDy = initDy + alpha * (bestDy - initDy)
        lastScale = (initScale + scaleAlpha * (bestScale - initScale)).coerceIn(MIN_SCALE, MAX_SCALE)
        lastLensFx = current.lens.fx
        lastLensFy = current.lens.fy
        lastTimeNs = current.timeNs
        wasMatched = true
        return TrackedShift(lastDx, lastDy, current.lens, current.timeNs, matched = true, scale = lastScale,
            templateConsistent = consistent)
    }

    // Include the boundary ring: a plain object may only have contrast along its silhouette.
    // Check channel spans, not brightness. Four levels leave room for small compression noise.
    private fun lostObjectContrast(samples: List<ProjectedSample>, image: SubjectPixels,
        x: Double, y: Double, scale: Double): Boolean {
        for (channel in 16 downTo 0 step 8) {
            var low = 255
            var high = 0
            for (s in samples) {
                val live = image.atSmooth(x + s.ox * scale, y + s.oy * scale) ?: continue
                val value = (live shr channel) and 255
                low = minOf(low, value)
                high = maxOf(high, value)
                if (high - low >= 4) return false
            }
        }
        return true
    }

    // A wall can match the average colour of clothing. Check spatial contrast once at the
    // winning location, removing the mean of each channel to tolerate exposure changes.
    private fun templateConsistent(samples: List<ProjectedSample>, image: SubjectPixels,
        x: Double, y: Double, scale: Double): Boolean {
        var covariance = 0.0
        var energy = 0.0
        for (channel in 0..16 step 8) {
            var n = 0
            var sumA = 0.0
            var sumB = 0.0
            for (s in samples) {
                if (!s.interior) continue
                val live = image.at(x + s.ox * scale, y + s.oy * scale) ?: continue
                val a = (s.color shr channel) and 255
                val b = (live shr channel) and 255
                n++
                sumA += a
                sumB += b
                covariance += a * b
                energy += a * a + b * b
            }
            if (n < 4) return false
            covariance -= sumA * sumB / n
            energy -= (sumA * sumA + sumB * sumB) / n
        }
        return energy > 0 && 2 * covariance >= 0.70 * energy
    }

    /**
     * Phase 2.1 detection + tracking fusion:
     * Periodically re-anchors the color template tracker against MediaPipe object/person detections
     * of the same semantic category, correcting drift and recovering after occlusion/turns.
     */
    fun reconfirmWithDetections(
        current: Observation,
        detections: List<DetectedObject>,
        baseShift: TrackedShift,
        detectedNs: Long = current.timeNs,
        detectedPixels: SubjectPixels? = null,
        detectedFaces: List<TrackedFace> = emptyList(),
    ): TrackedShift {
        fun unconfirmed(): TrackedShift {
            if (!needsDetection) return baseShift
            lastBodyDetectionNs = null
            wasMatched = false
            return baseShift.copy(matched = false)
        }
        if (detections.isEmpty() || targetCategoryZh == "合照" || current.timeNs - detectedNs !in 0..RECHECK_WINDOW_NS) return unconfirmed()
        // Never confirm a portrait against pixels from a later frame or the category alone.
        if (appearance != null && detectedPixels == null) return unconfirmed()
        // A correction from before a stall keeps its capture time. Applying it
        // to a fresh portrait would immediately expire the newly recovered lock.
        if (appearance != null && !needsDetection && baseShift.confirmed &&
            baseShift.timeNs - detectedNs > RotationGuidance.FRESH_NS) return baseShift
        if (needsDetection && lastBodyDetectionNs?.let { detectedNs <= it } == true) return baseShift
        val now = snapshot(current, baseShift) ?: return baseShift
        val past = if (detectedNs == current.timeNs) now else history.lastOrNull { it.observation.timeNs == detectedNs }
            // Before the first template measurement a stationary source is the only available estimate.
            ?: history.singleOrNull()?.takeIf { it.observation == source && !baseShift.matched &&
                detectedNs - source.timeNs in 0..100_000_000L && current.pose == source.pose && current.lens == source.lens }
            ?: return baseShift
        if (past.observation.lens != current.lens || past.observation.pose.degreesTo(current.pose) > 4.0) return baseShift
        val matching = detections.filter { det ->
            val area = (det.box.right - det.box.left) * (det.box.bottom - det.box.top)
            if (targetIsPerson) {
                det.isPerson
            } else if (!targetCategoryZh.isNullOrBlank() && targetCategoryZh !in GENERIC_OR_BG_LABELS) {
                !det.isPerson && det.labelZh == targetCategoryZh && area <= 0.78
            } else {
                // Foreground generic/custom subject: never let a full-screen monitor/table hijack it.
                !det.isPerson && det.labelZh !in BACKGROUND_LABELS && area <= 0.65
            }
        }
        if (matching.isEmpty()) return unconfirmed()

        val width = (outline.bounds.right - outline.bounds.left) * past.scale * past.observation.lens.fx / source.lens.fx
        val height = (outline.bounds.bottom - outline.bounds.top) * past.scale * past.observation.lens.fy / source.lens.fy
        val maxDist = width.coerceIn(0.10, 0.24)
        val nearby = faceAtEstimate(past, detectedFaces)
        // A weak body can still explain the existing outfit and position better
        // than a bystander. Let it compete without granting it a measurement.
        val scoreFloor = if (appearance != null) .35f else .50f
        val ranked = matching.mapNotNull { det ->
            val distance = det.box.center().distance(past.center)
            // A missing body is common when people overlap. A face from the
            // same capture can veto a jump, never authorize a replacement.
            if (nearby != null && distance > .10 &&
                (abs(det.box.center().x - nearby.x) > .45 * (det.box.right - det.box.left) ||
                    nearby.y !in det.box.top..det.box.bottom)) return@mapNotNull null
            val wr = (det.box.right - det.box.left) / width
            val hr = (det.box.bottom - det.box.top) / height
            if (distance !in 0.0..maxDist || wr !in 0.45..2.2 || hr !in 0.45..2.2 || det.score !in scoreFloor..1f) null
            else {
                val difference = if (appearance != null && detectedPixels != null)
                    appearance.difference(detectedPixels, det.box) else 0.0
                if (difference > MAX_APPEARANCE_ERROR) return@mapNotNull null
                val sizeError = abs(kotlin.math.ln(wr)) + abs(kotlin.math.ln(hr))
                det to (0.55 * det.score + 0.32 * (1 - distance / maxDist) - 0.13 * sizeError - .018 * difference)
            }
        }.sortedByDescending { it.second }
        val best = ranked.firstOrNull() ?: return unconfirmed()
        if (best.first.score < .50f) return unconfirmed()
        if (best.second - (ranked.getOrNull(1)?.second ?: -1.0) < 0.08) {
            if (needsDetection) return unconfirmed()
            return if (baseShift.matched) baseShift.copy(matched = false) else baseShift
        }

        val detected = best.first.box.center()
        val stationaryAnchor = detectedNs == current.timeNs && source.pose == current.pose &&
            source.lens == current.lens && detected.distance(center) < 1e-12
        val bodyCheck = appearance != null && detectedPixels != null
        val bodyScale = if (bodyCheck) {
            val b = best.first.box
            // Prefer the longer dimension: sleeves and outstretched arms change width abruptly.
            val ratio = if (height * detectedPixels.height >= width * detectedPixels.width)
                (b.bottom - b.top) / height else (b.right - b.left) / width
            (past.scale * ratio).coerceIn(MIN_SCALE, MAX_SCALE)
        } else baseShift.scale
        if (!needsDetection && baseShift.matched && detected.distance(past.center) < 0.035 &&
            abs(bodyScale - past.scale) < .12 && !stationaryAnchor) return baseShift
        val projection = RotationProjection(past.observation, current)
        val measured = projection.project(detected) ?: return baseShift
        val expected = projection.project(past.center) ?: return baseShift
        val blend = if (baseShift.matched && !needsDetection) 0.65 else 1.0
        lastDx = if (stationaryAnchor) 0.0 else baseShift.dx + blend * (measured.x - expected.x)
        lastDy = if (stationaryAnchor) 0.0 else baseShift.dy + blend * (measured.y - expected.y)
        lastLensFx = current.lens.fx
        lastLensFy = current.lens.fy
        if (bodyCheck) {
            lastScale = (baseShift.scale + blend * (bodyScale - past.scale)).coerceIn(MIN_SCALE, MAX_SCALE)
        } else if (needsDetection) {
            lastScale = ((best.first.box.right - best.first.box.left) / width * past.scale).coerceIn(MIN_SCALE, MAX_SCALE)
        }
        lastTimeNs = detectedNs
        travel = null
        // A textureless portrait requires a second fresh, unambiguous detection.
        lastDisplayOnly = when {
            !bodyCheck -> false
            needsDetection -> lastBodyDetectionNs?.let { detectedNs - it in 1..RotationGuidance.FRESH_NS } != true
            else -> !baseShift.confirmed
        }
        if (bodyCheck && needsDetection) lastBodyDetectionNs = detectedNs
        wasMatched = true
        pendingJumpDx = null
        pendingJumpDy = null
        val corrected = TrackedShift(
            dx = lastDx,
            dy = lastDy,
            lens = current.lens,
            timeNs = detectedNs,
            matched = true,
            scale = lastScale,
            displayOnly = lastDisplayOnly,
        )
        // The next asynchronous detection may already be running on this frame.
        // Compare it to the corrected position, not the pre-correction estimate.
        if (history.lastOrNull()?.observation?.timeNs == current.timeNs) {
            snapshot(current, corrected)?.let { history[history.lastIndex] = it }
        }
        return corrected
    }

    private fun faceAtEstimate(past: Snapshot, faces: List<TrackedFace>): Uv? {
        if (faces.isEmpty()) return null
        val sample = recentFace?.takeIf { it.confirmedLook != null } ?: return null
        val sx = past.scale * past.observation.lens.fx / source.lens.fx
        val sy = past.scale * past.observation.lens.fy / source.lens.fy
        val predicted = Uv(past.center.x - sample.offset.x * sx, past.center.y - sample.offset.y * sy)
        val width = sample.referenceWidth * sx
        return faces.singleOrNull {
            (it.box.right - it.box.left) / width in .65..1.5 &&
                it.box.center.distance(predicted) < (.55 * width).coerceIn(.03, .13)
        }?.box?.center
    }

    companion object {
        const val RECHECK_WINDOW_NS = 350_000_000L
        private const val FACE_BRIDGE_NS = 650_000_000L
        private const val MIN_SCALE = 0.50
        private const val MAX_SCALE = 2.0
        private const val MAX_EXPOSURE_SHIFT = 22.0
        private const val MAX_APPEARANCE_ERROR = 22.0
        private const val EARLY_REACQUIRE_ERROR = 25.0
        private const val MAX_INTERIOR_ERROR = 34.0
        private const val MAX_TOTAL_ERROR = 42.0
        private const val REACQUIRE_INTERIOR_ERROR = 28.0
        private const val REACQUIRE_TOTAL_ERROR = 36.0
        private val BACKGROUND_LABELS = setOf("屏幕", "电脑", "餐桌", "床", "沙发")
        private val GENERIC_OR_BG_LABELS = setOf("物体", "所选主体", "前景主体", "主体", "屏幕", "电脑", "餐桌", "床", "沙发")

        private fun colorError(live: Int, template: Int, deltaY: Double): Double {
            val yDiff = abs(((live shr 16) - (template shr 16)) - deltaY)
            val uDiff = abs((live shr 8 and 255) - (template shr 8 and 255))
            val vDiff = abs((live and 255) - (template and 255))
            return 0.55 * yDiff + uDiff + vDiff
        }

        // Keep template rejection strict. A detection-only track starts without visual evidence.
        fun forGuidance(outline: SubjectOutline, image: SubjectPixels, person: Boolean, category: String?,
            capturedFace: TrackedFace? = null): SubjectTracker {
            val tracker = from(outline, image, person, category)
                ?: SubjectTracker(outline, image, emptyList(), outline.bounds.center(), person, category)
            // The selected ID can disappear before the first live frame. Keep
            // the original timestamp and outfit, without marking any live match.
            val face = capturedFace?.takeIf { (it.id ?: -1) >= 0 && tracker.appearance != null &&
                outline.containsAtCapture(it.box.center) } ?: return tracker
            val point = face.box.center
            tracker.rememberConfirmed(FaceSample(tracker.source, face, 1.0,
                Uv(tracker.center.x - point.x, tracker.center.y - point.y),
                face.box.right - face.box.left, tracker.appearance))
            return tracker
        }

        fun from(
            outline: SubjectOutline,
            image: SubjectPixels,
            targetIsPerson: Boolean = false,
            targetCategoryZh: String? = null,
        ): SubjectTracker? {
            val b = outline.bounds
            val padX = ((b.right - b.left) * 0.14).coerceIn(0.02, 0.06)
            val padY = ((b.bottom - b.top) * 0.14).coerceIn(0.02, 0.06)
            val left = (b.left - padX).coerceAtLeast(0.01)
            val right = (b.right + padX).coerceAtMost(0.99)
            val top = (b.top - padY).coerceAtLeast(0.01)
            val bottom = (b.bottom + padY).coerceAtMost(0.99)
            val samples = ArrayList<Sample>(49)
            var interiorCount = 0
            for (row in 0 until 7) {
                for (col in 0 until 7) {
                    val p = Uv(
                        left + (col + 0.5) * (right - left) / 7.0,
                        top + (row + 0.5) * (bottom - top) / 7.0,
                    )
                    val inside = outline.containsAtCapture(p)
                    val color = image.atSmooth(p.x, p.y) ?: continue
                    if (inside) {
                        interiorCount++
                        samples.add(Sample(p, color, 1.0, interior = true))
                    } else {
                        samples.add(Sample(p, color, 0.45, interior = false))
                    }
                }
            }
            if (interiorCount < 5 || samples.size < 8) return null
            val interior = samples.filter { it.interior }
            val hasTexture = listOf(16, 8, 0).any { shift ->
                val values = interior.map { (it.color ushr shift) and 255 }
                val mean = values.average()
                values.sumOf { abs(it - mean) } / values.size >= 4.0
            }
            if (!hasTexture) return null
            // On a synthetic rectangle, parallel stripes do not localize motion along the stripe.
            if (!outline.hasFullCaptureContour) {
                fun axisContrast(dx: Double, dy: Double) = interior.mapNotNull { sample ->
                    image.atSmooth(sample.p.x + dx, sample.p.y + dy)?.let { colorError(it, sample.color, 0.0) }
                }.average()
                if (axisContrast((b.right - b.left) * 0.13, 0.0) < 2.0 ||
                    axisContrast(0.0, (b.bottom - b.top) * 0.13) < 2.0) return null
            }
            return SubjectTracker(outline, image, samples, b.center(), targetIsPerson, targetCategoryZh)
        }
    }
}
