"""Fixed inputs and checks for the 720 × 1440, 3:4 emulator viewfinder."""

from dataclasses import dataclass
from pathlib import Path
import hashlib
import subprocess
import tempfile

import cv2
import numpy as np


REVISION = "57978890822836f2b4743852f04f62fc511757e4"
CLIPS = {
    "face-demographics-walking-and-pause": "d88ab9aa03634f66f8815db3dc940e1cdd80b098440effb20882e814fd206bf5",
    "head-pose-face-detection-female": "e9290821ac0e0a186e8f5cae5e3b56e8062921642d46a5f65f1ca5b311811fc5",
    "head-pose-face-detection-female-and-male": "650166430c4bf9ddc470ac17a86d1fcbd6d76c64e60ed73675fdc6b3e3d3af38",
    "one-by-one-person-detection": "a5964aa259099a482a8b360ffc2c57b5a30f84d5919236a4dad01f8e929ac07c",
    "person-bicycle-car-detection": "452b11b7e0efbd019f1d9570d0c790e90416ad4ad29eec6003872d08443140ef",
}


@dataclass(frozen=True)
class Scene:
    clip: str
    start: float
    duration: float
    crop: str = "crop=324:432,scale=540:720"
    trigger: float = 5
    label: str = "人物"
    leaves: bool = False
    symmetry: bool = False
    manual: bool = False


HALL = "face-demographics-walking-and-pause"
TABLE = "one-by-one-person-detection"
TABLE_CROP = "crop=324:432:288:0,scale=540:720"
MARGIN_CROP = "crop=324:432:236:0,scale=540:720"
WALK_CROP = "crop=324:432:326:0,scale=540:720"
QUICK_EXIT = ("walk-out", "back-out", "manual-out")
STANDING_REFERENCE = (*QUICK_EXIT, "back", "jacket", "dark")
RESELECT_AT = 29
SCENES = {
    "exit": Scene(HALL, 7, 17, leaves=True),
    "side": Scene(HALL, 7, 17, "crop=324:432:262:0,scale=540:720", trigger=4.5, leaves=True),
    "back": Scene(TABLE, 5, 16, TABLE_CROP, leaves=True, symmetry=True),
    "turn": Scene("head-pose-face-detection-female", 0, 15, trigger=4.5),
    "pair": Scene("head-pose-face-detection-female-and-male", 9, 13,
                  "crop=628:432,scale=540:372,pad=540:720:0:174:color=gray", trigger=4.5, label="合照"),
    "approach": Scene(HALL, 0, 16, trigger=6.75, manual=True),
    "empty": Scene("person-bicycle-car-detection", 5, 6, trigger=4.5, label="物体"),
    "replace": Scene(HALL, 7, 33, leaves=True),
    "edge": Scene(HALL, 30, 17, leaves=True),
    "dress": Scene(HALL, 74, 16, leaves=True),
    "dark": Scene(TABLE, 30, 16, TABLE_CROP, leaves=True),
    "jacket": Scene(TABLE, 55, 16, TABLE_CROP, leaves=True),
    "coat": Scene(TABLE, 104, 16, TABLE_CROP, leaves=True),
    "right": Scene(TABLE, 55, 16, MARGIN_CROP, leaves=True),
    "left": Scene(TABLE, 55, 16, MARGIN_CROP + ",hflip", leaves=True),
    "walk-out": Scene(TABLE, 60.9, 10, WALK_CROP, leaves=True, symmetry=True),
    "back-out": Scene(TABLE, 10.85, 10, TABLE_CROP, leaves=True, symmetry=True),
    "manual-out": Scene(TABLE, 60.9, 10, WALK_CROP, leaves=True, symmetry=True, manual=True),
}


def sha256(path: Path) -> str:
    with path.open("rb") as stream:
        return hashlib.file_digest(stream, "sha256").hexdigest()


def source(clip: str, cache: Path) -> Path:
    digest = CLIPS[clip]
    path = cache / f"{clip}.mp4"
    if not path.exists():
        url = f"https://raw.githubusercontent.com/intel-iot-devkit/sample-videos/{REVISION}/{path.name}"
        cache.mkdir(parents=True, exist_ok=True)
        with tempfile.NamedTemporaryFile(dir=cache, delete=False) as temp:
            staging = Path(temp.name)
        try:
            subprocess.run(["curl", "--fail", "--silent", "--show-error", "--retry", "2", "--max-time", "120",
                            "--max-filesize", "30000000", "-o", staging, url], check=True)
            if sha256(staging) != digest:
                raise ValueError(f"下载的样片校验失败 {clip}")
            staging.replace(path)
        finally:
            staging.unlink(missing_ok=True)
    if sha256(path) != digest:
        raise ValueError(f"缓存样片与固定版本不符 {path}")
    return path


