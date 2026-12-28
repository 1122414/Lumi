package com.lumi.camera.ui

import android.view.Surface
import com.lumi.camera.camera.CaptureAspectRatio
import com.lumi.camera.camera.DeviceQuirks
import com.lumi.camera.camera.OemFamily
import com.lumi.camera.camera.Point
import com.lumi.camera.camera.Viewfinder
import com.lumi.camera.camera.buildSubjectChoiceChips
import com.lumi.camera.guidance.GuideEvidence
import com.lumi.camera.guidance.StepDirection
import com.lumi.camera.guidance.StepProgress
import com.lumi.camera.guidance.Uv
import com.lumi.camera.observability.LumiCrashGuard
import com.lumi.camera.shotplan.ChatProtocol
import com.lumi.camera.shotplan.ConnectionResult
import com.lumi.camera.shotplan.PoseSubjectGroup
import com.lumi.camera.shotplan.ProactivityMode
import com.lumi.camera.shotplan.SubjectCandidate
import com.lumi.camera.shotplan.VisionChat
import com.lumi.camera.vision.CloseupFraming
import com.lumi.camera.vision.FaceBox
import com.lumi.camera.vision.HeadLine
import com.lumi.camera.vision.LightFinder
import com.lumi.camera.vision.LightSample
import com.lumi.camera.shotplan.PortraitViewpoint
import com.lumi.camera.shotplan.CompositionPreset
import com.lumi.camera.vision.PostShotRecrop
import com.lumi.camera.vision.SubjectPixels
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CompatibilityAndGuidanceTest {
    @Test
    fun suggestPickingAPoseFaceOnlyForAmbiguousSinglePortraits() {
        for (group in PoseSubjectGroup.entries) {
            val single = group == PoseSubjectGroup.FEMALE || group == PoseSubjectGroup.MALE
            assertEquals(single, needsPoseFacePick(group, faces = 2, hasTarget = false, showSilhouette = true))
            assertFalse(needsPoseFacePick(group, faces = 1, hasTarget = false, showSilhouette = true))
            assertFalse(needsPoseFacePick(group, faces = 0, hasTarget = false, showSilhouette = true))
            assertFalse(needsPoseFacePick(group, faces = 3, hasTarget = true, showSilhouette = true))
            assertFalse(needsPoseFacePick(group, faces = 2, hasTarget = false, showSilhouette = false))
        }
    }


    @Test
    fun xiaomiMixFlipDisablesVendorExtensionsAndGlFilterPreview() {
        val flip2 = DeviceQuirks.resolve(
            manufacturer = "Xiaomi",
            brand = "Xiaomi",
            model = "2505APX7BC",
            sdkInt = 35,
        )
        assertEquals(OemFamily.XIAOMI, flip2.oem)
        assertFalse(flip2.allowVendorExtensions)
        assertFalse(flip2.allowFilterPreviewEffect)

        val flipByName = DeviceQuirks.resolve(
            manufacturer = "Xiaomi",
            brand = "Xiaomi",
            model = "Xiaomi MIX Flip 2",
            sdkInt = 35,
        )
        assertFalse(flipByName.allowVendorExtensions)
        assertFalse(flipByName.allowFilterPreviewEffect)

        val regularXiaomi = DeviceQuirks.resolve(
            manufacturer = "Xiaomi",
            brand = "Xiaomi",
            model = "24129PN74C",
            sdkInt = 35,
        )
        assertTrue(regularXiaomi.allowVendorExtensions)
        assertTrue(regularXiaomi.allowFilterPreviewEffect)
    }

    @Test
    fun visionChatClassifiesDeepSeekTextOnlyAndUnsupportedReasoningErrors() {
        val (kindDs, noticeDs) = VisionChat.classifyHttpError(
            code = 400,
            errorBody = """{"error":{"message":"Failed to deserialize the JSON body: unknown variant `image_url`, expected `text`"}}""",
            modelName = "custom-model",
        )
        assertEquals(ConnectionResult.FORMAT, kindDs)
        assertTrue(noticeDs.contains("不支持图片识别"))

        // Vision model reporting an image payload size issue should NOT be misclassified as text-only.
        val (kindTooLarge, noticeTooLarge) = VisionChat.classifyHttpError(
            code = 400,
            errorBody = "{\n  \"error\": {\n    \"message\": \"Invalid image_url: payload too large\"\n  }\n}",
            modelName = "gpt-4o",
        )
        assertFalse(noticeTooLarge.contains("不支持图片识别"))
        assertTrue(noticeTooLarge.contains("payload too large"))
        assertEquals(ConnectionResult.FORMAT, kindTooLarge)

        assertTrue(
            VisionChat.isUnsupportedReasoningParam(
                400,
                """{"error":{"message":"Unknown parameter: 'reasoning_effort'"}}""",
            ),
        )
        assertFalse(
            VisionChat.isUnsupportedReasoningParam(
                400,
                """{"error":{"message":"unknown variant image_url"}}""",
            ),
        )

        val (kind404, notice404) = VisionChat.classifyHttpError(
            code = 404,
            errorBody = """{"error":{"message":"The model `foo-vl` does not exist"}}""",
            modelName = "foo-vl",
        )
        assertEquals(ConnectionResult.FORMAT, kind404)
        assertTrue(notice404.contains("foo-vl"))

        val (kindPath404, noticePath404) = VisionChat.classifyHttpError(
            code = 404,
            errorBody = """{"error":{"message":"Route /v2/chat not found"}}""",
            modelName = "gpt-4o",
        )
        assertEquals(ConnectionResult.SERVICE, kindPath404)
        assertTrue(noticePath404.contains("接口地址"))
    }

    @Test
    fun chatProtocolExtractsJsonWrappedInCommentaryOrMarkdown() {
        val wrapped = """好的，建议构图如下：
```json
{"candidate":1,"name":"人物","choice":"left_third","reason":"左三分留白"}
```
祝你拍摄顺利！"""
        assertEquals(
            """{"candidate":1,"name":"人物","choice":"left_third","reason":"左三分留白"}""",
            ChatProtocol.extractJsonPayload(wrapped),
        )

        val doubleObj = """{"candidate":1,"choice":"keep"} {"extra":true}"""
        assertEquals("""{"candidate":1,"choice":"keep"}""", ChatProtocol.extractJsonPayload(doubleObj))

        val leadingJsonWithTrailingFence = """{"candidate":2,"choice":"center"}
```
备注说明
```"""
        assertEquals(
            """{"candidate":2,"choice":"center"}""",
            ChatProtocol.extractJsonPayload(leadingJsonWithTrailingFence),
        )
    }

    @Test
    fun showCaptureInProgressWithoutHidingLossOrClaimingSuccess() {
        val waiting = Viewfinder(hasTarget = true, ready = true, autoShotPending = true)
        assertEquals("正在拍摄 · 请稳住", stepBanner(waiting)?.text)
        assertEquals("正在拍摄 · 请稳住", stepBanner(waiting.copy(ready = false))?.text)
        assertEquals("未检测到主体", stepBanner(waiting.copy(subjectLost = true), "未检测到主体")?.text)
        assertEquals("构图就绪 · 稳住自动拍", stepBanner(waiting.copy(autoShotPending = false))?.text)
    }

    @Test fun moveThePhoneNotTheModelAndRemoveHeightAdviceWhenClear() {
        val f = Viewfinder(hasTarget = true, ring = Point(400f,350f), settling = true, headLine = HeadLine.RAISE)
        val stabilizer = GuidanceBannerStabilizer()
        val raise = stepBanner(f)!!
        assertEquals(GuideAction.HEIGHT,raise.action)
        assertTrue(raise.text.contains("抬高手机"))
        assertEquals(raise,stabilizer.update(raise,0))
        val lower = stepBanner(f.copy(headLine = HeadLine.LOWER),"正在云端精修构图…")!!
        assertTrue(lower.text.contains("放低手机"))
        assertEquals(lower,stabilizer.update(lower,250))
        assertEquals(GuideAction.STEADY,stabilizer.update(stepBanner(f.copy(headLine = null)),260)?.action)
        assertEquals("正在找回主体",stepBanner(f.copy(subjectLost = true))?.text)
        assertEquals("正在拍摄 · 请稳住",stepBanner(f.copy(autoShotPending = true))?.text)
        assertEquals("已对齐 · 正在确认主体",stepBanner(f.copy(alignedHint = "已对齐 · 正在确认主体"))?.text)
        assertEquals(GuideAction.ZOOM,stepBanner(f.copy(suggestedZoom=2f))?.action)
    }

    private fun stepBanner(frame: Viewfinder, status: String? = null, fired: Boolean = false) =
        resolveGuidanceBanner(
            frame = frame,
            bound = true,
            front = false,
            recommendationStatus = status,
            autoShoot = true,
            autoShotFired = fired,
            proactivityMode = ProactivityMode.PROACTIVE,
            viewWidthPx = 1000f,
            viewHeightPx = 1000f,
        )

    @Test
    fun askForTheStepBeforePanningEvenWhenTheRingPointsTheOtherWay() {
        val frame = Viewfinder(hasTarget = true, ring = Point(780f, 500f))
        for (direction in StepDirection.entries) {
            val progress = StepProgress(direction, .3f, satisfied = false)
            val pending = frame.copy(stepProgress = progress)
            if (direction == StepDirection.BACK) {
                assertEquals("身后安全再退半步", pending.guidanceStep()?.direction?.label)
            }
            assertEquals(GuideAction.STEP, stepBanner(pending)?.action)
            assertEquals(direction.label, stepBanner(pending)?.text)
            assertEquals(direction.label, stepBanner(pending, fired = true)?.text)
            assertEquals(
                direction.label,
                stepBanner(pending.copy(isOfflineBaseline = true), "正在云端精修构图…", fired = true)?.text,
            )
            assertNull(stepBanner(pending)?.subtitle)
            assertEquals("镜头向右转一点", stepBanner(pending.copy(stepProgress = progress.copy(satisfied = true)))?.text)
            assertEquals("镜头向左转一点", stepBanner(frame.copy(ring = Point(160f, 500f)))?.text)
        }
    }

    @Test
    fun recoveryAndShutterFeedbackKeepPriorityOverTheStep() {
        val step = StepProgress(StepDirection.RIGHT, .2f, satisfied = false)
        val frame = Viewfinder(hasTarget = true, ring = Point(180f, 500f), stepProgress = step)
        assertEquals(step, frame.guidanceStep())
        val capturing = frame.copy(autoShotPending = true)
        assertEquals("正在拍摄 · 请稳住", stepBanner(capturing)?.text)
        assertNull(capturing.guidanceStep())
        assertNull(capturing.copy(stepProgress = step.copy(satisfied = true)).guidanceStep())
        assertEquals(step, capturing.copy(autoShotPending = false).guidanceStep())
        assertNull(frame.copy(suggestedZoom = 2f).guidanceStep())
        assertNull(frame.copy(subjectLost = true).guidanceStep())
        assertNull(frame.copy(viewpointDrifted = true).guidanceStep())
        assertNull(frame.copy(ring = null).guidanceStep())
        val offscreen = frame.copy(evidence = GuideEvidence.RETURN_DIRECTION)
        assertNull(offscreen.guidanceStep())
        assertEquals("转回推荐构图方向", stepBanner(offscreen)?.text)
        assertEquals("正在找回主体", stepBanner(frame.copy(ring = null))?.text)
        assertEquals("未检测到主体", stepBanner(frame.copy(subjectLost = true), "未检测到主体")?.text)
        assertEquals("轻轻调平手机", stepBanner(frame.copy(rollDeg = 15.0))?.text)
        val ready = frame.copy(ready = true, stepProgress = step.copy(satisfied = true))
        assertEquals("构图就绪 · 稳住自动拍", stepBanner(ready)?.text)
        assertEquals("稳住 · 可以拍", stepBanner(ready, fired = true)?.text)
    }

    @Test
    fun alignedAndCloudMessagesStayConsistentWithTheVisibleStep() {
        val step = StepProgress(StepDirection.LEFT, .3f, satisfied = false)
        val frame = Viewfinder(hasTarget = true, ring = Point(800f, 500f), stepProgress = step)
        assertNull(frame.copy(confirmBackground = true).guidanceStep())
        val hint = "已对齐 · 向左挪半步"
        assertEquals(hint, stepBanner(frame.copy(alignedHint = hint))?.text)
        assertEquals(step.direction.label, stepBanner(frame.copy(isOfflineBaseline = true), "正在云端精修构图…")?.text)
    }

    @Test fun lockedPortraitTakesPriorityOverOtherFacesAndModelPoseLabels() {
        val frame = Viewfinder(liveFaceCount = 5, poseGender = PoseSubjectGroup.GROUP)
        val preferred = PoseSubjectGroup.MALE
        assertEquals(preferred, frame.copy(portraitCount = 1).poseGroupForTarget(preferred))
        assertEquals(PoseSubjectGroup.COUPLE, frame.copy(portraitCount = 2).poseGroupForTarget(preferred))
        assertEquals(PoseSubjectGroup.GROUP, frame.copy(liveFaceCount = 1, portraitCount = 3).poseGroupForTarget(preferred))
        assertEquals(PoseSubjectGroup.GROUP, frame.poseGroupForTarget(preferred))
    }

    @Test fun viewpointAdviceLeavesShutterReferenceAndExplicitAnglesAlone() {
        val tip = PortraitViewpoint.LOWER_WAIST
        val manual = Viewfinder(hasTarget = true, ring = Point(500f,500f), ready = true, portraitCount = 1,
            portraitViewpoint = tip)
        fun show(frame: Viewfinder, front: Boolean = false, preset: CompositionPreset = CompositionPreset.AUTO,
            mode: ProactivityMode = ProactivityMode.MANUAL) = resolveGuidanceBanner(
                frame, true, front, null, false, false, mode, 1000f, 1000f, preset)
        assertEquals(tip.tip, show(manual)?.subtitle)
        assertEquals("机位建议", show(manual)?.optionalTip)
        assertEquals("可以拍", show(manual)?.text)
        assertEquals(true, show(manual)?.ready)
        assertEquals(tip.hint, show(manual.copy(ready = false))?.subtitle)
        assertNull(show(manual.copy(ready = false))?.optionalTip)
        assertNull(show(manual, front = true)?.subtitle)
        assertNull(show(manual, preset = CompositionPreset.LOW_ANGLE)?.subtitle)
        assertNull(show(manual, mode = ProactivityMode.QUIET)?.subtitle)
        assertNull(show(manual.copy(referenceGuidance = com.lumi.camera.shotplan.ReferenceGuidance(beyondTip = "保留原角度")))?.subtitle)
        assertNull(stepBanner(manual)?.subtitle)
        val light = LightFinder.analyze(LightSample(160,160,160,160,160, -70, hasFace = true))
        assertEquals(light.photographerTip, show(manual.copy(lightGuidance = light))?.subtitle)
    }

    @Test fun showTheLivePhotographerTipOnlyWhenItDoesNotCompeteWithCapture() {
        val light = LightFinder.analyze(LightSample(160,160,160,160,160, -70, hasFace = true))
        val frame = Viewfinder(hasTarget = true, ring = Point(500f,500f), ready = true,
            portraitCount = 1, lightGuidance = light)
        assertEquals(light.photographerTip, stepBanner(frame, fired = true)?.subtitle)
        assertEquals("用光建议", stepBanner(frame, fired = true)?.optionalTip)
        assertNull(stepBanner(frame)?.optionalTip)
        val refining = stepBanner(frame.copy(isOfflineBaseline = true), "正在云端精修构图…", fired = true)
        assertNull(refining?.optionalTip)
        assertEquals("云端精修中…", refining?.subtitle)
        assertNull(stepBanner(frame)?.subtitle)
        assertNull(stepBanner(frame.copy(autoShotPending = true))?.subtitle)
        assertNull(stepBanner(frame.copy(subjectLost = true), fired = true)?.subtitle)
        assertNull(stepBanner(frame.copy(ready = false, ring = Point(130f,500f)))?.subtitle)
        assertNull(stepBanner(frame.copy(incompleteGroup = true), fired = true)?.subtitle)
    }

    @Test fun optionalAdviceDisappearsWhenTheMeteringSampleIsMissingAndReturnsOnTheNextReading() {
        val light = LightFinder.analyze(LightSample(160,160,160,160,160, -70, hasFace = true))
        val frame = Viewfinder(hasTarget = true, ring = Point(500f,500f), ready = true, portraitCount = 1)
        val plain = stepBanner(frame, fired = true)
        val advice = stepBanner(frame.copy(lightGuidance = light), fired = true)
        val stable = GuidanceBannerStabilizer()
        assertEquals(advice, stable.update(advice, 0))
        assertEquals(plain, stable.update(plain, 100))
        assertEquals(advice, stable.update(advice, 200))
        assertEquals(plain, stable.update(plain, 300))
        assertEquals("构图就绪 · 稳住自动拍", stable.update(stepBanner(frame), 400)?.text)
    }

    @Test fun oneInstructionAtATimeAndStopTurningAsSoonAsTheTargetIsReached() {
        val f = Viewfinder(hasTarget = true, ring = Point(260f, 500f), reason = "主体放右三分")
        val pan = stepBanner(f)!!
        val other = stepBanner(f.copy(ring = Point(700f, 500f)))!!
        assertNull(pan.subtitle)
        assertEquals(GuideAction.PAN, pan.action)
        val stable = GuidanceBannerStabilizer()
        assertEquals(pan, stable.update(pan, 0))
        assertEquals(pan, stable.update(other, 80))
        assertEquals(other, stable.update(other, 240))
        val hold = stepBanner(f.copy(settling = true))!!
        assertEquals("位置合适，稳住手机", stable.update(hold, 250)?.text)
        assertFalse(hold.ready)
        val zoom = stepBanner(f.copy(settling = true, suggestedZoom = 2f))
        assertEquals(GuideAction.ZOOM, stable.update(zoom, 260)?.action)
        assertEquals("正在找回主体", stable.update(stepBanner(f.copy(subjectLost = true)), 270)?.text)
    }

    @Test
    fun guidanceBannerStabilizerHoldsDirectionalCueAndReportsRemainingHold() {
        val stabilizer = GuidanceBannerStabilizer()
        val left = GuidanceBanner("镜头向左转一点")
        val right = GuidanceBanner("镜头向右转一点")
        val ready = GuidanceBanner("稳住 · 可以拍", ready = true)
        val lost = GuidanceBanner("未检测到主体，移回画面或重新推荐")

        assertEquals(left, stabilizer.update(left, nowMs = 1_000L, minHoldMs = 1_500L))
        // 500ms later: holds previous directional text and exposes remaining hold duration for timer re-check.
        assertEquals(left, stabilizer.update(right, nowMs = 1_500L, minHoldMs = 1_500L))
        assertEquals(1_000L, stabilizer.remainingHoldMs(right, nowMs = 1_500L, minHoldMs = 1_500L))
        // 1600ms later: hold expired, updates cleanly.
        assertEquals(right, stabilizer.update(right, nowMs = 2_600L, minHoldMs = 1_500L))
        assertEquals(0L, stabilizer.remainingHoldMs(right, nowMs = 2_600L, minHoldMs = 1_500L))
        // Urgent status / lost-subject notices bypass hold immediately.
        assertEquals(lost, stabilizer.update(lost, nowMs = 2_650L, minHoldMs = 1_500L))
        // Ready state bypasses hold window immediately.
        assertEquals(ready, stabilizer.update(ready, nowMs = 2_700L, minHoldMs = 1_500L))
        // Clearing bypasses hold window immediately.
        assertEquals(null, stabilizer.update(null, nowMs = 2_750L, minHoldMs = 1_500L))
    }

    @Test
    fun alignmentAsksToHoldSteadyBeforeTheAutomaticShutterIsCommitted() {
        fun banner(auto: Boolean, fired: Boolean, status: String? = null) = resolveGuidanceBanner(
            frame = Viewfinder(hasTarget = true, ready = true, isOfflineBaseline = true, ring = Point(500f, 500f)),
            bound = true,
            front = false,
            recommendationStatus = status,
            autoShoot = auto,
            autoShotFired = fired,
            proactivityMode = ProactivityMode.PROACTIVE,
            viewWidthPx = 1000f,
            viewHeightPx = 1000f,
        )?.text

        assertEquals("构图就绪 · 稳住自动拍", banner(auto = true, fired = false))
        assertEquals("构图就绪 · 稳住自动拍", banner(auto = true, fired = false, status = "正在云端精修构图…"))
        assertEquals("稳住 · 可以拍", banner(auto = false, fired = false))
        assertEquals("稳住 · 可以拍", banner(auto = true, fired = true))
    }

    @Test
    fun resolveGuidanceBannerDoesNotHijackOfflineSubjectLostStatus() {
        val lostFrame = Viewfinder(
            hasTarget = true,
            ring = null,
            reason = "人物左三分",
            isOfflineBaseline = true,
        )
        val banner = resolveGuidanceBanner(
            frame = lostFrame,
            bound = true,
            front = false,
            recommendationStatus = "未检测到主体，移回画面或重新推荐",
            autoShoot = false,
            autoShotFired = false,
            proactivityMode = ProactivityMode.PROACTIVE,
            viewWidthPx = 1000f,
            viewHeightPx = 1333f,
        )
        assertNotNull(banner)
        assertEquals("未检测到主体，移回画面或重新推荐", banner!!.text)
        assertNull(banner.subtitle)

        val refiningFrame = Viewfinder(
            hasTarget = true,
            ring = Point(700f, 666f),
            reason = "人物左三分",
            isOfflineBaseline = true,
        )
        val refiningBanner = resolveGuidanceBanner(
            frame = refiningFrame,
            bound = true,
            front = false,
            recommendationStatus = "正在云端精修构图…",
            autoShoot = false,
            autoShotFired = false,
            proactivityMode = ProactivityMode.PROACTIVE,
            viewWidthPx = 1000f,
            viewHeightPx = 1333f,
        )
        assertEquals("镜头向右转一点", refiningBanner?.text)
        assertEquals("云端精修中…", refiningBanner?.subtitle)
    }

    @Test
    fun directionalMoveCueMapsRingOffsetToShortActionableText() {
        assertEquals("镜头向右转一点", directionalMoveCue(Point(750f, 500f), 1000f, 1000f))
        assertEquals("镜头向左转一点", directionalMoveCue(Point(250f, 500f), 1000f, 1000f))
        assertEquals("镜头向上抬一点", directionalMoveCue(Point(500f, 220f), 1000f, 1000f))
        assertEquals("镜头向下压一点", directionalMoveCue(Point(500f, 780f), 1000f, 1000f))
        assertEquals("微调对准绿环", directionalMoveCue(Point(510f, 495f), 1000f, 1000f))
    }

    @Test
    fun closeupZoomAndSubjectPixelsAndRecropHandleEdgeCasesSafely() {
        val snapped = CloseupFraming.snapZoomToOpticalStop(
            desiredZoom = 1.6f,
            currentZoom = 0.6f,
            zoomStops = listOf(0.6f, 1f),
            maxZoom = 1.4f,
        )
        assertTrue(snapped <= 1.4f && snapped >= 0.6f)

        val pixels = SubjectPixels(4, 4, IntArray(16) { it + 1 })
        assertNull(pixels.at(Double.NaN, 0.5))
        assertNull(pixels.at(0.5, Double.NaN))
        assertNotNull(pixels.at(0.5, 0.5))

        val portraitBox = FaceBox(0.2, 0.25, 0.6, 0.75)
        val squareMapped = com.lumi.camera.vision.ShotViewport(Surface.ROTATION_0, 1f).map(portraitBox)
        assertNotNull(squareMapped)
        assertEquals(0.2, squareMapped!!.left, 1e-3)
        assertEquals(0.6, squareMapped.right, 1e-3)
        assertEquals(portraitBox, squareMapped)

        val landscapeMapped = com.lumi.camera.vision.ShotViewport(Surface.ROTATION_90, 4f / 3f).map(portraitBox)
        assertNotNull(landscapeMapped)
        assertEquals(0.25, landscapeMapped!!.left, 1e-6)
        assertEquals(0.4, landscapeMapped.top, 1e-6)
    }

    @Test
    fun crashGuardSanitizesJsonQuotedSecretsAndGeminiKeys() {
        val raw = """{"api_key": "my-secret-value-123", "url": "https://api.example.com?key=AIzaSyD1234567890abcdefghijk"}"""
        val clean = LumiCrashGuard.sanitize(raw)
        assertFalse(clean.contains("my-secret-value-123"))
        assertFalse(clean.contains("AIzaSyD1234567890abcdefghijk"))
    }

    @Test
    fun choicesFollowPreviewOrderWithSeparateGroupAndStableIdsForNearbyPeople() {
        fun person(id: Int, x: Double) =
            SubjectCandidate(id, "人物", true, FaceBox(x - .06, .25, x + .06, .70), Uv(x, .4))
        val right = person(2, .75)
        val left = person(4, .12)
        val middle = person(1, .30)
        val group = left.copy(id = 3, label = "合照", isGroup = true, members = listOf(left, right))
        val chips = buildSubjectChoiceChips(listOf(middle, right, group, left), activeCandidateId = 1)
        assertEquals(listOf(4, 1, 2, 3), chips.map { it.id })
        assertEquals(listOf("左·人物 1", "左·人物 2", "右·人物", "合照"), chips.map { it.label })
        assertEquals(1, chips.single { it.selected }.id)
    }

    @Test
    fun buildSubjectChoiceChipsDisambiguatesDuplicateLabelsByPosition() {
        val candidates = listOf(
            SubjectCandidate(1, "物体", false, FaceBox(0.1, 0.3, 0.3, 0.7), Uv(0.2, 0.5)),
            SubjectCandidate(2, "物体", false, FaceBox(0.4, 0.3, 0.6, 0.7), Uv(0.5, 0.5)),
            SubjectCandidate(3, "人物", true, FaceBox(0.7, 0.2, 0.9, 0.8), Uv(0.8, 0.5)),
        )
        val chips = buildSubjectChoiceChips(candidates, activeCandidateId = 2)
        assertEquals(3, chips.size)
        assertEquals("左·物体", chips[0].label)
        assertFalse(chips[0].selected)
        assertEquals("中·物体", chips[1].label)
        assertTrue(chips[1].selected)
        assertEquals("人物", chips[2].label)
        assertFalse(chips[2].selected)
        assertTrue(buildSubjectChoiceChips(candidates.take(1), activeCandidateId = 1).isEmpty())
    }
}
