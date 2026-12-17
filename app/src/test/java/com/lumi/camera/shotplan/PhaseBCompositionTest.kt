package com.lumi.camera.shotplan

import com.lumi.camera.camera.*
import com.lumi.camera.guidance.*
import com.lumi.camera.vision.*
import kotlin.math.abs
import kotlin.math.sqrt
import org.junit.Assert.*
import org.junit.Test

class PhaseBCompositionTest {
    private val eyeLevel = Pose(sqrt(.5), sqrt(.5), 0.0, 0.0)
    private val obs = Observation(10, eyeLevel, Lens(1.1,.85,.5,.5), SubjectPosition(7,Uv.CENTER,.2))
    private val g = FrameGeometry(Extent(640,480), Crop(64,48,576,432), 90)
    private val frame = SceneFrame(1,10,g,obs,null,null)
    private val pixels = SubjectPixels(100,100,IntArray(10000) { 128 shl 16 })
    private fun candidate(b: FaceBox, person: Boolean = true) = SubjectCandidate(1,
        if (person) "人物" else "杯子", person, b,b.center, detectedBody = person, confidence = .92f)

    @Test fun b1SixShotScalesProtectMeasuredCornersAndUseTheAvailableAnchor() {
        val box = FaceBox(.32,.16,.68,.76)
        val full = FaceBox(.35,.08,.65,.88)
        val group = FaceBox(.12,.12,.88,.67)
        for ((scale,b) in listOf(ShotScale.CLOSEUP to box, ShotScale.HALF_BODY to box,
            ShotScale.FULL_BODY to full, ShotScale.GROUP to group,
            ShotScale.STILL_LIFE to FaceBox(.32,.55,.52,.75), ShotScale.SCENERY to FaceBox(.25,.46,.85,.86))) {
            val eye = b.top + (b.bottom-b.top)*when (scale) {
                ShotScale.CLOSEUP -> .40
                ShotScale.HALF_BODY -> .15
                else -> .08
            }
            val faceHeight = if (scale == ShotScale.CLOSEUP) .50 else .12
            val face = FaceBox(.43,eye-.42*faceHeight,.57,eye+.58*faceHeight)
            val anchors = when (scale) {
                ShotScale.CLOSEUP, ShotScale.HALF_BODY, ShotScale.FULL_BODY -> FramingAnchors(scale,face,required=listOf(b,face))
                ShotScale.GROUP -> FramingAnchors(scale,required=listOf(FaceBox(.12,.12,.31,.63),FaceBox(.60,.18,.88,.67)))
                else -> FramingAnchors(scale)
            }
            val style = when (scale) {
                ShotScale.STILL_LIFE -> CompositionChoice.LOWER_THIRD
                ShotScale.SCENERY -> CompositionChoice.LEADING_FRAME
                ShotScale.GROUP -> CompositionChoice.GROUP_BALANCE
                else -> CompositionChoice.CENTER
            }
            val solver = FramingGeometry(anchors=anchors)
            val target = solver.target(obs,b,style,1.0,solver.aim(b,style))
            val project = RotationProjection(obs,target)
            (listOf(b)+anchors.required).flatMap { it.corners }.forEach {
                val p = project.project(it)!!
                assertTrue("$scale corner $p",p.x in .015.. .985 && p.y in .015.. .985)
            }
            val actualEye = project.project(Uv(.5,eye))!!.y
            when (scale) {
                ShotScale.CLOSEUP, ShotScale.HALF_BODY -> assertTrue("$scale eye $actualEye", actualEye in .30.. .38)
                ShotScale.FULL_BODY -> assertTrue(actualEye < .30)
                ShotScale.GROUP -> assertEquals(.5,project.project(b.center)!!.x,.001)
                ShotScale.STILL_LIFE -> assertEquals(.66,project.project(b.center)!!.y,.02)
                ShotScale.SCENERY -> assertEquals(.58,project.project(b.center)!!.y,.02)
            }
        }
    }

