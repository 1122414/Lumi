package com.lumi.camera.shotplan

import com.lumi.camera.guidance.RotationProjection
import com.lumi.camera.guidance.Uv
import com.lumi.camera.vision.CaptureAxes
import com.lumi.camera.vision.FaceBox
import com.lumi.camera.vision.center
import com.lumi.camera.vision.corners
import com.lumi.camera.vision.LightPosition
import com.lumi.camera.vision.SceneFrame
import com.lumi.camera.vision.SubjectPixels
import kotlin.math.abs

// Zero-network (< 15ms) on-device composition baseline.
// Guarantees instant framing guidance while cloud VLM is thinking AND full offline usability in
// airplane mode, elevators, scenic spots with weak signal, or before any API key is configured.
internal object OnDeviceCompositionAdvisor {

    fun advise(
        frame: SceneFrame,
        candidates: List<SubjectCandidate>,
        preset: CompositionPreset,
        currentZoom: Float,
        zoomStops: List<Float>,
        tapUv: Uv? = null,
        preferredThird: CompositionChoice = CompositionChoice.LEFT_THIRD,
        sideMemory: ThirdSideMemory? = null,
    ): Recommendation? {
        val explicit = candidates.firstOrNull { it.userPicked }
        if (explicit?.syntheticTap == true || tapUv != null && explicit == null) return null
        val candidate = explicit ?: candidates.firstOrNull {
            when {
                it.isGroup -> it.members.size >= 2 && it.members.all { member -> member.hasPersonEvidence(frame) }
                it.person -> it.hasPersonEvidence(frame)
                else -> it.confidence >= 0.35f
            }
        } ?: candidates.firstOrNull { it.person && !it.isGroup }?.takeUnless { frame.faces.size >= 2 }
        val picked = candidate?.toSelectedSubject() ?: fallbackSubject(frame) ?: return null
        val box = frame.axes.box(picked.bounds)
        val scene = if (preset == CompositionPreset.AUTO) portraitBackdrop(frame, candidate, box) else null
        val framing = FramingGeometry(frame.axes, FramingAnchors.from(candidate, frame.axes)?.copy(scenicCenter = scene) ?:
            if (picked.person) FramingAnchors(if (frame.faces.size > 1) ShotScale.GROUP else ShotScale.HALF_BODY,
                frame.faces.singleOrNull()?.let(frame.axes::box)) else null)
        val cx = (box.left + box.right) / 2.0
        val cy = (box.top + box.bottom) / 2.0
        val w = (box.right - box.left).coerceIn(0.02, 1.0)
        val h = (box.bottom - box.top).coerceIn(0.02, 1.0)
        val faceCount = when {
            candidate?.isGroup == true -> maxOf(2, candidate.members.size)
            candidate?.person == true -> 1
            candidate != null -> 0
            else -> frame.faces.size
        }
        val lightPos = frame.lumaStats?.lightGuidance?.position
        val rollDeg = frame.observation?.pose?.effectiveRollDeg(frame.axes.turns, 0) ?: 0.0

        val eye = framing.anchors?.eyeY
        val neutralPortrait = preset == CompositionPreset.AUTO && faceCount == 1 && picked.person &&
            eye != null && eye in 0.26..0.43 && abs(cx - .50) <= .10 &&
            box.top in 0.08..0.22 && box.bottom <= .95 && w in 0.22..0.76 &&
            candidate?.headEulerAngleY?.let { abs(it) <= 10f } == true
        val balancedPortrait = neutralPortrait && eye in 0.29..0.40 &&
            abs(cx - .50) <= .045 && w >= .26
        val trim = if (neutralPortrait && frame.lumaStats?.horizonCrossesHead != true)
            cleanerPortraitEdge(frame, framing, picked.bounds) else null
        val proposed = trim?.choice ?: if (scene != null) CompositionChoice.SCENIC_PORTRAIT
        else if (balancedPortrait) CompositionChoice.KEEP else resolveChoice(
            box = box,
            cx = cx,
            cy = cy,
            w = w,
            h = h,
            isPerson = picked.person,
            faceCount = faceCount,
            preset = preset,
            third = if (preset == CompositionPreset.RULE_OF_THIRDS) preferredThird else
                portraitThird(frame, candidate, box, sideMemory),
        ).withBodyEvidence(picked.person, candidate?.legs?.supportsFullBody == true)

        val obs = frame.observation
        val choice = proposed.takeIf { obs == null || framing.safe(obs, picked.bounds, it, 1.0) } ?: CompositionChoice.KEEP
        val feasibleStops = zoomStops.filter { it == currentZoom ||
            currentZoom > 0f && (obs == null || framing.safe(obs, picked.bounds, choice, (it / currentZoom).toDouble())) }
        val suggestedZoom = if (scene != null || choice == CompositionChoice.SCENIC_PORTRAIT) null else resolveZoomSuggestion(
            w = w,
            h = h,
            isPerson = picked.person,
            faceCount = faceCount,
            preset = preset,
            currentZoom = currentZoom,
            zoomStops = (feasibleStops + currentZoom).distinct().sorted(),
        )

        val pitchDeg = frame.observation?.pose?.elevationDeg(front = frame.observation.lens.front)
        val directorCue = if (picked.person && frame.lumaStats?.horizonCrossesHead == true) {
            DirectorCue.HEAD_HORIZON
        } else resolveDirectorCue(
            isPerson = picked.person,
            rollDeg = rollDeg,
            pitchDeg = pitchDeg,
            lightPosition = lightPos,
            choice = choice,
            backgroundClutter = frame.backgroundClutter.takeUnless { picked.person },
        )

        val poseSilhouette = PoseSilhouette.inferForPortrait(
            choice = choice,
            faceCount = faceCount,
            isPerson = picked.person,
        )

        val reason = trim?.takeIf { it.choice == choice }?.reason ?:
            if (scene != null) "保留远景层次" else buildReason(picked.name, choice, faceCount)
        val aim = framing.aim(picked.bounds, choice)

        return Recommendation.offline(
            aimPoint = aim,
            reason = reason,
            subject = picked,
            candidate = candidate,
            choice = choice,
            suggestedZoom = suggestedZoom,
            directorCue = directorCue,
            poseSilhouette = poseSilhouette,
        ).copy(framing = framing)
    }

