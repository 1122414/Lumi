package com.lumi.camera.shotplan

import com.lumi.camera.camera.Crop
import com.lumi.camera.camera.Extent
import com.lumi.camera.camera.FrameGeometry
import com.lumi.camera.guidance.Lens
import com.lumi.camera.guidance.Observation
import com.lumi.camera.guidance.Pose
import com.lumi.camera.guidance.Uv
import com.lumi.camera.vision.*
import org.junit.Assert.*
import org.junit.Test

class RecognitionAccuracyTest {
    private val observation = Observation(0, Pose(1.0, 0.0, 0.0, 0.0), Lens(1.0, 1.0, 0.5, 0.5), null)
    private val frame = SceneFrame(1, 0, FrameGeometry(Extent(100, 100), Crop(0, 0, 100, 100), 0),
        observation, null, null)
    private val pixels = SubjectPixels(100, 100, IntArray(10000))
    private fun body(box: FaceBox, score: Float = 0.90f) = DetectedObject(box, "person", "人物", true, score)
    private fun advice(candidates: List<SubjectCandidate>, scene: SceneFrame = frame) =
        OnDeviceCompositionAdvisor.advise(scene, candidates, CompositionPreset.AUTO, 1f, emptyList())
    private fun mask(seed: Uv, filled: (Int, Int) -> Boolean) =
        ForegroundMask.at(100, 100, ByteArray(10000) { if (filled(it % 100, it / 100)) 0 else -1 }, seed)

    @Test fun missedTapUsesItsOwnComponentAndAFailedTapCannotBecomeAdvice() {
        val tap = Uv(0.724, 0.377)
        var calls = 0
        val figure = SubjectCandidates.build(emptyList(), emptyList(), tap, probe = { seed ->
            calls++
            assertEquals(tap, seed)
            mask(seed) { x, y -> x in 70..75 && y in 32..44 || x in 80..97 && y in 32..44 }
        }).single()
        assertEquals(1, calls)
        assertEquals(FaceBox(.70, .32, .76, .45), figure.box)
        assertEquals(tap, figure.seed)
        assertTrue(figure.userPicked && !figure.syntheticTap && figure.confidence < 1f)
        assertEquals(figure, advice(listOf(figure))!!.candidate)
        val missed = SubjectCandidates.build(emptyList(), listOf(FaceBox(.1,.1,.3,.3)), tap, probe = { null })
        assertTrue(missed.first().syntheticTap)
        assertEquals(0f, missed.first().confidence, 0f)
        assertNull(advice(missed))
        assertTrue(Recommendation.evaluateCandidate(mapOf("candidate" to 1, "choice" to "keep", "reason" to "居中"), missed)
            is PlanResult.Rejected)
    }

    @Test fun edgeTapsKeepTheirExactSeedsInTheFourVisibleCorners() {
        for (x in listOf(.003,.997)) for (y in listOf(.003,.997)) {
            val tap = Uv(x,y)
            var count = 0
            val selected = SubjectCandidates.build(emptyList(), emptyList(), tap, probe = { seed ->
                count++
                mask(seed) { col,row -> (if (x < .5) col < 7 else col >= 93) && (if (y < .5) row < 7 else row >= 93) }
            }).single()
            assertEquals(tap, selected.seed)
            assertEquals(.0049, (selected.box.right - selected.box.left) * (selected.box.bottom - selected.box.top), 1e-10)
            assertFalse(selected.syntheticTap)
            assertEquals(1, count)
        }
    }

    @Test fun aShoulderJustOutsideAnInsetDetectorBoxNeedsOneMatchingBodyUnderTheMask() {
        val tap = Uv(.462, .46)
        val actor = body(FaceBox(.482, .356, .749, .777))
        val other = body(FaceBox(.65, .366, .883, .778))
        fun choose(bodies: List<DetectedObject>, extent: IntRange = 31..74, at: Uv = tap) =
            SubjectCandidates.build(emptyList(), emptyList(), at, bodies) { seed ->
                mask(seed) { x,y -> x in extent && y in 31..77 }
            }.first()
        val picked = choose(listOf(other, actor))
        assertEquals(tap, picked.seed)
        assertTrue(picked.userPicked && picked.person && !picked.isGroup)
        assertFalse(choose(listOf(actor), 42..47).person)
        assertFalse(choose(listOf(actor), at = Uv(.36, .46)).person)
        assertFalse(choose(listOf(actor, body(FaceBox(.49, .32, .70, .78)))).person)
    }