def prepare(scene: Scene, cache: Path, video: Path) -> None:
    # The API 36 video camera reads the 3:4 viewport around x=430 in a 1280-wide frame.
    # Hold only the end frame so the next actor cannot enter during the UI dump.
    filters = (f"trim=duration={scene.duration},setpts=PTS-STARTPTS,{scene.crop},"
               "setsar=1,pad=1280:720:160:0,fps=24,tpad=stop_mode=clone:stop_duration=20")
    subprocess.run(["ffmpeg", "-nostdin", "-v", "error", "-ss", str(scene.start),
                    "-i", source(scene.clip, cache), "-an", "-vf", filters, "-c:v", "libx264",
                    "-preset", "ultrafast", "-crf", "17", "-pix_fmt", "yuv420p", "-y", video],
                   check=True, timeout=120)


def middle(image):
    gray = cv2.cvtColor(image, cv2.COLOR_BGR2GRAY)
    # Exclude the OS bars, guidance banner, pose card and most of the frame border.
    return cv2.resize(gray, (108, 144), interpolation=cv2.INTER_AREA)[26:104, 9:99]


def reference_at(video: Path, seconds: float):
    stream = cv2.VideoCapture(str(video))
    try:
        stream.set(cv2.CAP_PROP_POS_MSEC, seconds * 1000)
        ok, image = stream.read()
        if not ok:
            raise ValueError("无法读取视频参照帧")
        return middle(image[:, 160:700])
    finally:
        stream.release()


def compare_photo(image, standing, empty) -> dict:
    photo = middle(image)
    return {"standingError": round(float(np.mean(cv2.absdiff(photo, standing))), 2),
            "emptyError": round(float(np.mean(cv2.absdiff(photo, empty))), 2)}


def center_pose_strokes(preview) -> int:
    # The original CENTER_PORTRAIT guide is a pale dashed oval, absent from the UI text.
    # Count points brighter than both neighbours, not the absolute brightness of the wall.
    gray = cv2.cvtColor(preview, cv2.COLOR_BGR2GRAY)
    angle = np.deg2rad(np.arange(360))
    radius = 720 * .105
    rx, ry = radius * 1.75 / 2, radius * 2.25 / 2

    def sample(distance):
        x = (360 + (rx + distance) * np.cos(angle)).astype(int)
        y = (960 * .18 + ry + (ry + distance) * np.sin(angle)).astype(int)
        return gray[y, x].astype(np.int16)

    return int(np.count_nonzero(sample(0) - np.maximum(sample(-5), sample(5)) > 16))


def outline_box(blue):
    """Approximate the visible outline in viewport coordinates, ignoring isolated blue pixels."""
    if cv2.countNonZero(blue) < 100:
        return None
    _, labels, stats, _ = cv2.connectedComponentsWithStats(blue)
    # A dash is roughly 12 by 4 pixels on the replay AVD. Camera noise is usually disconnected.
    keep = stats[:, cv2.CC_STAT_AREA] >= 8
    keep[0] = False
    y, x = np.nonzero(keep[labels])
    if len(x) < 100:
        return None
    h, w = blue.shape
    left, right = np.percentile(x, (1, 99)) / w
    top, bottom = np.percentile(y, (1, 99)) / h
    if right - left < 8 / w or bottom - top < 8 / h:
        return None
    return [round(float(v), 5) for v in (left, top, right, bottom)]


def measure(image, reference=None, *, preview_rows=slice(144, 1104), locate=False) -> dict:
    if image is None or image.shape[:2] != (1440, 720):
        raise ValueError("回放需要 720 × 1440 的模拟器截图")
    preview = image[preview_rows]
    # MainActivity draws the outline with 0xFF46A9FF. Screenshots are lossless BGR.
    blue = cv2.inRange(preview, (252, 166, 67), (255, 172, 73))
    green = cv2.inRange(image[60:127, 530:600], (100, 134, 0), (194, 255, 75))
    result = {"outlinePixels": cv2.countNonZero(blue), "auto": cv2.countNonZero(green) > 150}
    if locate:
        result["outlineBox"] = outline_box(blue)
    if reference is not None:
        result["emptyError"] = round(float(np.mean(cv2.absdiff(middle(preview), reference))), 2)
        result["poseStrokes"] = center_pose_strokes(preview)
    return result