    private data class EdgeTrim(val choice: CompositionChoice, val reason: String)

    // Only recommend a turn for evidence we can actually move outside the saved frame.
    // Pixels on the newly revealed side are unknown. Never score them as clean space.
    private fun cleanerPortraitEdge(frame: SceneFrame, framing: FramingGeometry, bounds: FaceBox): EdgeTrim? {
        val source = frame.observation ?: return null
        val axes = frame.axes
        val subject = axes.box(framing.required(bounds))
        fun check(left: Boolean): EdgeTrim? {
            val choice = if (left) CompositionChoice.LEFT_THIRD else CompositionChoice.RIGHT_THIRD
            if (!framing.safe(source, bounds, choice, 1.0)) return null
            val target = framing.target(source, bounds, choice, 1.0, framing.aim(bounds, choice))
            if (target.pose.degreesTo(source.pose) > 16.0) return null
            val projection = RotationProjection(source, target)
            fun outside(p: Uv): Boolean {
                val x = axes.point(projection.project(p) ?: return false).x
                return if (left) x < -.005 else x > 1.005
            }
            val faces = frame.faces.filter { face ->
                val b = axes.box(face)
                if (left) b.right < subject.left else b.left > subject.right
            }
            // Do not trade a visible bystander for half a face at the new edge.
            if (faces.any { it.corners.any(::outside) && !it.corners.all(::outside) }) return null
            if (faces.any { it.corners.all(::outside) }) return EdgeTrim(choice, "避开边缘人脸")

            val pixels = frame.pixels ?: return null
            if (minOf(pixels.width,pixels.height) < 48) return null
            val space = if (left) subject.left else 1 - subject.right
            if (space < .18) return null
            fun point(x: Double, y: Double) = axes.inverse.point(Uv(if (left) x else 1 - x, y))
            fun luma(p: Uv) = pixels.atSmooth(p.x,p.y)?.ushr(16)
            var bright = 0
            var removed = 0
            var rows = 0
            for (row in 1..12) {
                val y = .08 + row * .06
                val reference = luma(point(minOf(.23, space - .025), y)) ?: continue
                var inRow = 0
                for (col in 0..7) {
                    val p = point(.0125 + .020 * col, y)
                    val light = luma(p) ?: continue
                    if (light < 218 || light - reference < 60) continue
                    bright++
                    if (outside(p)) { removed++; inRow++ }
                }
                if (inRow >= 2) rows++
            }
            return if (rows >= 3 && removed >= 10 && removed >= bright * .80)
                EdgeTrim(choice, "避开边缘亮斑") else null
        }
        val left = check(true)
        val right = check(false)
        return if (left != null && right != null) null else left ?: right
    }