    @Test fun ambiguousTapUsesMaskExtentToDistinguishPhoneFromPerson() {
        val tap = Uv(.455, .425)
        val person = body(FaceBox(.2,.1,.7,.9))
        val phone = DetectedObject(FaceBox(.43,.38,.5,.49), "cell phone", "手机", false, .88f)
        for (expected in listOf(person, phone)) {
            var count = 0
            val chosen = SubjectCandidates.build(emptyList(), emptyList(), tap, listOf(person, phone), probe = { point ->
                count++
                val b = expected.box
                mask(point) { x, y -> (x + .5) / 100 in b.left..b.right && (y + .5) / 100 in b.top..b.bottom }
            }).first()
            assertEquals(expected.labelZh, chosen.label)
            assertEquals(expected.box, chosen.box)
            assertEquals(1, count)
        }
    }

    @Test fun aNewFaceAtTheEdgeDoesNotRedefineAnEstablishedPortraitOrGroup() {
        val outsider = TrackedFace(9, FaceBox(.865,.25,.995,.40))
        val one = listOf(TrackedFace(7, FaceBox(.43,.24,.57,.40)))
        val pair = listOf(TrackedFace(7, FaceBox(.26,.24,.40,.40)),
            TrackedFace(8, FaceBox(.55,.24,.69,.40)))
        for (original in listOf(one, pair)) {
            val history = PortraitContinuity()
            val all = listOf(outsider) + original.reversed()
            fun seen(ms: Long, people: List<TrackedFace>) =
                history.observe(frame.geometry, ms * 1_000_000, people)
            assertTrue(seen(0,original).isEmpty())
            assertTrue(seen(240,original).isEmpty())
            val ids = original.mapNotNull { it.id }.toSet()
            assertEquals(ids,seen(320,all))
            val prior = seen(540,all)
            assertEquals(ids,prior)
            val scene = frame.copy(faces=all.map { it.box },trackedFaces=all)
            fun picks(tap: Uv? = null, known: Set<Int> = prior) = SubjectCandidates.build(scene.faces,
                emptyList(),tap,trackedFaces=all,establishedIds=known)
            val choices = picks()
            val selected = advice(choices,scene)!!.candidate!!
            assertEquals(ids,CandidateSelection.memberIds(selected,scene))
            assertEquals(selected,SubjectCandidates.framingSubject(choices))
            assertFalse(selected.userPicked)
            val full = choices.single { it.members.size == all.size }
            val response = mapOf("candidate" to full.id,"choice" to "group_balance","reason" to "合影")
            assertTrue(Recommendation.evaluateCandidate(response,choices) is PlanResult.Rejected)
            assertTrue(Recommendation.evaluateCandidate(response,choices.map { it.copy(userPicked=it==full) })
                is PlanResult.Accepted)
            assertEquals(9,picks(outsider.box.center).first().associatedTrackingId)
            val expired = seen(841,all)
            assertTrue(expired.isEmpty())
            assertEquals(all.size,picks(known=expired).first().members.size)
        }
    }

    @Test fun doNotInferAStrangerFromOneFrameOrWhenTheOriginalPersonMoves() {
        val original = TrackedFace(1,FaceBox(.43,.21,.57,.37))
        val entering = TrackedFace(2,FaceBox(.01,.22,.15,.38))
        fun observe(first: TrackedFace = original, other: TrackedFace = entering,
            prior: Boolean = true, rotated: Boolean = false, dropped: Boolean = false): Set<Int> {
            val tracker = PortraitContinuity()
            if (prior) tracker.observe(frame.geometry,0,listOf(original))
            tracker.observe(frame.geometry,300_000_000,listOf(original))
            if (dropped) tracker.observe(frame.geometry,350_000_000,emptyList())
            return tracker.observe(if (rotated) frame.geometry.copy(rotation=90) else frame.geometry,
                400_000_000,listOf(first,other))
        }
        assertEquals(setOf(1),observe())
        assertTrue(observe(prior=false).isEmpty())
        assertTrue(observe(rotated=true).isEmpty())
        assertTrue(observe(dropped=true).isEmpty())
        assertTrue(observe(first=original.copy(id=3)).isEmpty())
        assertTrue(observe(first=original.copy(box=FaceBox(.60,.21,.74,.37))).isEmpty())
        assertTrue(observe(other=entering.copy(id=null)).isEmpty())
        assertTrue(observe(other=entering.copy(id=1)).isEmpty())
        assertTrue(observe(other=entering.copy(box=FaceBox(.23,.22,.37,.38))).isEmpty())
    }

