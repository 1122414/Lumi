from pathlib import Path
import struct
import subprocess
import tempfile
from threading import Event
import unittest
from unittest import mock
from xml.etree import ElementTree

import cv2
import numpy as np

from photoshoot import (
    capture_checks, check_locks, failures, log_failures, manual_previews, outline_continuity,
    published_photos, read_case, save_preview, timeline,
)
import release_replay
import replay
from scenes import measure, sha256


class PhotoshootTest(unittest.TestCase):
    def setUp(self):
        temp = tempfile.TemporaryDirectory()
        self.addCleanup(temp.cleanup)
        self.folder = Path(temp.name)
        self.path = self.folder / "model.mp4"
        self.path.write_bytes(b"clip")
        self.entry = dict(seconds=8, videoSha256=sha256(self.path), point=[.3, .4], again=[9, .5, .6])

    def test_a_native_exit_or_process_restart_invalidates_the_replay(self):
        adb = mock.Mock(side_effect=[b"431\n", b"431", b"812", b"", subprocess.CalledProcessError(1, "pidof")])
        started = replay.camera_pid(adb)
        self.assertEqual("431", replay.camera_pid(adb, started))
        for reason in ("restart", "empty result", "process gone"):
            with self.subTest(reason=reason), self.assertRaisesRegex(ValueError, "进程"):
                replay.camera_pid(adb, started)

    def test_controls_share_the_exact_input_but_keep_separate_actions(self):
        for mode in ("smart", "manual", "select", "manualselect", "retarget", "refocus"):
            case = "model" if mode == "smart" else f"model+{mode}"
            self.assertEqual((self.path, "model", mode, 12), read_case(self.folder, case, self.entry))
        self.path.write_bytes(b"other clip")
        with self.assertRaises(ValueError):
            read_case(self.folder, "model", self.entry)

    def test_rejects_unsafe_names_invalid_taps_and_actions_on_the_gray_tail(self):
        for case in ("../model", "model+other", "model+select;echo", "model+select+manual"):
            with self.assertRaises(ValueError):
                read_case(self.folder, case, self.entry)
        for xy in ([0, .5], [.5, 1.1], [float("nan"), .5]):
            with self.assertRaises(ValueError):
                read_case(self.folder, "model+select", dict(self.entry, point=xy))
        with self.assertRaises(ValueError):
            read_case(self.folder, "model+retarget", dict(self.entry, again=[12, .5, .5]))

    def test_observation_windows_include_two_tail_samples(self):
        for end in (9, 15.75, 124):
            ticks = timeline(end)
            self.assertEqual(sorted(set(ticks)), ticks)
            self.assertLess(ticks[-3], end)
            self.assertEqual([end + .5, end + 2.35], ticks[-2:])

    def test_marks_use_unique_scheduled_times_and_ordered_viewport_bounds(self):
        valid = dict(at=8, box=[.1, .2, .4, .9])
        read_case(self.folder, "model", dict(self.entry, lockChecks=[valid, dict(at=12.5, box=None)]))
        for marks in ([valid, valid], [dict(valid, at=8.1)], [dict(valid, box=[.1, .9, .2, .5])],
                      [dict(valid, box=[-1, 0, 1, 1])], [dict(valid, box=[.3, .4, .3, .6])]):
            with self.assertRaises(ValueError):
                read_case(self.folder, "model", dict(self.entry, lockChecks=marks))
        with self.assertRaises(ValueError):
            check_locks([], [valid])

    def test_continuity_measures_short_gaps_clipped_to_the_annotated_window(self):
        marks = [dict(at=t, box=True) for t in (6.6, 8, 9.5)] + [dict(at=11, box=None)]
        events = [f"{t} 1 1 D LumiGuidance: visible={state} seq={i}" for i, (t, state) in enumerate([
            (100, "false"), (106.7, "true"), (107.5, "false"), (107.58, "true"),
            (109.32, "false"), (110, "true")], 1)]
        expected = dict(windowMs=2900, visibleMs=2540, longestGapMs=180,
                        gapsMs=[[6600, 6700], [7500, 7580], [9320, 9500]],
                        firstVisibleMs=6700, gapStartReasons=[None, None, None])
        self.assertEqual(expected, outline_continuity(events, 100, marks))
        self.assertIsNone(outline_continuity(events[1:], 100, marks))
        self.assertIsNone(outline_continuity(events[:2] + events[3:], 100, marks))
        self.assertIsNone(outline_continuity([events[0], events[1], events[2].replace("107.5", "104")], 100, marks))
        self.assertIsNone(outline_continuity(["105 D LumiGuidance: outline=true"], 100, marks))
        self.assertIsNone(outline_continuity(events, 100, marks + [dict(at=12.5, box=True)]))
        self.assertIsNone(outline_continuity(events, 100, [marks[-1]]))
        self.assertEqual(0, outline_continuity(events[:1], 100, marks)["visibleMs"])
        self.assertEqual(2900, outline_continuity(["105 D LumiGuidance: visible=true seq=1"], 100, marks)["visibleMs"])

    def test_gap_reasons_distinguish_first_acquisition_from_losing_the_match(self):
        marks = [dict(at=t, box=True) for t in (6.6, 9.5)]
        events = [
            "101 D LumiGuidance: visible=false seq=1 reason=idle",
            "107 D LumiGuidance: visible=true seq=2 reason=visible",
            "108 D LumiGuidance: visible=false seq=3 reason=staleMatch",
            "108.45 D LumiGuidance: visible=true seq=4 reason=visible",
            "109.1 D LumiGuidance: visible=false seq=5 reason=noPose",
        ]
        record = outline_continuity(events, 100, marks)
        self.assertEqual(7000, record["firstVisibleMs"])
        self.assertEqual(["idle", "staleMatch", "noPose"], record["gapStartReasons"])
        self.assertEqual([[6600, 7000], [8000, 8450], [9100, 9500]], record["gapsMs"])
        self.assertIsNone(outline_continuity(events[:1], 100, marks)["firstVisibleMs"])
        late = outline_continuity(events, 100, [dict(at=t, box=True) for t in (8.2, 9)])
        self.assertEqual(7000, late["firstVisibleMs"])
        self.assertEqual(["staleMatch"], late["gapStartReasons"])

    def test_visible_dashes_follow_the_same_subject_in_each_viewport(self):
        for view in release_replay.VIEWPORTS.values():
            image = np.zeros((1440, 720, 3), np.uint8)
            for x in (144, 360):
                for y in range(round(view.y(.25)), round(view.y(.75)), 20):
                    image[y:y+12, x:x+4] = (255, 169, 70)
            image[400:800:2, 660] = (255, 169, 70)
            rows = slice(view.top, view.top + view.height)
            sample = measure(image, preview_rows=rows, locate=True)
            np.testing.assert_allclose(sample["outlineBox"], [.2, .25, .5, .75], atol=.025)
            sample.update(scheduled=8, at=8.05)
            check, = check_locks([sample], [dict(at=8, box=[.2, .25, .5, .75])])
            self.assertEqual("onTarget", check["state"])
            self.assertGreater(check["iou"], .92)

    def test_wrong_person_and_giant_box_fail_even_if_the_outline_never_disappears(self):
        target = [.25, .3, .5, .8]
        marks = [dict(at=i, box=target if i < 3 else None) for i in range(5)]
        samples = [dict(scheduled=i, outlineBox=box, outlinePixels=count) for i, (box, count) in enumerate([
            ([.52, .3, .8, .8], 500), ([0, 0, 1, 1], 1800), (None, 0), (None, 130), (None, 4)])]
        checks = check_locks(samples, marks)
        self.assertEqual(["offTarget", "offTarget", "missing", "residual", "clear"], [c["state"] for c in checks])
        scene = dict(mode="smart", auto=True, photos=[], sampleCount=1, fail=False, staged=0)
        self.assertEqual(4, len(failures(dict(scene, lockChecks=checks))))

    def test_the_same_car_scene_can_expect_a_face_or_the_wheel_in_debug(self):
        for bad in (1, "false", None):
            with self.assertRaisesRegex(ValueError, "expectPerson"):
                read_case(self.folder, "model+select", dict(self.entry, expectPerson=bad))
        for person in (False, True):
            read_case(self.folder, "model+select", dict(self.entry, expectPerson=person))
            result = dict(mode="select", auto=True, sampleCount=1, fail=False, staged=0,
                          photos=[], expectPerson=person)
            self.assertFalse(failures(dict(result, person=person)))
            for observed in (not person, None, int(person)):
                self.assertIn("未确认首个主体", failures(dict(result, person=observed))[0])
            self.assertFalse(failures(dict(result, release=True, sampleCount=None)))

    def test_no_auto_shot_is_an_observation_not_a_test_failure(self):
        scene = dict(mode="smart", auto=True, photos=[], sampleCount=1, fail=False, staged=0)
        self.assertEqual([], failures(scene))
        for changes in [dict(auto=False), dict(sampleCount=0), dict(fail=True), dict(staged=1),
                        dict(photos=[{}, {}]), dict(auto=False, mode="manual")]:
            self.assertTrue(failures(dict(scene, **changes)))
        self.assertEqual([], failures(dict(scene, auto=False, mode="manual", photos=[{}])))

    def test_preview_keeps_device_png_bytes_by_default(self):
        pixels = np.full((4, 3, 3), [220, 71, 10], np.uint8)
        original = cv2.imencode(".png", pixels)[1].tobytes()
        adb = mock.Mock(return_value=original)
        path = self.folder / "preview.png"
        np.testing.assert_array_equal(save_preview(adb, path), pixels)
        adb.assert_called_once_with("exec-out", "screencap", "-p")
        self.assertEqual(path.read_bytes(), original)

    def test_host_preview_preserves_color_and_frame_position(self):
        rgb = np.zeros((1440, 720, 3), np.uint8)
        rgb[0, -1] = [8, 71, 189]
        rgb[721, 63] = [243, 0, 12]
        rgb[-1, 0] = [24, 248, 31]
        rgba = cv2.cvtColor(rgb, cv2.COLOR_RGB2RGBA)
        adb = mock.Mock(return_value=struct.pack("<4I", 720, 1440, 1, 1) + rgba.tobytes())
        path = self.folder / "preview.png"
        actual = save_preview(adb, path, host_png=True)
        adb.assert_called_once_with("exec-out", "screencap")
        np.testing.assert_array_equal(actual, rgb[:, :, ::-1])
        np.testing.assert_array_equal(cv2.imread(str(path)), actual)

    def test_preview_rejects_empty_device_png_and_failed_host_write(self):
        path = self.folder / "preview.png"
        with self.assertRaisesRegex(ValueError, "无法解码"):
            save_preview(mock.Mock(return_value=b""), path)
        raw = struct.pack("<4I", 720, 1440, 1, 1) + bytes(720 * 1440 * 4)
        with mock.patch.object(cv2, "imwrite", return_value=False), self.assertRaises(OSError):
            save_preview(mock.Mock(return_value=raw), path, host_png=True)
        self.assertFalse(path.exists())

    def test_unknown_or_truncated_raw_buffer_cannot_trigger_a_second_screenshot(self):
        path = self.folder / "preview.png"
        body = bytes(720 * 1440 * 4)
        header = struct.pack("<4I", 720, 1440, 1, 1)
        for raw in [b"", header + body[:-1], header + body + b"x",
                    struct.pack("<4I", 1440, 720, 1, 1) + body,
                    struct.pack("<4I", 720, 1440, 2, 1) + body,
                    struct.pack("<4I", 720, 1440, 1, 2) + body]:
            adb = mock.Mock(return_value=raw)
            with self.assertRaisesRegex(ValueError, "原始截图"):
                save_preview(adb, path, host_png=True)
            adb.assert_called_once_with("exec-out", "screencap")
            self.assertFalse(path.exists())

    def test_slow_screen_capture_or_missed_slot_requires_a_repeat(self):
        scene = dict(mode="smart", auto=True, photos=[], sampleCount=1, fail=False, staged=0)

        def check(start, done):
            return failures(dict(scene, screens=[dict(scheduled=6.6, at=start, done=done)]))

        self.assertEqual([], check(6.61, 7.02))
        self.assertTrue(check(6.61, 14.32))
        self.assertTrue(check(14.32, 14.5))
        self.assertEqual([], failures(dict(scene, screens=[dict(at=6.6, done=7.0)])))
        self.assertEqual([], check(7.3, 7.5))  # a deliberate long press can straddle a slot

    def test_both_previews_can_be_in_flight_when_the_shutter_fires(self):
        started = {t: Event() for t in (5.7, 6.6)}
        pressed = Event()
        second_done = Event()

        def preview(t):
            started[t].set()
            self.assertTrue(pressed.wait(2))
            if t == 5.7:
                self.assertTrue(second_done.wait(2))
            else:
                second_done.set()
            return t

        def press():
            try:
                for ready in started.values():
                    self.assertTrue(ready.wait(2))
            finally:
                pressed.set()

        self.assertEqual([5.7, 6.6], manual_previews(timeline(12)[:2], preview, press))

    def test_manual_previews_propagate_capture_failure(self):
        with self.assertRaisesRegex(RuntimeError, "lost screen"):
            manual_previews([5.7, 6.6], mock.Mock(side_effect=RuntimeError("lost screen")), lambda: None)

    def test_a_slow_png_must_not_move_the_manual_shutter_to_another_pose(self):
        scene = dict(mode="manual", auto=False, photos=[{}], sampleCount=1, fail=False, staged=0,
                     screens=[dict(scheduled=6.6, at=6.602, done=7.32)])

        def recorded(at):
            return failures(dict(scene, action=[dict(event="manual", scheduled=7, at=at)]))

        self.assertFalse(recorded(7.004))
        self.assertFalse(recorded(7.25))
        self.assertTrue(recorded(7.382))
        self.assertTrue(recorded(8.119))
        self.assertTrue(recorded(6.6))
        self.assertFalse(failures(dict(scene, action=[dict(event="manual", at=7.38)])))
        scene["screens"] = [dict(scheduled=6.6, at=7.03, done=7.30)]
        self.assertTrue(recorded(7.004))

    def test_an_empty_exposure_cannot_pass_by_being_published_and_accepted(self):
        report = dict(mode="smart", auto=True, sampleCount=1, fail=False, staged=0,
                      photos=[dict(uniform=True)], checks=[True])
        self.assertTrue(failures(report))
        self.assertEqual([], failures(dict(report, mode="manual", auto=False, checks=[])))
        self.assertTrue(failures(dict(report, photos=[])))
        self.assertEqual([], failures(dict(report, photos=[], checks=[False])))
        self.assertEqual([], failures(dict(report, photos=[dict(uniform=False)], checks=[False, True])))

    def test_object_checks_stay_separate_from_portraits_and_manual_shots(self):
        logs = "D LumiAuto: color variation=false\nD LumiAuto: color variation=true\n"
        self.assertEqual(dict(checks=[], colorChecks=[False, True]), capture_checks(logs))
        self.assertEqual(dict(checks=[True], colorChecks=[]), capture_checks("portrait accepted=true"))
        result = dict(mode="smart", auto=True, sampleCount=1, fail=False, staged=0,
                      photos=[dict(uniform=False)], **capture_checks(logs))
        self.assertEqual([], failures(result))
        self.assertTrue(failures(dict(result, photos=[])))
        self.assertTrue(failures(dict(result, colorChecks=[False])))
        self.assertEqual([], failures(dict(result, colorChecks=[False], photos=[])))
        self.assertTrue(failures(dict(result, mode="manual", auto=False)))
        self.assertEqual([], failures(dict(result, mode="manual", auto=False, colorChecks=[])))

    def test_object_rejection_wins_even_when_the_image_contains_multiple_colors(self):
        logs = "D LumiAuto: object accepted=false variation=true\n"
        self.assertEqual(dict(checks=[], colorChecks=[False]), capture_checks(logs))
        result = dict(mode="select", auto=True, sampleCount=1, fail=False, staged=0, photos=[],
                      **capture_checks(logs))
        self.assertEqual([], failures(result))
        self.assertTrue(failures(dict(result, photos=[dict(uniform=False)])))
        logs += "D LumiAuto: object accepted=true variation=true\nD LumiAuto: portrait accepted=false\n"
        self.assertEqual(dict(checks=[False], colorChecks=[False, True]), capture_checks(logs))

    def test_model_failure_is_reported_separately_even_if_an_on_device_capture_succeeds(self):
        line = "1797407010.642 16277 17434 W LumiCamera: Cloud composition request failed\n"
        scene = dict(mode="smart", auto=True, sampleCount=1, staged=0, photos=[dict(uniform=False)])
        cloud = "云端构图请求失败，请复核模型响应和端侧引导"
        capture = "拍摄报错或存在未清理的成片"
        report = dict(scene, **log_failures(line))
        self.assertEqual([cloud], failures(report))
        self.assertEqual([cloud, capture], failures(dict(report, staged=1)))
        for message in ("Save failed", "Automatic capture failed", "Unknown operation failed"):
            other = f"W LumiCamera: {message}\n"
            self.assertEqual([capture], failures(dict(scene, **log_failures(other))))
            self.assertEqual([cloud, capture], failures(dict(scene, **log_failures(line + other))))
        vision = "W LumiCamera: Subject segmentation failed"
        warnings = release_replay.vision_warnings(vision)
        self.assertEqual([cloud, "视觉组件异常，请复核 events.log"],
                         failures(dict(scene, release=True, visionWarnings=warnings,
                                       **log_failures(vision + "\n" + line, warnings))))

    def test_release_flags_visual_fallback_even_when_a_photo_was_saved(self):
        scene = dict(mode="smart", auto=True, photos=[dict(uniform=False)], release=True, sampleCount=None,
                     staged=None, checks=None, fail=False)
        for warning in ("MediaPipe ObjectDetector unavailable; falling back to ML Kit",
                        "MediaPipe PoseLandmarker unavailable", "Subject segmenter unavailable",
                        "Subject segmentation failed; falling back gracefully",
                        "IllegalStateException: no caller found on the stack for: B2.d"):
            self.assertTrue(failures(dict(scene, visionWarnings=release_replay.vision_warnings(warning))))
        self.assertEqual([], failures(dict(scene, visionWarnings=[])))
        self.assertTrue(failures(dict(scene, release=False)))
        self.assertTrue(failures(dict(scene, photos=[dict(uniform=True)])))

    def test_release_install_keeps_offline_check_without_run_as(self):
        adb = mock.Mock(return_value=b"0")
        with self.assertRaises(RuntimeError):
            replay.install(adb, self.path, debug=False)
        self.assertFalse(any(call.args[0] == "install" for call in adb.call_args_list))
        adb.return_value = b"1"
        replay.install(adb, self.path, debug=False)
        adb.assert_any_call("install", "-g", self.path)
        self.assertFalse(any("run-as" in str(call) for call in adb.call_args_list))

    def test_release_preview_skips_blank_and_wrong_frames(self):
        rng = np.random.default_rng(7)
        frame = np.zeros((720, 1280, 3), np.uint8)
        frame[:, 160:700] = cv2.resize(rng.integers(0, 255, (96, 72, 3), dtype=np.uint8), (540, 720))
        screen = np.zeros((1440, 720, 3), np.uint8)
        blank = cv2.imencode(".png", screen)[1].tobytes()
        screen[144:1104] = cv2.resize(frame[:, 160:700], (720, 960))
        match = cv2.imencode(".png", screen)[1].tobytes()
        wrong = cv2.imencode(".png", 255 - screen)[1].tobytes()
        adb = mock.Mock(side_effect=[b"Status: ok", blank, wrong, match])
        with mock.patch("release_replay.cv2.VideoCapture") as capture:
            capture.return_value.read.return_value = True, frame
            _, similarity = release_replay.start_camera(adb, self.path, self.folder)
        self.assertGreater(similarity, .98)
        self.assertEqual(match, (self.folder / "first.png").read_bytes())
        capture.return_value.release.assert_called_once()

    def test_jpeg_must_be_decodable_and_published_outside_pending_storage(self):
        name = "Lumi_123456.jpg"
        jpeg = cv2.imencode(".jpg", np.full((160, 120, 3), 100, np.uint8))[1].tobytes()

        def adb(*args):
            return jpeg if args[0] == "exec-out" else row.encode()

        for row in (f"{name}, is_pending=1, relative_path=Pictures/Lumi/",
                    f"{name}, is_pending=0, relative_path=Pictures/Other/",
                    "another.jpg, is_pending=0, relative_path=Pictures/Lumi/"):
            with self.assertRaises(ValueError):
                published_photos(adb, [name], 120, self.folder)
        row = f"{name}, is_pending=0, relative_path=Pictures/Lumi/"
        photo = published_photos(adb, [name], 120, self.folder)[0]
        self.assertEqual(3.456, photo["at"])
        self.assertTrue(photo["uniform"])
        image = np.full((160, 120, 3), 100, np.uint8)
        image[35:95, 52:84] = (40, 120, 85)
        jpeg = cv2.imencode(".jpg", image)[1].tobytes()
        self.assertFalse(published_photos(adb, [name], 120, self.folder)[0]["uniform"])
        jpeg = b"not a photo"
        with self.assertRaises(ValueError):
            published_photos(adb, [name], 120, self.folder)

    def test_full_and_vertical_use_their_own_visible_crop_and_tap_positions(self):
        frame = np.random.default_rng(12).integers(0, 255, (720, 1280, 3), dtype=np.uint8)
        screen = np.zeros((1440, 720, 3), np.uint8)
        for key, top, height, left, right in (("full", 0, 1440, 250, 610), ("9:16", 80, 1280, 227, 633)):
            viewport = release_replay.VIEWPORTS[key]
            self.assertEqual(top + height * .4, viewport.y(.4))
            screen[:] = 0
            screen[top:top + height] = cv2.resize(frame[:, left:right], (720, height))
            with mock.patch("release_replay.cv2.VideoCapture") as capture:
                capture.return_value.read.return_value = True, frame
                adb = mock.Mock(side_effect=[b"Status: ok", cv2.imencode(".png", screen)[1].tobytes()])
                _, similarity = release_replay.start_camera(adb, self.path, self.folder, viewport)
                self.assertGreater(similarity, .95)
            screen[:] = 0
            screen[1185:1190, 70:100] = (255, 169, 70)
            self.assertEqual(0, measure(screen)["outlinePixels"])
            rows = slice(viewport.top, viewport.top + viewport.height)
            self.assertEqual(150, measure(screen, preview_rows=rows)["outlinePixels"])

    def test_ratio_picker_and_other_apps_cannot_confirm_the_requested_viewport(self):
        tree = ElementTree.fromstring(f"""
            <hierarchy>
              <node package="another.app" text="全屏"/>
              <node package="{replay.PACKAGE}" content-desc="9:16"/>
            </hierarchy>""")
        phone = release_replay.VIEWPORTS["9:16"]
        self.assertTrue(release_replay.selected_viewport(tree, phone))
        self.assertFalse(release_replay.selected_viewport(tree, release_replay.VIEWPORTS["full"]))
        ElementTree.SubElement(tree, "node", {"package": replay.PACKAGE, "text": "3:4"})
        self.assertFalse(release_replay.selected_viewport(tree, phone))
        self.assertFalse(release_replay.selected_viewport(tree, release_replay.DEFAULT))

    @mock.patch("release_replay.time.sleep")
    def test_choose_full_screen_from_the_new_three_four_default_and_dismiss_hint(self, _):
        def ui(*texts):
            return ("<hierarchy>" + "".join(
                f'<node package="{replay.PACKAGE}" text="{text}" bounds="[{20*i},{10+20*i}][{20*i+20},{30+20*i}]"/>'
                for i, text in enumerate(texts)) + "</hierarchy>").encode()
        screens = iter([ui("3:4", "关闭拍摄提示"), ui("3:4"), ui("3:4", "全屏", "3:4"),
                        ui("全屏", "全屏", "3:4"), ui("全屏")])
        clicks = []

        def adb(*args):
            if args[0] == "exec-out":
                return next(screens)
            if args[:3] == ("shell", "input", "tap"):
                clicks.append(tuple(args[3:]))
            return b"Status: ok"

        release_replay.prepare(adb, release_replay.VIEWPORTS["full"])
        self.assertEqual([("30", "40"), ("10", "20"), ("30", "40"), ("10", "20")], clicks)
        clicks.clear()
        screens = iter([ui("3:4", "关闭拍摄提示"), ui("3:4")])
        release_replay.prepare(adb)
        self.assertEqual([("30", "40")], clicks)

    def test_non_default_photos_must_match_the_selected_viewport(self):
        name = "Lumi_123456.jpg"
        row = f"{name}, is_pending=0, relative_path=Pictures/Lumi/".encode()
        for key, width in (("full", 640), ("9:16", 720), ("3:4", 960)):
            jpg = cv2.imencode(".jpg", np.zeros((1280, width, 3), dtype=np.uint8))[1].tobytes()
            for requested, viewport in release_replay.VIEWPORTS.items():
                adb = mock.Mock(side_effect=[row, jpg])
                if requested == key:
                    shot, = published_photos(adb, [name], 120, self.folder, viewport)
                    self.assertEqual([1280, width], shot["shape"])
                else:
                    with self.assertRaises(ValueError):
                        published_photos(adb, [name], 120, self.folder, viewport)