    private fun fallbackSubject(frame: SceneFrame): SelectedSubject? {
        // 2. Multi-person group: build union subject so nobody gets cut off
        if (frame.faces.size >= 2) {
            val union = SubjectCandidates.unionOf(frame.faces)
            if (union != null) {
                val expanded = frame.axes.inverse.box(expandFaceToBody(frame.axes.box(union), isGroup = true))
                return SelectedSubject.fromBox(
                    name = "合影",
                    person = true,
                    box = expanded,
                    seed = Uv((expanded.left + expanded.right) / 2.0, (expanded.top + expanded.bottom) / 2.0),
                )
            }
        }

        // 4. Single live face directly from ML Kit
        frame.box?.let { face ->
            val body = frame.axes.inverse.box(expandFaceToBody(frame.axes.box(face), isGroup = false))
            return SelectedSubject.fromBox(
                name = "人物",
                person = true,
                box = body,
                seed = Uv((face.left + face.right) / 2.0, (face.top + face.bottom) / 2.0),
            )
        }

        // 6. Pure edge/contrast saliency fallback from SubjectPixels (architecture / landscape / tabletop)
        val salient = frame.pixels?.let(::estimateSalientBox) ?: return null
        return SelectedSubject.fromBox(
            name = "焦点",
            person = false,
            box = salient,
            seed = Uv((salient.left + salient.right) / 2.0, (salient.top + salient.bottom) / 2.0),
        )
    }

    internal class ThirdSideMemory {
        var id: Int? = null
        var side: CompositionChoice? = null
        var geometry: Pair<CaptureAxes, Boolean>? = null
        var center: Uv? = null
        var timestamp = Long.MIN_VALUE
    }

    private fun portraitThird(frame: SceneFrame, c: SubjectCandidate?, box: FaceBox,
        memory: ThirdSideMemory?): CompositionChoice {
        val left = CompositionChoice.LEFT_THIRD
        val right = CompositionChoice.RIGHT_THIRD
        val mirror = frame.geometry.mirrored
        val face = frame.trackedFaces.singleOrNull { c?.matchesFace(it) == true }
        // ML Kit yaw is already upright and unmirrored. Positive points to camera-right.
        val yaw = c?.headEulerAngleY?.takeIf { c.confidence >= .60f &&
            abs(face?.headEulerAngleX ?: 0f) <= 22f }?.times(if (mirror) -1 else 1)
        val same = memory != null && memory.geometry == (frame.axes to mirror) &&
            memory.id == c?.associatedTrackingId && memory.center?.distance(box.center)?.let { it < .2 } == true &&
            frame.capturedNs - memory.timestamp in 0..10_000_000_000L
        val previous = memory?.side?.takeIf { same }
        val threshold = if (previous == null) 12f else 18f
        val side = when {
            yaw != null && yaw >= threshold -> left
            yaw != null && yaw <= -threshold -> right
            else -> {
                // Compare texture in the actual left/right background strips.
                fun activity(start: Double, end: Double): Double? {
                    val pixels = frame.pixels ?: return null
                    if (end - start < .06) return null
                    var sum = 0.0
                    for (i in 1..4) for (j in 1..6) {
                        val x = start + (end-start)*i/5
                        val y = j/7.0
                        val a = frame.axes.inverse.point(Uv(x,y))
                        val b = frame.axes.inverse.point(Uv(x+.01,y+.015))
                        sum += abs(((pixels.at(a.x,a.y) ?: return null) ushr 16) -
                            ((pixels.at(b.x,b.y) ?: return null) ushr 16))
                    }
                    return sum / 24
                }
                val contrast = (activity(.01,box.left) ?: 0.0) - (activity(box.right,.99) ?: 0.0)
                when {
                    contrast > (if (previous == right) 18 else 10) -> left
                    contrast < -(if (previous == left) 18 else 10) -> right
                    previous != null && abs(box.center.x - .5) < .10 -> previous
                    box.center.x <= .5 -> left
                    else -> right
                }
            }
        }
        if (memory != null && c?.person == true) {
            memory.side = side
            memory.id = c.associatedTrackingId
            memory.center = box.center
            memory.geometry = frame.axes to mirror
            memory.timestamp = frame.capturedNs
        }
        return side
    }