    @Test fun distantBystanderDoesNotChangeThePortraitOrTakeOverOnRefinement() {
        val lead = TrackedFace(5, FaceBox(.38,.20,.56,.40))
        val distant = TrackedFace(9, FaceBox(.79,.30,.85,.37))
        val faces = listOf(lead, distant)
        val scene = frame.copy(faces = faces.map { it.box }, trackedFaces = faces)
        val items = SubjectCandidates.build(scene.faces, emptyList(), trackedFaces = faces)
        val main = items.first()
        assertEquals(5, main.associatedTrackingId)
        assertFalse(main.userPicked)
        assertEquals(main, advice(items, scene)!!.candidate)
        assertEquals(advice(items, scene)!!.choice, advice(listOf(main), scene.copy(
            faces = listOf(lead.box), trackedFaces = listOf(lead)))!!.choice)
        val group = items.single { it.isGroup }
        for (turn in 0..3) {
            val axes = CaptureAxes(turn)
            val sent = items.map(axes::candidate)
            val prompt = ChatProtocol.promptFor(CompositionPreset.AUTO, sent)
            assertTrue("前景主角" in prompt && "group_balance" !in prompt && "★" !in prompt)
            fun reply(id: Int) = Recommendation.evaluateCandidate(
                mapOf("candidate" to id, "choice" to "keep", "reason" to "保留视线空间"), sent)
            assertTrue(reply(main.id) is PlanResult.Accepted)
            assertTrue(reply(group.id) is PlanResult.Rejected)
            assertTrue(reply(0) is PlanResult.Rejected)
        }
        val tapped = SubjectCandidates.build(scene.faces, emptyList(), tapUv = distant.box.center, trackedFaces = faces)
        val picked = SubjectCandidates.framingSubject(tapped)!!
        assertTrue(picked.userPicked)
        assertEquals(9, advice(tapped, scene)!!.candidate!!.associatedTrackingId)
        assertEquals(picked, SubjectCandidates.framingSubject(tapped.reversed()))
    }

    @Test fun confirmedBackViewNeverInheritsFacesWalkingBehindIt() {
        val hero = body(FaceBox(.27,.10,.65,.87))
        val other = body(FaceBox(.75,.30,.87,.58))
        val passers = listOf(FaceBox(.76,.31,.81,.37), FaceBox(.03,.4,.09,.46))
        val items = SubjectCandidates.build(passers, emptyList(),
            detectedObjects = listOf(other, hero, body(FaceBox(.01,.35,.11,.62))))
        assertEquals(hero.box, items.first().box)
        assertTrue(items.first().foregroundPortrait)
        val result = advice(items, frame.copy(faces = passers))!!
        assertEquals(hero.box, result.candidate!!.box)
        assertNotEquals(CompositionChoice.GROUP_BALANCE, result.choice)
        assertNotEquals(PoseSilhouette.COUPLE_GROUP, result.poseSilhouette)
    }

    @Test fun nearPairKeepsBothPeopleAndAllMembersRemainSelectable() {
        val faces = listOf(TrackedFace(1, FaceBox(.21,.23,.35,.40)),
            TrackedFace(2, FaceBox(.52,.25,.65,.41)), TrackedFace(3, FaceBox(.87,.30,.91,.36)))
        val scene = frame.copy(faces = faces.map { it.box }, trackedFaces = faces)
        val items = SubjectCandidates.build(scene.faces, emptyList(), trackedFaces = faces)
        val pair = advice(items, scene)!!.candidate!!
        assertTrue(pair.isGroup)
        assertEquals(setOf(1, 2), CandidateSelection.memberIds(pair, scene))
        assertTrue(pair.box.right < faces.last().box.left)
        val all = items.single { it.members.size == 3 }
        val picked = items.map { it.copy(userPicked = it.id == all.id) }
        assertEquals(setOf(1,2,3), CandidateSelection.memberIds(advice(picked, scene)!!.candidate!!, scene))
        assertTrue(Recommendation.evaluateCandidate(mapOf("candidate" to all.id, "choice" to "group_balance",
            "reason" to "合照完整"), picked) is PlanResult.Accepted)
        val row = faces.mapIndexed { i, f -> f.copy(box = listOf(FaceBox(.12,.2,.28,.40),
            FaceBox(.42,.2,.53,.34), FaceBox(.75,.2,.83,.30))[i]) }
        val group = SubjectCandidates.build(row.map { it.box }, emptyList(), trackedFaces = row)
        assertEquals(3, group.first().members.size)
        assertNull(SubjectCandidates.framingSubject(group))
    }

