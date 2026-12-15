from pathlib import Path
import tempfile
import unittest
from unittest import mock

import cv2
import numpy as np

from photoshoot import capture_checks, failures, published_photos, read_case, timeline
import release_replay
import replay
from scenes import sha256


class PhotoshootTest(unittest.TestCase):
    def setUp(self):
        temp = tempfile.TemporaryDirectory()
        self.addCleanup(temp.cleanup)
        self.folder = Path(temp.name)
        self.path = self.folder / "model.mp4"
        self.path.write_bytes(b"clip")
        self.entry = dict(seconds=8, videoSha256=sha256(self.path), point=[.3, .4], again=[9, .5, .6])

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

    def test_no_auto_shot_is_an_observation_not_a_test_failure(self):
        scene = dict(mode="smart", auto=True, photos=[], sampleCount=1, fail=False, staged=0)
        self.assertEqual([], failures(scene))
        for changes in [dict(auto=False), dict(sampleCount=0), dict(fail=True), dict(staged=1),
                        dict(photos=[{}, {}]), dict(auto=False, mode="manual")]:
            self.assertTrue(failures(dict(scene, **changes)))
        self.assertEqual([], failures(dict(scene, auto=False, mode="manual", photos=[{}])))

    def test_slow_screen_capture_or_missed_slot_requires_a_repeat(self):
        scene = dict(mode="smart", auto=True, photos=[], sampleCount=1, fail=False, staged=0)

        def check(start, done):
            return failures(dict(scene, screens=[dict(scheduled=6.6, at=start, done=done)]))

        self.assertEqual([], check(6.61, 7.02))
        self.assertTrue(check(6.61, 14.32))
        self.assertTrue(check(14.32, 14.5))
        self.assertEqual([], failures(dict(scene, screens=[dict(at=6.6, done=7.0)])))
        self.assertEqual([], check(7.3, 7.5))  # a deliberate long press can straddle a slot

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