    private fun resolveChoice(
        box: FaceBox,
        cx: Double,
        cy: Double,
        w: Double,
        h: Double,
        isPerson: Boolean,
        faceCount: Int,
        preset: CompositionPreset,
        third: CompositionChoice,
    ): CompositionChoice {
        if (preset != CompositionPreset.AUTO) {
            preset.resolveChoice(box, null, third)?.let { return it }
        }
        // Multi-person group -> balance whole group safely
        if (faceCount >= 2) {
            return if (box.left < 0.06 || box.right > 0.94 || box.top < 0.06) {
                CompositionChoice.PULL_IN
            } else {
                CompositionChoice.GROUP_BALANCE
            }
        }
        // Edge-clipped subject -> pull safely back inside frame
        if (box.left < 0.05 || box.right > 0.95 || box.top < 0.04 || box.bottom > 0.96) {
            return CompositionChoice.PULL_IN
        }
        if (isPerson) {
            smallPortraitFraming(box)?.let { return it }
            // Wide scenic shot with distant small person -> scenic portrait
            if (w * h <= 0.065 && h <= 0.42 && cy >= 0.38) {
                return CompositionChoice.SCENIC_PORTRAIT
            }
            // Headroom check
            if (box.top < 0.09) return CompositionChoice.MORE_HEADROOM
            if (box.top > 0.34 && h >= 0.35) return CompositionChoice.TIGHT_TOP
            val targetThird = third
            val targetX = if (third == CompositionChoice.LEFT_THIRD) 0.36 else 0.64
            return if (abs(cx - targetX) <= 0.06 && box.top in 0.11..0.28) {
                CompositionChoice.KEEP
            } else {
                targetThird
            }
        }
        // Objects / architecture / scenery
        if (w >= 0.48 && abs(cx - 0.50) <= 0.14) {
            return if (abs(cx - 0.50) <= 0.05 && abs(cy - 0.50) <= 0.08) {
                CompositionChoice.KEEP
            } else {
                CompositionChoice.LEADING_FRAME
            }
        }
        if (cy > 0.58 && h < 0.42) {
            return CompositionChoice.LOWER_THIRD
        }
        val preferLeft = cx <= 0.50
        val targetX = if (preferLeft) 0.36 else 0.64
        return if (abs(cx - targetX) <= 0.06) {
            CompositionChoice.KEEP
        } else if (preferLeft) {
            CompositionChoice.LEFT_THIRD
        } else {
            CompositionChoice.RIGHT_THIRD
        }
    }