    @Test fun twoBackViewsBuildGroupAndWeakMemberFallsBackToConfirmedSingle() {
        val left = body(FaceBox(.15,.22,.41,.8))
        val right = body(FaceBox(.57,.24,.82,.78))
        val candidates = SubjectCandidates.build(emptyList(), emptyList(), detectedObjects = listOf(left, right))
        val plan = advice(candidates)!!
        val group = plan.candidate!!
        assertTrue(group.isGroup)
        assertEquals(setOf(left.box, right.box), group.members.filter { it.trustedBody }.map { it.box }.toSet())
        val outline = SubjectOutline.instantBox(observation, plan.subject, pixels)
        val lock = (RememberedComposition.recommended(frame, plan, outline) as PlanResult.Accepted).value
        assertEquals(RememberedComposition.GROUP_FACE_ID, lock.backgroundSource.subject!!.id)
        assertTrue(lock.groupFaceIds.isEmpty())
        assertNull(lock.directFaceShift(observation, listOf(TrackedFace(7, left.box)), null))

        val weak = SubjectCandidates.build(emptyList(), emptyList(), detectedObjects = listOf(left, right.copy(score = .38f)))
        val fallback = advice(weak)!!
        assertEquals(left.box, fallback.candidate!!.box)
        assertTrue(RememberedComposition.recommended(frame, fallback,
            SubjectOutline.instantBox(observation, fallback.subject, pixels)) is PlanResult.Accepted)
    }

    @Test fun overlappingIdentitiesGetOptimalUniqueBodiesAndKeepYawInEitherInputOrder() {
        val a = FaceBox(.26,.22,.33,.32)
        val b = FaceBox(.43,.22,.50,.32)
        val left = body(FaceBox(.13,.17,.63,.86))
        val right = body(FaceBox(.22,.17,.72,.86))
        val scene = frame.copy(trackedFaces = listOf(TrackedFace(7,a,-38f), TrackedFace(8,b,25f)))
        for (faces in listOf(listOf(a,b), listOf(b,a))) for (bodies in listOf(listOf(left,right), listOf(right,left))) {
            val people = SubjectCandidates.build(faces, emptyList(), detectedObjects = bodies,
                trackedFaces = scene.trackedFaces).filterNot { it.isGroup }.associateBy { it.associatedFace }
            assertEquals(2, people.size)
            assertEquals(left.box, people[a]!!.box)
            assertEquals(right.box, people[b]!!.box)
            assertEquals(-38f, people[a]!!.headEulerAngleY)
            assertEquals(25f, people[b]!!.headEulerAngleY)
        }
    }

    @Test fun coincidentFaceBoxesKeepSeparateTrackingIdsAndMemberYaw() {
        val box = FaceBox(.40, .25, .52, .37)
        val tracked = listOf(TrackedFace(7, box, -20f), TrackedFace(9, box, 40f))
        val scene = frame.copy(faces = tracked.map { it.box }, trackedFaces = tracked)
        val candidates = SubjectCandidates.build(scene.faces, emptyList(), trackedFaces = tracked)
        assertEquals(setOf(7, 9), CandidateSelection.memberIds(candidates.single { it.isGroup }, scene))
        val singles = candidates.filterNot { it.isGroup }
        assertEquals(2, singles.size)
        for (c in singles) {
            val face = tracked.single { it.id == c.associatedTrackingId }
            assertEquals(face.headEulerAngleY, c.headEulerAngleY)
            val plan = advice(listOf(c.copy(userPicked = true)), scene)!!
            val outline = SubjectOutline.instantBox(observation, plan.subject, pixels)
            val locked = (RememberedComposition.recommended(scene, plan, outline) as PlanResult.Accepted).value
            assertEquals(face.id, locked.backgroundSource.subject!!.id)
        }
    }

    @Test fun partiallyVisibleLandmarksCannotCropASoloPortraitToJustTheFace() {
        val face = FaceBox(.37, .37, .65, .59)
        val partial = FaceBox(.24, .32, .62, .79)
        val torso = FaceBox(.20, .30, .81, .96)
        for (bodies in listOf(emptyList(), listOf(body(torso)))) {
            val person = SubjectCandidates.build(listOf(face), emptyList(), detectedObjects = bodies,
                poseBodyBox = partial, legs = LowerBodyEvidence(false, false, .0)).single()
            assertTrue(person.box.right >= face.right)
            assertTrue(person.box.bottom >= .94)
            assertFalse(person.legs!!.supportsFullBody)
        }
    }