    @Test fun b1DiagonalMovesContinuouslyAcrossTheMidline() {
        fun aim(x: Double) = CompositionChoice.desiredCenterFor(FaceBox(x-.08,x-.08,x+.08,x+.08),CompositionChoice.DIAGONAL)
        for (i in 490..508) assertTrue(aim(i/1000.0).distance(aim((i+2)/1000.0)) <= .03)
    }

    private fun parsed(c: SubjectCandidate, choice: String, zoom: Float? = null): Recommendation {
        val fields = mutableMapOf<String,Any?>("candidate" to c.id,"choice" to choice,"reason" to "原构图",
            "focus" to "framing","tip" to "向右移动","step" to "right","pose_cue" to "向右看")
        if (zoom != null) fields["zoom"] = zoom
        return (Recommendation.evaluateCandidate(fields,listOf(c),listOf(.6f,1f,2f,3f)) as PlanResult.Accepted).value
    }

    @Test fun b2KeepAndEveryZoomStopAreCheckedAtTheDestinationLens() {
        val c = candidate(FaceBox(.35,.24,.65,.76))
        assertNull(parsed(c,"keep",2f).suggestedZoom)
        assertNotNull(parsed(c,"keep",.6f).suggestedZoom)
        val forced = parsed(c,"keep").copy(suggestedZoom=2f)
        assertNull(forced.targetFrom(obs,c.box))
        for (width in listOf(.279,.280,.281,.282)) {
            val b = FaceBox(.5-width/2,.24,.5+width/2,.64)
            val plan = OnDeviceCompositionAdvisor.advise(frame,listOf(candidate(b)),CompositionPreset.AUTO,1f,listOf(1f,3f,2f))!!
            val target = plan.framing.target(obs,b,plan.choice,2.0,plan.aimPoint)
            assertEquals("w=$width choice=${plan.choice} projected=${b.corners.map { RotationProjection(obs,target).project(it) }}",2f,plan.suggestedZoom)
            assertNotNull(plan.targetFrom(obs,b))
        }
    }

    @Test fun b2CloseupFootprintAndLockedForeheadAgreeWithSnappedLens() {
        val face = FaceBox(.23,.012,.35,.212)
        val other = FaceBox(.36,.045,.54,.265)
        val person = FaceBox(.18,.01,.60,.62)
        for (order in listOf(listOf(face,other),listOf(other,face))) {
            val proposals = CloseupFraming.generateForSelectedPerson(person,order,1f,listOf(1f,2f,3f),8f,face,obs.lens)
            val shot = proposals.single { it.kind == CloseupKind.FACE }
            assertEquals(3f,shot.targetZoom)
            val target = RememberedComposition.closeup(frame,shot.aimUv,shot.targetZoom)!!.observation
                .copy(lens=obs.lens.copy(fx=obs.lens.fx*3,fy=obs.lens.fy*3))
            val project = RotationProjection(obs,target)
            for (p in face.corners.map { project.project(it)!! }) assertTrue(p.x in 0.0..1.0 && p.y in 0.0..1.0)
            val inverse = RotationProjection(target,obs)
            val actual = FaceBox(0.0,0.0,1.0,1.0).corners.map { inverse.project(it)!! }.bounds()
            assertTrue(actual.corners.zip(shot.box.corners).all { (a,b) -> a.distance(b) < .02 })
        }
        assertTrue(CloseupFraming.generateForSelectedPerson(person,listOf(other),1f,listOf(1f,3f),8f,face).isEmpty())
    }