    private fun resolveZoomSuggestion(
        w: Double,
        h: Double,
        isPerson: Boolean,
        faceCount: Int,
        preset: CompositionPreset,
        currentZoom: Float,
        zoomStops: List<Float>,
    ): Float? {
        if (zoomStops.size < 2) return null
        if (maxOf(w,h) > .94) return zoomStops.lastOrNull { it < currentZoom * .9f }
        if (isPerson && faceCount <= 1 && preset == CompositionPreset.AUTO) {
            return safePortraitZoom(w, h, currentZoom, zoomStops)
        }
        if (currentZoom > 1.35f) return null
        if (preset == CompositionPreset.SCENIC_SPACE) return null
        if (preset == CompositionPreset.CLOSEUP) {
            return zoomStops.firstOrNull { it in 1.8f..3.2f }
        }
        if (isPerson && faceCount == 1 && zoomForScenicPortrait(w, h)) {
            return zoomStops.firstOrNull { it in 1.8f..2.6f }
        }
        if (!isPerson && w < 0.18 && h < 0.18) {
            return zoomStops.firstOrNull { it in 1.8f..2.6f }
        }
        return null
    }

    fun zoomForScenicPortrait(w: Double, h: Double) = w < 0.24 && h < 0.38

    fun smallPortraitFraming(box: FaceBox): CompositionChoice? {
        if (box.top < 0.32 || !isSmallPortrait(box.right - box.left, box.bottom - box.top)) return null
        // With a very short box, centering can still add sky.
        return if ((box.top + box.bottom) / 2 < 0.5) CompositionChoice.TIGHT_TOP else CompositionChoice.CENTER
    }

    fun isSmallPortrait(w: Double, h: Double) = w * h <= 0.135 && h <= 0.45 && w < 0.40

    fun safePortraitZoom(w: Double, h: Double, currentZoom: Float, zoomStops: List<Float>): Float? {
        if (currentZoom <= 0f) return null
        return zoomStops.filter { stop ->
            val scale = stop / currentZoom
            scale >= 1.5f && w * scale <= 0.90 && h * scale <= 0.90
        }.minOrNull()
    }

    private fun resolveDirectorCue(
        isPerson: Boolean,
        rollDeg: Double,
        pitchDeg: Double?,
        lightPosition: LightPosition?,
        choice: CompositionChoice,
        backgroundClutter: Double?,
    ): DirectorCue? {
        if (abs(rollDeg) > 4.0) {
            return DirectorCue(DirectorCategory.FRAMING, if (isPerson) "轻轻调平手机" else "调平水平线，建筑线条更笔直")
        }
        if (choice == CompositionChoice.LOW_ANGLE_TALL && pitchDeg != null && pitchDeg < -8.0) {
            return DirectorCue(DirectorCategory.FRAMING, "手机放低一点，微微上仰更显高")
        }
        if ((choice == CompositionChoice.CENTER || choice == CompositionChoice.LEADING_FRAME) &&
            pitchDeg != null && abs(pitchDeg) > 16.0 && !isPerson) {
            return DirectorCue(DirectorCategory.FRAMING, "手机立直一点，减少建筑线条歪斜")
        }
        // Keep a cue in the saved plan. The viewfinder re-measures lighting as the camera moves.
        if (lightPosition == LightPosition.BACKLIT) {
            return DirectorCue(DirectorCategory.LIGHTING, if (isPerson) "留意逆光下的脸部细节" else "轻压曝光保留高光")
        }
        if (isPerson && lightPosition == LightPosition.TOP_HARSH) {
            return DirectorCue(DirectorCategory.LIGHTING, "选阴影边缘柔化顶光")
        }
        if (backgroundClutter != null && backgroundClutter > 0.65) {
            return DirectorCue(DirectorCategory.BACKGROUND, "稍微侧移半步避开杂乱背景")
        }
        return null
    }

    private fun buildReason(name: String, choice: CompositionChoice, faceCount: Int): String {
        val label = if (faceCount >= 2) "合影" else name
        return when (choice) {
            CompositionChoice.KEEP -> "$label·当前构图平衡"
            CompositionChoice.CENTER -> "$label·居中平衡"
            CompositionChoice.LEFT_THIRD -> "$label·左三分留白"
            CompositionChoice.RIGHT_THIRD -> "$label·右三分留白"
            CompositionChoice.TIGHT_TOP -> "$label·收紧顶部留白"
            CompositionChoice.MORE_HEADROOM -> "$label·上方留呼吸感"
            CompositionChoice.PULL_IN -> "$label·拉回安全区"
            CompositionChoice.LOWER_THIRD -> "$label·低三分显天空"
            CompositionChoice.GROUP_BALANCE -> "合影·重心均衡"
            CompositionChoice.SCENIC_PORTRAIT -> "$label·人景大留白"
            CompositionChoice.LEADING_FRAME -> "$label·线条对称聚焦"
            CompositionChoice.DIAGONAL -> "$label·对角延展动感"
            CompositionChoice.LOW_ANGLE_TALL -> "$label·贴底显高仰拍"
        }
    }

