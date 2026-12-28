from pathlib import Path
import tempfile
import unittest
from unittest import mock

import cv2
import numpy as np

from replay import capture_failed, collect_sample, gallery_photos, photo_timeline
from scenes import HALL, SCENES, center_pose_strokes, compare_photo, failures, measure, source
from timing import frame_number, preview_lag


def clear_exit():
    return dict(subject="人物", candidates=["人物"], photos=[], latePhotos=[], endText="未检测到主体",
                frames=[dict(at=9, elapsed=9, outlinePixels=1500, auto=True, emptyError=18),
                        dict(at=16, elapsed=16, outlinePixels=0, auto=True, emptyError=2),
                        dict(at=18, elapsed=18, outlinePixels=0, auto=True, emptyError=2)])


class ReplayTest(unittest.TestCase):
    def test_center_pose_guide_can_remain_without_blue_or_text(self):
        preview = np.full((960, 720, 3), 80, np.uint8)
        self.assertEqual(0, center_pose_strokes(preview))
        for start in range(0, 360, 18):
            cv2.ellipse(preview, (360, 258), (66, 85), 0, start, start + 10, (135, 145, 156), 3)
        result = clear_exit()
        strokes = center_pose_strokes(preview)
        self.assertGreater(strokes, 100)
        result["frames"][-1]["poseStrokes"] = strokes
        self.assertIn("离场后仍有居中摆姿线稿", failures("exit", result))
        self.assertTrue(failures("exit", dict(result, viewfinderOnly=True)))

    def test_viewfinder_mode_checks_photos_and_frame_even_without_detector_records(self):
        result = dict(clear_exit(), viewfinderOnly=True)
        del result["subject"], result["candidates"]
        self.assertFalse(failures("exit", result))
        self.assertTrue(failures("exit", dict(result, latePhotos=["late.jpg"])))
        self.assertTrue(failures("replace", result))
        self.assertTrue(failures("back", result))
        result["frames"][-1]["outlinePixels"] = 1200
        self.assertTrue(failures("exit", result))
        with self.assertRaises(ValueError):
            collect_sample(mock.Mock(), Path("."), set(), "detected")

    def test_gallery_comparison_uses_only_lumi_jpegs(self):
        adb = mock.Mock(return_value=b"Lumi_24.jpg\nLumi_24.jpg.tmp\nother.jpg\n../Lumi_9.jpg\n")
        self.assertEqual({"Lumi_24.jpg"}, gallery_photos(adb))

    def test_late_gallery_entry_is_flagged_even_with_early_submission_and_standing_photo(self):
        name = "Lumi_110040.jpg"
        scans = [dict(done=11.21, files=[]), dict(done=12.28, files=[name]), dict(done=13.27, files=[name])]
        timeline = photo_timeline({name}, 100, scans)
        self.assertEqual([dict(file=name, submitted=10.04, firstSeenBy=12.28)], timeline)
        result = dict(clear_exit(), photos=[name], latePhotos=[name], photoTimeline=timeline,
                      photoChecks=[dict(standingError=11, emptyError=58)])
        self.assertEqual(["离场观察窗口中有新照片"], failures("dark", result))

    def test_capture_errors_are_distinct_from_automatic_rejections(self):
        for warning in ("Automatic capture failed", "Portrait capture failed", "Unable to start filtered capture"):
            self.assertTrue(capture_failed("W LumiCamera: " + warning))
        self.assertFalse(capture_failed("D LumiAuto: portrait accepted=false"))

    def test_frame_counter_reads_both_high_and_low_bits_and_checks_references(self):
        image = np.zeros((720, 540, 3), dtype=np.uint8)
        image[200:220, 14:34] = 235
        for n in (0, 1, 255, 256, 331, 511):
            for i in range(9):
                y = 226 + 26 * i
                image[y:y + 20, 14:34] = 235 if n & (1 << i) else 16
            self.assertEqual(n, frame_number(image))
        for y, value in ((200, 0), (226, 120), (460, 255)):
            invalid = image.copy()
            invalid[y:y + 20, 14:34] = value
            with self.assertRaises(ValueError):
                frame_number(invalid)
        with self.assertRaises(ValueError):
            frame_number(image[:, :480])

    def test_timing_cancels_startup_offset_but_rejects_frozen_or_stale_preview(self):
        previews = [(9, 228), (9.5, 240), (9.75, 246)]
        self.assertAlmostEqual(1.5, preview_lag(previews, 10, 288))
        for frames in ([], previews[:2], [(9, 24), (9.5, 24), (9.75, 24)],
                       [(9.65, 240), (9.7, 240), (9.75, 240)]):
            with self.assertRaises(ValueError):
                preview_lag(frames, 10, 288)
        with self.assertRaises(ValueError):
            preview_lag(previews, 11, 288)

    def test_counts_only_outline_colour_inside_viewfinder(self):
        image = np.zeros((1440, 720, 3), dtype=np.uint8)
        image[:140] = (255, 169, 70)
        image[400:402, 40:340] = (255, 169, 70)
        image[70:110, 540:590] = (145, 200, 30)
        self.assertEqual({"outlinePixels": 600, "auto": True}, measure(image))
        with self.assertRaises(ValueError):
            measure(image[:, :600])

    def test_requires_real_transition_and_positive_detection(self):
        self.assertFalse(failures("exit", clear_exit()))
        for key, value in (("outlinePixels", 0), ("emptyError", 1)):
            result = clear_exit()
            result["frames"][0][key] = value
            self.assertTrue(failures("exit", result))
        result = clear_exit()
        result["frames"][-1]["emptyError"] = 22
        self.assertTrue(failures("exit", result))
        result = clear_exit()
        result["frames"][1]["elapsed"] = 17
        self.assertTrue(failures("exit", result))

    def test_new_person_requires_explicit_reselection_after_loss(self):
        result = dict(clear_exit(), reselected=True)
        result["frames"] += [dict(at=25, elapsed=25, auto=True, emptyError=18, outlinePixels=0),
                             dict(at=31, elapsed=31, auto=True, emptyError=19, outlinePixels=1700)]
        self.assertFalse(failures("replace", result))
        self.assertTrue(failures("replace", dict(result, reselected=False)))
        result["frames"][-2]["outlinePixels"] = 1300
        self.assertTrue(failures("replace", result))

    def test_two_photos_need_distinct_verified_composition_requests(self):
        first = dict(file="one.jpg", submitted=6.355, firstSeenBy=11.251)
        second = dict(file="two.jpg", submitted=30.895, firstSeenBy=33.700)
        result = dict(clear_exit(), reselected=True, reselectedSampleAt=29.187,
                      photos=["one.jpg", "two.jpg"], photoTimeline=[first, second], portraitChecks=[True, True])
        result["frames"] += [dict(at=28, elapsed=28, auto=True, emptyError=18, outlinePixels=0),
                             dict(at=31, elapsed=31, auto=True, emptyError=19, outlinePixels=1700)]
        self.assertEqual([], failures("replace", result))
        for change in (
                dict(reselected=False), dict(viewfinderOnly=True), dict(reselectedSampleAt=None),
                dict(reselectedSampleAt=28), dict(reselectedSampleAt=31),
                dict(photoTimeline=[]), dict(photoTimeline=[first, {}]),
                dict(photoTimeline=[first, dict(second, file="one.jpg")]),
                dict(photoTimeline=[first, dict(second, submitted=28.9)]),
                dict(photoTimeline=[dict(first, firstSeenBy=29.8), second]),
                dict(photoTimeline=[dict(first, submitted=30, firstSeenBy=31), second]),
                dict(portraitChecks=[]), dict(portraitChecks=[True, False]),
                dict(photos=["one.jpg", "two.jpg", "three.jpg"])):
            with self.subTest(change=change):
                self.assertTrue(failures("replace", dict(result, **change)))
        self.assertIn("离场观察窗口中有新照片", failures("replace", dict(result, latePhotos=["two.jpg"])))
        self.assertIn("快门次数异常，实际 2 张", failures("exit", result))

    def test_stale_frame_label_pose_card_or_unexpected_shutter_each_fails(self):
        result = clear_exit()
        result["frames"][-1]["outlinePixels"] = 1800
        self.assertTrue(failures("exit", result))
        for text in ("主角 · 人物", "未检测到主体 主角", "未检测到主体 换↻", ""):
            self.assertTrue(failures("exit", dict(clear_exit(), endText=text)))
        self.assertTrue(failures("exit", dict(clear_exit(), latePhotos=["late.jpg"], photos=["late.jpg"])))
        self.assertTrue(failures("exit", dict(clear_exit(), photos=["one.jpg", "two.jpg"])))

    def test_shutter_and_group_expectations_are_distinct(self):
        back = clear_exit()
        self.assertTrue(failures("back", back))
        back["photos"] = ["auto.jpg"]
        self.assertIn("缺少自动成片对照", failures("back", back))
        back["photoChecks"] = [dict(standingError=8, emptyError=50)]
        self.assertFalse(failures("back", back))
        pair = dict(clear_exit(), subject="合照")
        self.assertTrue(failures("pair", pair))
        pair["candidates"] = ["合照", "人物", "人物"]
        self.assertFalse(failures("pair", pair))
        for viewfinder_only in (False, True):
            saved = dict(pair, viewfinderOnly=viewfinder_only, photos=["one.jpg"], portraitChecks=[True])
            self.assertFalse(failures("pair", saved))
            duplicate = dict(saved, photos=["one.jpg", "two.jpg"], portraitChecks=[True, True])
            self.assertIn("快门次数异常，实际 2 张", failures("pair", duplicate))
        self.assertTrue(failures("approach", back))
        for frame in back["frames"]:
            frame["auto"] = False
        self.assertFalse(failures("approach", back))
        self.assertTrue(failures("back", back))

    def test_empty_scene_may_have_objects_but_no_person_or_shutter(self):
        result = dict(clear_exit(), subject="物体", personCount=0, candidates=["物体"])
        self.assertFalse(failures("empty", result))
        self.assertFalse(failures("empty", dict(result, subject=None, candidates=[])))
        self.assertTrue(failures("empty", dict(result, personCount=1)))
        self.assertTrue(failures("empty", dict(result, photos=["unexpected.jpg"])))

    def test_early_auto_photo_must_be_closer_to_standing_than_to_empty(self):
        standing = np.full((78, 90), 70, np.uint8)
        empty = np.full_like(standing, 200)
        def sample(value):
            image = np.full((960, 720, 3), value, np.uint8)
            return compare_photo(image, standing, empty)

        for name in ("walk-out", "back-out", "dark", "jacket"):
            result = clear_exit()
            self.assertFalse(failures(name, result))
            result["photos"] = ["early.jpg"]
            self.assertTrue(failures(name, result))
            self.assertFalse(failures(name, dict(result, photoChecks=[sample(85)])))
            self.assertTrue(failures(name, dict(result, photoChecks=[sample(190)])))
            self.assertTrue(failures(name, dict(result, photoChecks=[sample(135)])))

    def test_deliberate_manual_departure_is_saved_on_same_input_and_skips_auto_check(self):
        manual = SCENES["manual-out"]
        auto = SCENES["walk-out"]
        self.assertEqual((manual.clip, manual.start, manual.duration, manual.crop, manual.symmetry),
                         (auto.clip, auto.start, auto.duration, auto.crop, auto.symmetry))
        result = clear_exit()
        for frame in result["frames"]:
            frame["auto"] = False
        self.assertTrue(failures("manual-out", result))
        result.update(photos=["requested.jpg"], photoChecks=[dict(standingError=60, emptyError=3)])
        self.assertFalse(failures("manual-out", result))
        self.assertTrue(failures("manual-out", dict(result, portraitChecks=[True])))

    def test_storage_error_or_leftover_jpeg_is_not_safe_abstention(self):
        self.assertTrue(failures("walk-out", dict(clear_exit(), captureFailure=True)))
        self.assertTrue(failures("walk-out", dict(clear_exit(), stagedPhotos=1)))
        self.assertFalse(failures("walk-out", dict(clear_exit(), portraitChecks=[False])))
        self.assertTrue(failures("walk-out", dict(clear_exit(), portraitChecks=[True])))
        saved = dict(clear_exit(), photos=["early.jpg"], photoChecks=[dict(standingError=8, emptyError=50)])
        self.assertTrue(failures("walk-out", dict(saved, portraitChecks=[False])))
        self.assertFalse(failures("walk-out", dict(saved, portraitChecks=[False, True])))

    def test_rejects_damaged_cache_before_decoding_or_downloading(self):
        with tempfile.TemporaryDirectory() as tmp, mock.patch("scenes.subprocess.run") as run:
            path = Path(tmp) / (HALL + ".mp4")
            path.write_bytes(b"bad video")
            with self.assertRaises(ValueError):
                source(HALL, Path(tmp))
            run.assert_not_called()
            self.assertEqual(path.read_bytes(), b"bad video")