    @Test fun b3EightOrientationsAgreeOnPixelsBoxesEyeFootAndLevel() {
        val marker = Uv(.29,.73)
        val face = FaceBox(.38,.18,.56,.34)
        val body = FaceBox(.30,.15,.66,.81)
        val rawPixels = SubjectPixels(3,2,IntArray(6) { it })
        for (turn in 0..3) for (front in listOf(false,true)) {
            val axes = CaptureAxes(turn)
            val geometry = g.copy(mirrored=front)
            val output = axes.geometry(geometry)
            val src = geometry.referenceToAnalysis((marker.x*geometry.referenceSize.width).toFloat(),
                (marker.y*geometry.referenceSize.height).toFloat())
            val ref = FrameMapping(output,output.referenceSize).toReference(src)
            val p = axes.point(marker)
            assertEquals(ref.x.toDouble(),p.x*output.referenceSize.width,1.0)
            assertEquals(ref.y.toDouble(),p.y*output.referenceSize.height,1.0)
            val grid = rawPixels.rotated(axes)
            for (i in 0..5) {
                val q = axes.point(Uv((i%3+.5)/3,(i/3+.5)/2))
                assertEquals(i,grid.at(q.x,q.y))
            }
            val pose = eyeLevel.forDisplay(-turn)
            val scene = frame.copy(axes=axes,geometry=geometry,observation=obs.copy(pose=pose,lens=obs.lens.copy(front=front)))
            val preview = axes.inverse.candidate(candidate(body).copy(associatedFace=face, headEulerAngleY=30f))
            val advice = OnDeviceCompositionAdvisor.advise(scene.copy(faces=listOf(preview.associatedFace!!)),
                listOf(preview),CompositionPreset.AUTO,1f,emptyList())!!
            assertEquals(0.0,pose.effectiveRollDeg(turn,0)!!,1.0)
            assertFalse(advice.directorCue?.tip?.contains("调平") == true)
            assertEquals(if (front) CompositionChoice.RIGHT_THIRD else CompositionChoice.LEFT_THIRD,advice.choice)
            val target = advice.framing.target(scene.observation!!,preview.box,advice.choice,1.0,advice.aimPoint)
            val projection = RotationProjection(scene.observation,target)
            val eye = axes.point(projection.project(axes.inverse.point(Uv(.47,.18+.42*.16)))!!)
            val foot = axes.point(projection.project(axes.inverse.point(Uv(.47,.81)))!!)
            assertTrue(eye.y in .28.. .40 && foot.y > eye.y && foot.y < 1)
        }
    }

    @Test fun b4FreeBoxCannotPromoteBackgroundAndRequiresOriginalSeedOrDetection() {
        val data = mapOf("name" to "杯子","kind" to "object","box" to listOf(300,300,600,700),"point" to listOf(400,500))
        val c = candidate(FaceBox(.7,.2,.9,.5),false)
        for (free in listOf(true,false)) {
            val fields = mutableMapOf<String,Any?>("choice" to "keep","reason" to "左侧留白","confidence" to .9,"subject" to data)
            if (free) fields["candidate"] = 0
            val plan = (ModelReply.from(fields,true,candidates=if (free) listOf(c) else emptyList())!!.decision as PlanResult.Accepted).value
            val fallback = SubjectOutline.diagnose(obs,plan.subject,pixels,{_,_->null},allowBoxFallback=true).outline!!
            assertEquals(PlanResult.Rejected(PlanProblem.UNCONFIRMED_OUTLINE),RememberedComposition.recommended(frame,plan,fallback))
            fun detection(box: FaceBox) = DetectedObject(box,"cup","杯子",false,.9f)
            assertFalse(fallback.confirmsFreeSubject(plan.subject,frame.copy(detectedObjects=listOf(detection(c.box)))))
            val supported = frame.copy(detectedObjects=listOf(detection(plan.subject.bounds)))
            assertTrue(RememberedComposition.recommended(supported,plan,fallback) is PlanResult.Accepted)
            val mask = ForegroundMask.at(100,100,ByteArray(10000) { i -> if(i%100 in 30..59 && i/100 in 30..69) 0 else -1 },Uv(.4,.5))!!
            val measured = SubjectOutline.diagnose(obs,plan.subject,pixels,{_,_->null},measured=mask).outline!!
            assertTrue(RememberedComposition.recommended(frame,plan,measured) is PlanResult.Accepted)
            val byHole = SelectedSubject.fromBox("杯子",false,FaceBox(.2,.2,.7,.75),Uv(.25,.25))
            assertFalse(measured.confirmsFreeSubject(byHole,frame))
        }
    }