    private fun expandFaceToBody(face: FaceBox, isGroup: Boolean): FaceBox {
        val fw = (face.right - face.left).coerceAtLeast(0.04)
        val fh = (face.bottom - face.top).coerceAtLeast(0.04)
        val padX = if (isGroup) fw * 0.16 else fw * 0.65
        val padTop = fh * 0.25
        val padBottom = if (isGroup) fh * 1.1 else fh * 1.8
        return FaceBox(
            left = (face.left - padX).coerceIn(0.02, 0.94),
            top = (face.top - padTop).coerceIn(0.02, 0.90),
            right = (face.right + padX).coerceIn(0.06, 0.98),
            bottom = (face.bottom + padBottom).coerceIn(0.10, 0.98),
        )
    }

    private fun boxOutline(b: FaceBox): List<Uv> = listOf(
        Uv(b.left, b.top),
        Uv(b.right, b.top),
        Uv(b.right, b.bottom),
        Uv(b.left, b.bottom),
    )

    // Lightweight 6x8 grid contrast-gradient saliency estimator (< 1ms on 128-256px frame).
    internal fun estimateSalientBox(pixels: SubjectPixels): FaceBox? {
        val w = pixels.width
        val h = pixels.height
        if (w < 12 || h < 12) return null
        val cols = 6
        val rows = 8
        val cellW = w / cols
        val cellH = h / rows
        var bestEnergy = 0.0
        var bestCol = 2
        var bestRow = 3
        var totalEnergy = 0.0

        for (r in 0 until rows) {
            for (c in 0 until cols) {
                var energy = 0.0
                val x0 = c * cellW + 1
                val y0 = r * cellH + 1
                val x1 = ((c + 1) * cellW - 1).coerceAtMost(w - 2)
                val y1 = ((r + 1) * cellH - 1).coerceAtMost(h - 2)
                var samples = 0
                var y = y0
                while (y < y1) {
                    var x = x0
                    while (x < x1) {
                        val c0 = pixels.lumaAt(x, y)
                        val cx = pixels.lumaAt(x + 1, y)
                        val cy = pixels.lumaAt(x, y + 1)
                        energy += abs(c0 - cx) + abs(c0 - cy)
                        samples++
                        x += 2
                    }
                    y += 2
                }
                val avg = if (samples > 0) energy / samples else 0.0
                // Slight center-prior weight so random bright corners don't steal focus
                val dx = (c + 0.5) / cols - 0.5
                val dy = (r + 0.5) / rows - 0.5
                val weighted = avg * (1.0 - 0.35 * (dx * dx + dy * dy))
                totalEnergy += weighted
                if (weighted > bestEnergy) {
                    bestEnergy = weighted
                    bestCol = c
                    bestRow = r
                }
            }
        }
        val meanEnergy = totalEnergy / (cols * rows)
        if (bestEnergy < 8.0 || bestEnergy < meanEnergy * 1.15) return null
        val cx = (bestCol + 0.5) / cols
        val cy = (bestRow + 0.5) / rows
        return FaceBox(
            left = (cx - 0.18).coerceIn(0.06, 0.64),
            top = (cy - 0.18).coerceIn(0.06, 0.64),
            right = (cx + 0.18).coerceIn(0.36, 0.94),
            bottom = (cy + 0.18).coerceIn(0.36, 0.94),
        )
    }

    private fun SubjectPixels.lumaAt(x: Int, y: Int): Int {
        val uvx = (x + 0.5) / width
        val uvy = (y + 0.5) / height
        val yuv = at(uvx, uvy) ?: return 128
        return (yuv ushr 16) and 0xFF
    }
}
