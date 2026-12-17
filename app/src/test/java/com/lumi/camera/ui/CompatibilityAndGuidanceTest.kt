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
import com.lumi.camera.shotplan.ProactivityMode
import com.lumi.camera.shotplan.SubjectCandidate
import com.lumi.camera.shotplan.VisionChat
import com.lumi.camera.vision.CloseupFraming
import com.lumi.camera.vision.FaceBox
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
            assertEquals("先移步，再对准绿环", stepBanner(pending)?.text)
            assertEquals("再拍时先移步，再对准绿环", stepBanner(pending, fired = true)?.text)
            assertEquals(
                "再拍时先移步，再对准绿环",
                stepBanner(pending.copy(isOfflineBaseline = true), "正在云端精修构图…", fired = true)?.text,
            )
            assertNull(stepBanner(pending)?.subtitle)
            assertEquals("往右移一点", stepBanner(pending.copy(stepProgress = progress.copy(satisfied = true)))?.text)
            assertEquals("往左移一点", stepBanner(frame.copy(ring = Point(160f, 500f)))?.text)
        }
    }

    @Test
    fun recoveryAndShutterFeedbackKeepPriorityOverTheStep() {
        val step = StepProgress(StepDirection.RIGHT, .2f, satisfied = false)
        val frame = Viewfinder(hasTarget = true, ring = Point(180f, 500f), stepProgress = step)
        assertEquals(step, frame.guidanceStep())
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
    fun guidanceBannerStabilizerHoldsDirectionalCueAndReportsRemainingHold() {
        val stabilizer = GuidanceBannerStabilizer()
        val left = GuidanceBanner("往左移一点")
        val right = GuidanceBanner("往右移一点")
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
        assertEquals("往右移一点", refiningBanner?.text)
        assertEquals("云端精修中…", refiningBanner?.subtitle)
    }

    @Test
    fun directionalMoveCueMapsRingOffsetToShortActionableText() {
        assertEquals("往右移一点", directionalMoveCue(Point(750f, 500f), 1000f, 1000f))
        assertEquals("往左移一点", directionalMoveCue(Point(250f, 500f), 1000f, 1000f))
        assertEquals("稍微抬高一点", directionalMoveCue(Point(500f, 220f), 1000f, 1000f))
        assertEquals("稍微放低一点", directionalMoveCue(Point(500f, 780f), 1000f, 1000f))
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
        val squareMapped = PostShotRecrop.mapPortraitBoxToSavedPhoto(
            box = portraitBox,
            surfaceRotation = Surface.ROTATION_0,
            aspectRatio = CaptureAspectRatio.RATIO_1_1,
        )
        assertNotNull(squareMapped)
        assertEquals(0.2, squareMapped!!.left, 1e-3)
        assertEquals(0.6, squareMapped.right, 1e-3)
        assertTrue(squareMapped.top < 0.25 && squareMapped.bottom > 0.75)

        val landscapeMapped = PostShotRecrop.mapPortraitBoxToSavedPhoto(
            box = portraitBox,
            surfaceRotation = Surface.ROTATION_90,
            aspectRatio = CaptureAspectRatio.RATIO_3_4,
        )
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