    @Test fun b5LeadRoomMirrorsAndNeutralNoiseDoesNotFlipExplicitSide() {
        val face = FaceBox(.44,.22,.56,.36)
        val b = FaceBox(.38,.18,.62,.73)
        for (mirror in listOf(false,true)) for (yaw in listOf(-32f,32f)) {
            val memory = OnDeviceCompositionAdvisor.ThirdSideMemory()
            fun advice(y: Float,preset: CompositionPreset=CompositionPreset.AUTO) = OnDeviceCompositionAdvisor.advise(
                frame.copy(geometry=g.copy(mirrored=mirror),faces=listOf(face)),
                listOf(candidate(b).copy(associatedFace=face,headEulerAngleY=y,associatedTrackingId=7)),
                preset,1f,emptyList(),preferredThird=CompositionChoice.RIGHT_THIRD,sideMemory=memory)!!
            val plan = advice(yaw)
            val looksRight = (yaw > 0) != mirror
            assertEquals(if (looksRight) CompositionChoice.LEFT_THIRD else CompositionChoice.RIGHT_THIRD,plan.choice)
            val target = plan.framing.target(obs,b,plan.choice,1.0,plan.aimPoint)
            val after = b.corners.map { RotationProjection(obs,target).project(it)!! }.bounds()
            assertTrue((if (looksRight) 1-after.right-after.left else after.left-(1-after.right)) >= .10)
            assertNull(plan.directorCue)
            for (noise in listOf(-4f,4f,-3f,5f)) assertEquals(plan.choice,advice(noise).choice)
            assertEquals(CompositionChoice.RIGHT_THIRD,advice(yaw,CompositionPreset.RULE_OF_THIRDS).choice)
        }
    }

    @Test fun b5LowHeadOrWeakDetectionUsesTheQuieterSide() {
        val b = FaceBox(.37,.18,.63,.73)
        val face = FaceBox(.43,.20,.57,.36)
        val noisyRight = SubjectPixels(100,100,IntArray(10000) { i ->
            (if (i%100 > 64) (i*71)%256 else 128) shl 16
        })
        for ((pitch,confidence) in listOf(-35f to .9f,0f to .45f,0f to .9f)) {
            val yaw = if (pitch == 0f && confidence == .9f) 2f else 37f
            val c = candidate(b).copy(associatedFace=face,headEulerAngleY=yaw,confidence=confidence)
            val f = frame.copy(faces=listOf(face),pixels=noisyRight,trackedFaces=listOf(TrackedFace(7,face,yaw,pitch)))
            val rec = OnDeviceCompositionAdvisor.advise(f,listOf(c),CompositionPreset.AUTO,1f,emptyList())!!
            assertEquals(CompositionChoice.RIGHT_THIRD,rec.choice)
        }
    }