    @Test fun incompleteForegroundPoseKeepsItsFaceAndShouldersClearOfTheNextDancer() {
        val lead = FaceBox(.347, .223, .652, .450)
        val left = FaceBox(.081, .417, .235, .532)
        val right = FaceBox(.722, .435, .854, .534)
        val faces = listOf(left, lead, right)
        val detections = listOf(body(FaceBox(.0, .371, .316, .734), .59f),
            body(FaceBox(.183, .250, .879, .743), .48f), body(FaceBox(.712, .425, .958, .728), .45f))
        for (order in listOf(faces, faces.reversed())) {
            val subjects = SubjectCandidates.build(order, emptyList(), Uv(.47, .37), detections,
                FaceBox(.278, .285, .772, .704), LowerBodyEvidence(false, false, .0))
            val person = subjects.single { it.userPicked }
            assertEquals(lead, person.associatedFace)
            assertTrue(person.box.top <= lead.top)
            assertTrue(person.box.bottom >= .74)
            assertTrue(person.box.left < .25)
            assertTrue(person.box.left > left.center.x && person.box.right < right.center.x)
            assertFalse(person.trustedBody)
            assertEquals(3, subjects.single { it.isGroup }.members.size)
        }
    }

    @Test fun pickedForegroundKeepsItsForeheadWhenTheBodyStartsBelowItAndPoseIsMissing() {
        val lead = FaceBox(.368, .217, .664, .439)
        val left = FaceBox(.093, .420, .229, .521)
        val torso = FaceBox(.241, .259, .687, .743)
        val right = FaceBox(.741, .412, .941, .746)
        val tap = Uv(.47, .37)
        fun detect(faces: List<FaceBox>, point: Uv?, box: FaceBox = torso) =
            SubjectCandidates.build(faces, emptyList(), point,
                listOf(body(FaceBox(.008, .359, .312, .734), .57f), body(box, .476f), body(right, .406f)),
                trackedFaces = listOf(TrackedFace(7, lead)))
        for (order in listOf(listOf(left, lead), listOf(lead, left))) {
            val candidates = detect(order, tap)
            val person = candidates.single { it.associatedFace == lead }
            assertTrue(person.userPicked)
            assertEquals(7, person.associatedTrackingId)
            assertEquals(tap, person.seed)
            assertFalse(person.trustedBody)
            assertTrue(person.box.top <= lead.top && person.box.bottom == torso.bottom)
            assertTrue(person.box.left >= left.right && person.box.right <= right.left)
            assertTrue(person.box.right > torso.right)
            assertEquals(torso, candidates.single { it.isGroup }.members.single { it.associatedFace == lead }.box)
            assertEquals(torso, detect(order, null).single { it.associatedFace == lead }.box)
        }
        val peer = FaceBox(.017, .372, .263, .569)
        assertEquals(torso, detect(listOf(peer, lead), tap).single { it.userPicked }.box)
        val intact = torso.copy(top = .19)
        assertEquals(intact, detect(listOf(left, lead), tap, intact).single { it.userPicked }.box)
    }

    @Test fun partialPoseDoesNotInventASharedBodyOrOverrideFullLegEvidence() {
        val owner = FaceBox(.35, .25, .56, .40)
        val other = FaceBox(.66, .32, .78, .44)
        val shoulder = FaceBox(.31, .24, .62, .67)
        val combined = body(FaceBox(.22, .19, .84, .76))
        val neighbour = body(FaceBox(.62, .29, .83, .69))
        val overlapping = SubjectCandidates.build(listOf(owner, other), emptyList(),
            detectedObjects = listOf(combined, neighbour), poseBodyBox = shoulder,
            legs = LowerBodyEvidence(false, false, .0))
        assertEquals(shoulder, overlapping.single { it.associatedFace == owner }.box)
        assertEquals(neighbour.box, overlapping.single { it.associatedFace == other }.box)

        val body = body(FaceBox(.28, .18, .64, .92))
        val full = FaceBox(.34, .21, .57, .89)
        val legs = LowerBodyEvidence(true, true, .11)
        val withLegs = SubjectCandidates.build(listOf(owner, other), emptyList(),
            detectedObjects = listOf(body, neighbour), poseBodyBox = full, legs = legs)
        val picked = withLegs.single { it.associatedFace == owner }
        assertEquals(full, picked.box)
        assertTrue(picked.legs!!.supportsFullBody)
    }

