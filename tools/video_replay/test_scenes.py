from pathlib import Path
import tempfile
import unittest
from unittest import mock

import numpy as np

from replay import gallery_photos
from scenes import HALL, failures, measure, source
from timing import frame_number, preview_lag


def clear_exit():
    return dict(subject="人物", candidates=["人物"], photos=[], latePhotos=[], endText="未检测到主体",
                frames=[dict(at=9, elapsed=9, outlinePixels=1500, auto=True, emptyError=18),
                        dict(at=16, elapsed=16, outlinePixels=0, auto=True, emptyError=2),
                        dict(at=18, elapsed=18, outlinePixels=0, auto=True, emptyError=2)])


class ReplayTest(unittest.TestCase):
    def test_gallery_comparison_uses_only_lumi_jpegs(self):
        adb = mock.Mock(return_value=b"Lumi_24.jpg\nLumi_24.jpg.tmp\nother.jpg\n../Lumi_9.jpg\n")
        self.assertEqual({"Lumi_24.jpg"}, gallery_photos(adb))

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
        self.assertFalse(failures("back", back))
        pair = dict(clear_exit(), subject="合照")
        self.assertTrue(failures("pair", pair))
        pair["candidates"] = ["合照", "人物", "人物"]
        self.assertFalse(failures("pair", pair))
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

    def test_rejects_damaged_cache_before_decoding_or_downloading(self):
        with tempfile.TemporaryDirectory() as tmp, mock.patch("scenes.subprocess.run") as run:
            path = Path(tmp) / (HALL + ".mp4")
            path.write_bytes(b"bad video")
            with self.assertRaises(ValueError):
                source(HALL, Path(tmp))
            run.assert_not_called()
            self.assertEqual(path.read_bytes(), b"bad video")