    @Test fun keepThePortraitUnlessTheNewFrameActuallyExcludesTheDistraction() {
        val face = FaceBox(.40,.23,.60,.46)
        val body = FaceBox(.28,.14,.72,.85)
        val person = candidate(body).copy(associatedFace = face, associatedTrackingId = 7, headEulerAngleY = 0f)
        fun advice(turn: Int, bright: IntRange, yaw: Float = 0f, preset: CompositionPreset = CompositionPreset.AUTO,
            other: FaceBox? = null, clutter: Double = .1): Recommendation {
            val axes = CaptureAxes(turn)
            val data = SubjectPixels(100,100,IntArray(10000) {
                val x = it % 100
                (if (x in bright && it / 100 in 20..60) 244 else 106) shl 16
            })
            val faces = listOfNotNull(face,other).map(axes.inverse::box)
            val scene = frame.copy(observation = obs.copy(pose = eyeLevel.forDisplay(-turn)),
                axes = axes, faces = faces, pixels = data.rotated(axes.inverse),
                backgroundClutter = clutter, trackedFaces = listOf(TrackedFace(7,faces.first(),yaw)))
            return OnDeviceCompositionAdvisor.advise(scene,listOf(axes.inverse.candidate(person.copy(
                headEulerAngleY = yaw))),preset,1f,emptyList())!!
        }
        for (turn in 0..3) {
            val plan = advice(turn,90..99)
            assertEquals(CompositionChoice.RIGHT_THIRD,plan.choice)
            assertTrue(plan.reason.contains("亮"))
            assertEquals(CompositionChoice.LEFT_THIRD,advice(turn,0..9).choice)
            assertEquals(CompositionChoice.KEEP,advice(turn,73..81).choice)
            assertEquals(CompositionChoice.KEEP,advice(turn,0..99,clutter=.90).choice)
            assertNull(advice(turn,0..99,clutter=.90).directorCue)
            assertEquals(CompositionChoice.LEFT_THIRD,advice(turn,90..99,yaw=32f).choice)
            assertEquals(CompositionChoice.LEFT_THIRD,advice(turn,90..99,preset=CompositionPreset.RULE_OF_THIRDS).choice)
            assertEquals(CompositionChoice.RIGHT_THIRD,advice(turn,IntRange.EMPTY,
                other=FaceBox(.91,.23,.99,.35)).choice)
            assertEquals(CompositionChoice.KEEP,advice(turn,IntRange.EMPTY,
                other=FaceBox(.79,.23,.95,.35)).choice)
        }
    }

    @Test fun scenicAndGroupPortraitsDoNotTreatTheWholeBackgroundAsAnObstruction() {
        val faces = listOf(FaceBox(.26,.20,.39,.35),FaceBox(.54,.22,.67,.37))
        val group = SubjectCandidates.build(faces,emptyList()).first { it.isGroup }
        val scene = frame.copy(faces=faces,backgroundClutter=.95,pixels=pixels)
        val advice = OnDeviceCompositionAdvisor.advise(scene,listOf(group),CompositionPreset.AUTO,1f,emptyList())!!
        assertEquals(CompositionChoice.GROUP_BALANCE,advice.choice)
        assertNull(advice.directorCue)
        val scenic = OnDeviceCompositionAdvisor.advise(scene,listOf(group.members.first()),
            CompositionPreset.SCENIC_SPACE,1f,listOf(1f,2f))!!
        assertEquals(CompositionChoice.SCENIC_PORTRAIT,scenic.choice)
        assertNull(scenic.directorCue)
        assertNull(scenic.suggestedZoom)
    }

    @Test fun b6ReorderingBystandersDoesNotChangeLightOnTheLockedPerson() {
        val b = FaceBox(.30,.16,.65,.80)
        val face = FaceBox(.40,.18,.54,.34)
        val locked = TrackedFace(7,face)
        val other = TrackedFace(9,FaceBox(.66,.23,.80,.38))
        val source = frame.copy(faces=listOf(face,other.box),trackedFaces=listOf(locked,other))
        val c = candidate(b).copy(associatedFace=face,associatedTrackingId=7,userPicked=true)
        val rec = OnDeviceCompositionAdvisor.advise(source,listOf(c),CompositionPreset.AUTO,1f,emptyList())!!
        val target = (RememberedComposition.recommended(source,rec,SubjectOutline.instantBox(obs,rec.subject,pixels))
            as PlanResult.Accepted).value
        for (order in listOf(listOf(locked,other),listOf(other,locked))) {
            val measured = target.meteringFaces(obs,order).single()
            val (l,r) = cheekMedians(measured) { x,_ -> if (x < .47 || x > .74) 165 else 110 }
            val guidance = LightFinder.analyze(LightSample(135,140,135,130,130,subjectLeftMean=l,subjectRightMean=r,hasFace=true))
            assertEquals(55,guidance.cheekDifference)
            assertEquals(LightPosition.LEFT_SIDE,guidance.position)
        }
    }