    @Test fun aBackFacingWalkerKeepsTheDetectedCrownWhenTheSkeletonStartsBelowTheHat() {
        fun FaceBox.mirror() = FaceBox(1 - right, top, 1 - left, bottom)
        val hat = FaceBox(.29, .30, .77, .79)
        val pose = FaceBox(.31, .34, .70, .81)
        val neighbour = FaceBox(.66, .37, .90, .77)
        for (mirror in listOf(false, true)) {
            fun view(box: FaceBox) = if (mirror) box.mirror() else box
            val picked = SubjectCandidates.build(emptyList(), emptyList(), tapUv = Uv(.5, .46),
                detectedObjects = listOf(body(view(hat)), body(view(neighbour))),
                poseBodyBox = view(pose), legs = LowerBodyEvidence(false, false, .11))
            assertEquals(view(pose.copy(top = hat.top)), picked.single { it.userPicked }.box)
            assertEquals(view(neighbour), picked.single { !it.isGroup && !it.userPicked }.box)
        }
    }

    @Test fun aNarrowSkeletonDoesNotDropTheSideOfTheSelectedBackOrWidenTowardsTheNextWalker() {
        val owner = body(FaceBox(.30, .31, .77, .79))
        val pose = FaceBox(.48, .36, .75, .78)
        val companion = body(FaceBox(.65, .37, .89, .77))
        fun select(other: DetectedObject) = SubjectCandidates.build(emptyList(), emptyList(), Uv(.5, .46),
            detectedObjects = listOf(owner, other), poseBodyBox = pose).single { it.userPicked }
        val selected = select(companion)
        assertEquals(FaceBox(.30, .31, .75, .78), selected.box)
        assertEquals(Uv(.5, .46), selected.seed)
        assertEquals(pose, select(body(FaceBox(.20, .35, .38, .65))).box)
        val reversed = SubjectCandidates.build(emptyList(), emptyList(), Uv(.5, .46),
            detectedObjects = listOf(body(FaceBox(.23, .31, .70, .79)), body(FaceBox(.11, .37, .35, .77))),
            poseBodyBox = FaceBox(.25, .36, .52, .78))
        assertEquals(FaceBox(.25, .31, .70, .78), reversed.single { it.userPicked }.box)
    }

    @Test fun uncertainBodiesFullBodiesAndAnOverlappingHeadDoNotExtendThePose() {
        val measured = FaceBox(.29, .30, .77, .79)
        val pose = FaceBox(.31, .34, .70, .81)
        fun pick(person: DetectedObject, legs: LowerBodyEvidence? = null, other: DetectedObject? = null) =
            SubjectCandidates.build(emptyList(), emptyList(), tapUv = Uv(.50, .48),
                detectedObjects = listOfNotNull(person, other), poseBodyBox = pose, legs = legs)
                .single { it.userPicked }.box
        assertEquals(pose, pick(body(measured, .54f)))
        assertEquals(pose, pick(body(measured), LowerBodyEvidence(true, true, .1)))
        assertEquals(pose, pick(body(measured.copy(top = .16))))
        assertEquals(pose, pick(body(FaceBox(.08, .30, .92, .89))))
        assertEquals(pose, pick(body(measured), other = body(FaceBox(.58, .18, .75, .39))))
        assertEquals(pose, pick(body(measured.copy(top = .36))))
    }

    @Test fun oneSkeletonAndItsFeetBelongOnlyToBestMatchingBody() {
        val left = body(FaceBox(.2,.16,.57,.88))
        val right = body(FaceBox(.30,.15,.67,.89))
        val skeleton = FaceBox(.31,.14,.68,.90)
        val legs = LowerBodyEvidence(true, true, .10)
        for (bodies in listOf(listOf(left,right), listOf(right,left))) {
            val singles = SubjectCandidates.build(emptyList(), emptyList(), detectedObjects = bodies,
                poseBodyBox = skeleton, legs = legs).filterNot { it.isGroup }
            assertEquals(setOf(left.box, skeleton), singles.map { it.box }.toSet())
            assertEquals(skeleton, singles.single { it.legs != null }.box)
        }
        val feet = (25..32).toSet()
        fun evidence(visible: Set<Int>, lowest: Double) =
            lowerBodyEvidence(visible::contains) { if (it == 32) lowest else .83 }
        assertTrue(evidence(feet, .96).supportsFullBody)
        for (foot in 29..32) assertFalse(evidence(feet - foot, .96).supportsFullBody)
        assertFalse(evidence(feet, .99).supportsFullBody)
    }