def separate_portrait_requests(result: dict) -> bool:
    """Only the replace clip has two requests. Require evidence on both sides of the gap."""
    sample = result.get("reselectedSampleAt")
    timeline = result.get("photoTimeline", [])
    if (result.get("viewfinderOnly") or result.get("reselected") is not True or
            not isinstance(sample, (int, float)) or not timeline or len(timeline) != 2 or result.get("latePhotos") or
            sum(result.get("portraitChecks", [])) != 2):
        return False
    if any(not item.get("file") or not all(isinstance(item.get(key), (int, float))
                                          for key in ("submitted", "firstSeenBy")) for item in timeline):
        return False
    first, second = timeline
    # All times are relative to camera startup. The sample is written on the
    # device after the second selection. Publication alone may be delayed.
    return (first["file"] != second["file"] and
            {first["file"], second["file"]} == set(result["photos"]) and
            SCENES["replace"].trigger <= first["submitted"] <= first["firstSeenBy"] < 12 and
            RESELECT_AT <= sample < second["submitted"] <= second["firstSeenBy"])


def failures(name: str, result: dict) -> list[str]:
    scene = SCENES[name]
    has_sample = not result.get("viewfinderOnly", False)
    errors = []
    frames = result["frames"]
    if not frames or sum(f["auto"] == (not scene.manual) for f in frames) <= len(frames) / 2:
        errors.append("快门模式未生效")
    if any(f["elapsed"] - f["at"] > 0.5 for f in frames):
        errors.append("截图晚于预约时间超过 0.5 秒，需重新回放")
    if has_sample and name != "empty" and result["subject"] != scene.label:
        errors.append(f"主体预期为{scene.label}，实测为{result['subject']}")
    if has_sample and name == "pair" and result["candidates"].count("人物") < 2:
        errors.append("未同时识别两位合照成员")
    if has_sample and name == "empty" and (result["personCount"] or result["subject"] in ("人物", "合照")):
        errors.append("空停车场误检人物")
    visible = [f for f in frames if f["at"] <= 11 and f["outlinePixels"] >= 100]
    if name != "empty":
        if not visible:
            errors.append("人物在场时没有可见蓝框")
        if name == "turn" and not any(8 <= f["at"] <= 11 for f in visible):
            errors.append("转头时人物框消失")
    if scene.leaves:
        late = [f for f in frames if 16 <= f["at"] <= 18]
        if len(late) < 2 or any(f["emptyError"] > 8 for f in late) or not any(
                f["emptyError"] > 12 for f in visible):
            errors.append("无法确认画面从有人变为空景，请检查视频时序和裁切")
        if any(f["outlinePixels"] >= 100 for f in late):
            errors.append("离场后仍有蓝框")
        if any(f.get("poseStrokes", 0) >= 100 for f in late):
            errors.append("离场后仍有居中摆姿线稿")
        if "未检测到主体" not in result["endText"] or any(
                cue in result["endText"] for cue in ("主角", "换↻")):
            errors.append("离场后未提示丢失或仍有旧的主体提示")
        if result["latePhotos"]:
            errors.append("离场观察窗口中有新照片")
    if name == "replace":
        newcomer = [f for f in frames if 24 <= f["at"] <= 28]
        if not newcomer or not any(f["emptyError"] > 12 for f in newcomer):
            errors.append("未确认新人入场")
        if any(f["outlinePixels"] >= 100 for f in newcomer):
            errors.append("旧人物框自动转移到新人")
        if (has_sample and not result["reselected"]) or not any(
                f["at"] >= 30 and f["outlinePixels"] >= 100 for f in frames):
            errors.append("主动重新构图后未锁定新人")
    shots = len(result["photos"])
    repeated = shots > 1 and not (name == "replace" and shots == 2 and separate_portrait_requests(result))
    if repeated or ((scene.manual or name == "back") and shots != 1) or (name == "empty" and shots):
        errors.append(f"快门次数异常，实际 {shots} 张")
    if name in STANDING_REFERENCE and shots and not scene.manual and not result.get("photoChecks"):
        errors.append("缺少自动成片对照")
    if not scene.manual and any(check["standingError"] >= check["emptyError"]
                                for check in result.get("photoChecks", [])):
        errors.append("自动成片更接近离场空景")
    if result.get("captureFailure") or result.get("stagedPhotos"):
        errors.append("快门保存失败或遗留临时照片")
    checks = result.get("portraitChecks", [])
    if scene.manual and checks:
        errors.append("手动快门误入自动人像检查")
    if checks and sum(checks) != shots:
        errors.append("自动人像检查与相册发布张数不符")
    return errors
