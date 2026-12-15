"""Drive Lumi 0.3 release builds in the disposable offline replay emulator."""

import re
import time
from xml.etree import ElementTree

import cv2
import numpy as np

import replay


def _launch(adb):
    status = adb("shell", "am", "start", "-W", "-n", replay.PACKAGE + "/.ui.MainActivity")
    if b"Status: ok" not in status:
        raise RuntimeError("未能启动 Lumi 正式包")


def prepare(adb):
    """Use the visible controls on this fresh AVD. No run-as or debug preferences."""
    _launch(adb)
    for _ in range(12):
        time.sleep(.8)
        adb("shell", "uiautomator", "dump", "/sdcard/setup.xml")
        tree = ElementTree.fromstring(adb("exec-out", "cat", "/sdcard/setup.xml"))
        labels = {}
        for node in tree.iter("node"):
            if node.get("package") != replay.PACKAGE:
                continue
            name = node.get("text") or node.get("content-desc")
            if not name:
                continue
            x, y, right, bottom = map(int, re.findall(r"\d+", node.get("bounds")))
            labels.setdefault(name, []).append(((x + right) // 2, (y + bottom) // 2))
        if "3:4" in labels and "全屏" not in labels:
            adb("shell", "am", "force-stop", replay.PACKAGE)
            return
        target = next((t for t in ("同意并开始拍摄", "稍后再说", "跳过", "3:4", "全屏") if t in labels), None)
        if target:
            x, y = min(labels[target], key=lambda p: p[1])
            adb("shell", "input", "tap", str(x), str(y))
    raise RuntimeError("未能在临时设备上进入 3:4 取景器")


def _texture(frame):
    # Avoid the status bar, composition controls and video borders.
    gray = cv2.cvtColor(frame, cv2.COLOR_BGR2GRAY)
    pixels = cv2.resize(gray, (72, 96), interpolation=cv2.INTER_AREA)[18:75, 4:-4].astype("float32")
    return (pixels - pixels.mean()) / max(pixels.std(), .05)


def start_camera(adb, path, folder):
    """The release has no LumiZoom logs. Align to the first matching preview."""
    cap = cv2.VideoCapture(str(path))
    try:
        valid, frame = cap.read()
        if not valid or frame.shape[:2] != (720, 1280):
            raise ValueError("请使用 1280×720 的回放输入")
        expected = _texture(frame[:, 160:700])
    finally:
        cap.release()
    _launch(adb)
    deadline = time.monotonic() + 10
    while time.monotonic() < deadline:
        start = time.monotonic()
        data = adb("exec-out", "screencap", "-p")
        screen = cv2.imdecode(np.frombuffer(data, np.uint8), cv2.IMREAD_COLOR)
        if screen is None or screen.shape[:2] != (1440, 720):
            raise ValueError("取景器尺寸不符")
        similarity = float(np.mean(_texture(screen[144:1104]) * expected))
        if similarity > .8:
            (folder / "first.png").write_bytes(data)
            return start, round(similarity, 3)
        time.sleep(.04)
    raise ValueError("未对齐实拍首帧，请核对输入位置和 3:4 画幅")


def vision_warnings(logs):
    markers = ("MediaPipe ObjectDetector unavailable", "MediaPipe PoseLandmarker unavailable",
               "Subject segmenter unavailable", "Subject segmentation failed", "no caller found on the stack",
               "Face detector initialization failed", "Object detector initialization failed")
    return [message for message in markers if message in logs]