    @Test fun calibratedForegroundBeatsWeakPersonAndSuppressedTableCannotReturnAsAnonymous() {
        val table = DetectedObject(FaceBox(.1,.1,.9,.9), "dining table", "餐桌", false, .91f)
        val cat = DetectedObject(FaceBox(.36,.44,.60,.74), "cat", "猫", false, .98f)
        val person = body(FaceBox(.1,.15,.2,.38), .38f)
        val picks = SubjectCandidates.build(emptyList(), listOf(table.box.copy(left=.12), cat.box),
            detectedObjects = listOf(table,person,cat))
        assertEquals(listOf("猫","人物"), picks.map { it.label })
        assertEquals("猫", advice(picks)!!.candidate!!.label)
        val small = cat.copy(box = FaceBox(.4,.4,.46,.50))
        assertEquals(small.box, SubjectCandidates.build(emptyList(), emptyList(), detectedObjects = listOf(small)).single().box)
        assertTrue(SubjectCandidates.build(emptyList(), emptyList(), detectedObjects = listOf(small.copy(score=.40f))).isEmpty())
    }

    @Test fun tableRequiresAnExplicitTapAndIndependentMask() {
        val table = DetectedObject(FaceBox(.1,.1,.9,.9), "dining table", "餐桌", false, .9f)
        fun build(tap: Uv?) = SubjectCandidates.build(emptyList(), listOf(table.box), tap,
            listOf(table), probe = { seed -> mask(seed) { x,y -> x in 10..89 && y in 10..89 } })
        assertTrue(build(null).isEmpty())
        val explicit = build(Uv.CENTER).single()
        assertEquals(table.box, explicit.box)
        assertEquals(table.labelZh, explicit.label)
        assertTrue(explicit.userPicked && !explicit.syntheticTap)
    }

    @Test fun directFaceScaleTracksApproachDiscountsZoomAndProfilesAndMovesBodyCenter() {
        val face = FaceBox(.45,.25,.55,.35)
        val scene = frame.copy(faces = listOf(face), trackedFaces = listOf(TrackedFace(7,face,0f)))
        val candidates = SubjectCandidates.build(scene.faces, emptyList(), detectedObjects = listOf(body(FaceBox(.35,.20,.65,.80))))
        val plan = advice(candidates, scene)!!
        val outline = SubjectOutline.instantBox(observation, plan.subject, pixels)!!
        val target = (RememberedComposition.recommended(scene, plan, outline) as PlanResult.Accepted).value
        val live = TrackedFace(7, FaceBox(.425,.225,.575,.375), 0f)
        var shift: TrackedShift? = null
        repeat(10) {
            shift = target.directFaceShift(observation.copy(timeNs = (it + 1) * 33_000_000L), listOf(live), shift)
        }
        val scaled = shift!!
        assertEquals(1.50, scaled.scale, .001)
        assertEquals(.60, scaled.directSubjectCenter!!.y, .002)
        val bounds = target.liveSubjectBounds(observation.pose, observation.lens, scaled)!!
        assertEquals(.85, bounds.bottom - bounds.top, .002) // viewport clips the lower edge
        assertEquals(.45, bounds.right - bounds.left, .002)
        val zoom = observation.copy(lens = observation.lens.copy(fx=1.5, fy=1.5))
        assertEquals(1.0, target.directFaceShift(zoom, listOf(live), null)!!.scale, 1e-8)
        assertTrue(target.directFaceShift(observation, listOf(live.copy(headEulerAngleY=65f)), null)!!.scale < 1.05)
        assertNull(target.directFaceShift(observation, listOf(live.copy(id=9)), scaled))
    }