    @Test fun b2ZoomIsWithdrawnIfTheLockedPersonWalksCloser() {
        val c = candidate(FaceBox(.39,.28,.61,.66))
        val rec = parsed(c,"center",2f)
        val outline = SubjectOutline.instantBox(obs,rec.subject,pixels)
        val target = (RememberedComposition.recommended(frame,rec,outline) as PlanResult.Accepted).value
        assertEquals(2f,target.liveSuggestedZoom(obs.pose,obs.lens,1f,null))
        val closer = TrackedShift(0.0,0.0,obs.lens,20,matched=true,scale=1.65)
        assertNull(target.liveSuggestedZoom(obs.pose,obs.lens,1f,closer))
    }

    @Test fun b3CloudFreeBoxReturnsToThePreviewThatSuppliedTheJpeg() {
        val fields = mapOf("choice" to "center","reason" to "杯子居中","confidence" to .90,"subject" to
            mapOf("name" to "杯子","kind" to "object","box" to listOf(170,250,420,650),"point" to listOf(260,480)))
        val reply = ModelReply.from(fields,true)!!
        for (turn in 0..3) {
            val axes = CaptureAxes(turn)
            val preview = reply.toPreview(axes,emptyList())
            val rec = (preview.decision as PlanResult.Accepted).value
            assertEquals(axes,rec.framing.axes)
            assertTrue(axes.point(rec.subject.seed!!).distance(reply.subject!!.seed!!) < 1e-8)
            val actual = axes.box(rec.subject.bounds)
            assertTrue(actual.corners.zip(reply.subject.bounds.corners).all { (x,y) -> x.distance(y) < 1e-8 })
        }
    }

    @Test fun b1HorizonEvidenceRejectsUniformOrRepeatedBands() {
        fun landscape(value: (Int) -> Int) = SubjectPixels(80,64,IntArray(80*64) { value(it/80) shl 16 })
        assertEquals(.3125,horizonLine(landscape { if(it<20) 190 else 90 },CaptureAxes())!!,.025)
        assertNull(horizonLine(landscape { 150 },CaptureAxes()))
        assertNull(horizonLine(landscape { if(it in 20..37) 190 else 90 },CaptureAxes()))
    }

    @Test fun b6CheekMediansIgnoreClippedSpotsAndCompetingNeon() {
        val face = FaceBox(.2,.2,.4,.5)
        val cheeks = cheekMedians(face) { x,y -> if (abs(y-.383)<.001) 255 else if(x<.3) 130 else 118 }
        assertEquals(130 to 118,cheeks)
        fun light(l: Int?,r: Int?) = LightFinder.analyze(LightSample(125,100,183,128,128,
            subjectLeftMean=l,subjectRightMean=r,hasFace=true))
        for (l in listOf(130,163)) assertEquals(LightPosition.UNCERTAIN,light(l,118).position)
        assertEquals(LightPosition.UNCERTAIN,light(null,null).position)
        val g = LightFinder.analyze(LightSample(51,51,51,51,51,-40,75,72,hasFace=true))
        assertEquals(LightPosition.BACKLIT,g.position)
        assertTrue(g.ambientDark)
        assertEquals(-40,g.faceBackgroundContrast)
        assertEquals(3,g.cheekDifference)
    }

