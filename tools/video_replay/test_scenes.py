from pathlib import Path
import tempfile
import unittest
from unittest import mock

import numpy as np

from scenes import HALL, failures, measure, source


def clear_exit():
    return dict(subject="人物", candidates=["人物"], photos=[], latePhotos=[], endText="未检测到主体",
                frames=[dict(at=9, elapsed=9, outlinePixels=1500, auto=True, emptyError=18),
                        dict(at=16, elapsed=16, outlinePixels=0, auto=True, emptyError=2),
                        dict(at=18, elapsed=18, outlinePixels=0, auto=True, emptyError=2)])


class ReplayTest(unittest.TestCase):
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