    @Test fun faceScaleRemainsWithinTenPercentAlongApproachAndRetreatAtVariableZoom() {
        val face = FaceBox(.45,.25,.55,.35)
        val tracked = TrackedFace(7,face,0f)
        val scene = frame.copy(faces=listOf(face), trackedFaces=listOf(tracked))
        val picks = SubjectCandidates.build(scene.faces, emptyList(), detectedObjects=listOf(body(FaceBox(.35,.2,.65,.8))),
            trackedFaces=scene.trackedFaces)
        val plan = advice(picks, scene)!!
        val lock = (RememberedComposition.recommended(scene, plan, SubjectOutline.instantBox(observation,plan.subject,pixels))
            as PlanResult.Accepted).value
        val distanceScales = (0..40).map { .8 + .03 * it } + (0..40).map { 2.0 - .03 * it }
        val scaleErrors = mutableListOf<Double>()
        val centerErrors = mutableListOf<Double>()
        var shift: TrackedShift? = null
        for ((i, scale) in distanceScales.withIndex()) {
            val zoom = if (i in 20..60) 1.15 else 1.0
            val halfWidth = .05 * scale * zoom
            val live = tracked.copy(box=FaceBox(.5-halfWidth,.30-halfWidth,.5+halfWidth,.30+halfWidth))
            val obs = observation.copy(timeNs=i * 33_000_000L, lens=observation.lens.copy(fx=zoom, fy=zoom))
            shift = lock.directFaceShift(obs,listOf(live),shift)!!
            scaleErrors += kotlin.math.abs(shift.scale / scale - 1)
            centerErrors += kotlin.math.abs(shift.directSubjectCenter!!.y - (.30 + .20 * scale * zoom))
        }
        assertTrue(scaleErrors.sorted()[(scaleErrors.size * .95).toInt()] <= .10)
        assertTrue(centerErrors.sorted()[(centerErrors.size * .95).toInt()] <= .03)
    }

    @Test fun everyExplicitIdSurvivesAllTwentyFourCandidateOrders() {
        fun permutations(ids: List<Int>): List<List<Int>> = if (ids.isEmpty()) listOf(emptyList()) else
            ids.flatMap { id -> permutations(ids - id).map { listOf(id) + it } }
        for (ids in permutations(listOf(1,2,3,4))) for (selected in ids) {
            val choices = ids.map { id -> SubjectCandidate(id, "杯子", false, FaceBox(.2,.2,.4,.4),
                Uv(.3,.3), userPicked=id == selected) }
            assertEquals("${selected}★", choices.single { "★" in it.badgeLabel }.badgeLabel)
            val prompt = ChatProtocol.promptFor(CompositionPreset.AUTO, choices)
            assertTrue("请务必选 candidate=$selected，" in prompt)
            for (reply in ids) {
                val decision = Recommendation.evaluateCandidate(mapOf("candidate" to reply, "choice" to "keep",
                    "reason" to "主体居中"), choices)
                assertEquals(selected == reply, decision is PlanResult.Accepted)
            }
        }
    }

    @Test fun fourBadgesStaySeparateEvenAtOneClippedCorner() {
        val placed = mutableListOf<FaceBox>()
        repeat(4) {
            val next = RecommendationFrame.placeBadge(FaceBox(0.0,0.0,.02,.02), 144.0,320.0,25.0,17.0,placed)
            assertTrue(next.left >= 0 && next.top >= 0 && next.right <= 144 && next.bottom <= 320)
            assertTrue(placed.none { it.left < next.right && it.right > next.left && it.top < next.bottom && it.bottom > next.top })
            placed += next
        }
    }

    @Test fun reselectedTwoUsesOneNumberInBadgePromptExampleAndValidator() {
        val choices = SubjectCandidates.build(emptyList(), listOf(FaceBox(.1,.1,.3,.5), FaceBox(.1,.1,.7,.8)))
            .map { it.copy(userPicked = it.id == 2) }
        val picked = choices.single { it.userPicked }
        assertEquals("2★", picked.badgeLabel)
        val prompt = ChatProtocol.promptFor(CompositionPreset.AUTO, choices, emptyList(), 1f)
        for (token in listOf("2号(物体·用户已点选★)", "candidate=2", "\"candidate\":2")) assertTrue(token, token in prompt)
        assertFalse("candidate=1" in prompt)
        fun evaluate(id: Int) = Recommendation.evaluateCandidate(mapOf("candidate" to id,
            "choice" to "keep", "reason" to "主体居中"), choices)
        assertTrue(evaluate(1) is PlanResult.Rejected)
        assertEquals(2, (evaluate(2) as PlanResult.Accepted).value.candidateId)
        val placed = mutableListOf<FaceBox>()
        for (c in choices) placed += RecommendationFrame.placeBadge(c.box, 288.0, 640.0, 24.0, 17.0, placed)
        assertTrue(placed[0].right <= placed[1].left || placed[1].right <= placed[0].left ||
            placed[0].bottom <= placed[1].top || placed[1].bottom <= placed[0].top)
    }
}