    @Test fun b7CoreProtocolIsBoundedAcrossFeatureAndCandidateModes() {
        val c = candidate(FaceBox(.4,.2,.6,.7))
        fun prompt(group: List<SubjectCandidate>,exp: Boolean,filter: Boolean,ref: Boolean,preset: CompositionPreset) =
            ChatProtocol.promptFor(preset,group,requestExposureAdvice=exp,requestFilterAdvice=filter,
                hasReferenceImage=ref,separatePoseChannel=true)
        fun choices(s: String) = s.substringAfter("choice可选[").substringBefore("]").split("|").toSet()
        for (exp in listOf(false,true)) for (filter in listOf(false,true)) for (ref in listOf(false,true))
            for (preset in CompositionPreset.entries) for (group in listOf(emptyList(),listOf(c))) {
                val s = prompt(group,exp,filter,ref,preset)
                assertTrue(s.length < 900)
                assertEquals(exp,"\"exposure\"" in s)
                assertEquals(filter,"\"filter\"" in s)
                assertEquals(ref,"pose_cue" in s)
                assertFalse("pose_options" in s)
                assertTrue(choices(s).all { CompositionChoice.parse(it) != null })
                assertFalse("low_angle_tall" in choices(s))
                if (preset == CompositionPreset.SCENIC_SPACE) assertTrue("scenic_portrait" in choices(s))
                if (preset == CompositionPreset.RULE_OF_THIRDS) assertEquals(setOf("left_third","right_third","keep"),choices(s))
            }
    }

    @Test fun b7EdgeAndLegEvidenceRewritesClearEveryStaleInstruction() {
        val p = candidate(FaceBox(.33,.2,.89,.72))
        val plan = parsed(p,"right_third").withMeasuredBounds(p.box,source=obs)
        assertEquals(CompositionChoice.KEEP,plan.choice)
        assertEquals(Uv.CENTER,plan.aimPoint)
        for (rec in listOf(plan,parsed(p,"low_angle_tall"))) {
            assertFalse(rec.reason == "原构图")
            assertNull(rec.stepDirection)
            assertNull(rec.directorCue)
            assertNull(rec.referenceGuidance)
            assertTrue(rec.poseOptions.isEmpty())
        }
    }

    @Test fun b8SceneIsStableScenicIntentSurvivesAndMostSevereActionWins() {
        val small = FaceBox(.38,.45,.58,.66)
        fun score(zoom: Float,kind: PhotoSceneKind,choice: CompositionChoice?,preset: CompositionPreset=CompositionPreset.AUTO) =
            PhotoQualityEvaluator.evaluate(small,14.0,false,135,zoom,.1,false,null,
                selectedKind=kind,choice=choice,preset=preset)
        for (zoom in listOf(1f,1.16f)) assertEquals(PhotoSceneKind.STILL_LIFE,score(zoom,PhotoSceneKind.STILL_LIFE,null).sceneKind)
        for ((choice,preset) in listOf(CompositionChoice.SCENIC_PORTRAIT to CompositionPreset.AUTO,
            CompositionChoice.KEEP to CompositionPreset.SCENIC_SPACE)) {
            val result=score(1f,PhotoSceneKind.PORTRAIT,choice,preset)
            assertTrue(result.deductions.none { "偏小" in it.label })
            assertFalse("2×" in result.nextShotTip.orEmpty())
        }
        val close = score(1f,PhotoSceneKind.PORTRAIT,CompositionChoice.TIGHT_TOP)
        assertTrue(close.deductions.any { it.label=="主体偏小" && it.penalty==16 })
        assertEquals(26,close.deductions.first().penalty)
        assertEquals(close.deductions.first().tip,close.nextShotTip)
        assertTrue("调平" in close.nextShotTip.orEmpty())
    }

    @Test fun b8ChangingOnlyClothingLeavesBackgroundMeasurementUnchanged() {
        val body=FaceBox(.21,.20,.71,.81)
        fun texture(busy: Boolean) = SubjectPixels(100,100,IntArray(10000) { i ->
            val x=i%100
            val y=i/100
            (if (busy && x in 21..70 && y in 20..80) (x*53+y*73)%256 else 128) shl 16
        })
        val clean=PhotoQualityEvaluator.estimateBackgroundClutter(texture(false),body)!!
        val floral=PhotoQualityEvaluator.estimateBackgroundClutter(texture(true),body)!!
        assertEquals(clean,floral,.000001)
        assertTrue(PhotoQualityEvaluator.estimateBackgroundClutter(texture(true),FaceBox(.36,.22,.49,.36))!! > floral+.05)
    }
}
