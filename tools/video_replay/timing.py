"""Compare preview and saved video frame numbers around a scripted Lumi shutter tap."""

import argparse
from datetime import datetime
import json
from pathlib import Path
import statistics
import subprocess
import tempfile
import time

import cv2
import numpy as np

from replay import BUILD, GALLERY, PACKAGE, build, emulator, gallery_photos, install, start_camera
from scenes import SCENES, measure, prepare, sha256


def numbered_video(folder: Path):
    source, movie = folder / "source.mp4", folder / "counter.mp4"
    prepare(SCENES["jacket"], BUILD / "sources", source)
    # White reference, 9 low-bit-first digits, black reference. Keep clear of Lumi's overlays.
    filters = ["drawbox=x=174:y=200:w=20:h=285:color=black:t=fill",
               "drawbox=x=174:y=200:w=20:h=20:color=white:t=fill"]
    for i in range(9):
        filters.append(f"drawbox=x=174:y={226 + 26 * i}:w=20:h=20:color=white:t=fill:"
                       f"enable='mod(floor(n/{2 ** i}),2)'")
    subprocess.run(["ffmpeg", "-nostdin", "-v", "error", "-i", source, "-vf", ",".join(filters),
                    "-an", "-c:v", "libx264", "-preset", "ultrafast", "-crf", "17", "-pix_fmt",
                    "yuv420p", "-y", movie], check=True, timeout=120)
    return movie


def frame_number(image):
    if image is None or image.shape[1] * 4 != image.shape[0] * 3:
        raise ValueError("帧号读取需要 3:4 画面")
    gray = cv2.resize(cv2.cvtColor(image, cv2.COLOR_BGR2GRAY), (540, 720))
    values = [np.median(gray[y:y + 10, 19:29]) for y in range(205, 466, 26)]
    if values[0] < 170 or values[-1] > 85 or any(85 < v < 170 for v in values):
        raise ValueError("视频帧号不清晰，请核对模拟器裁切")
    return sum(1 << i for i, value in enumerate(values[1:-1]) if value >= 170)


def preview_lag(previews, press, saved):
    # Estimate video time at touch dispatch from nearby preview frames instead of camera startup.
    offsets = [frame / 24 - t for t, frame in previews]
    if (len(offsets) != 3 or max(offsets) - min(offsets) > .15
            or not previews[0][1] < previews[1][1] < previews[2][1]
            or not 0 < press - previews[-1][0] < .5):
        raise ValueError("预览时序不稳定，无法估计点按时的画面")
    return saved / 24 - press - statistics.median(offsets)


def trial(adb, folder, target):
    folder.mkdir()
    adb("shell", "am", "force-stop", PACKAGE)
    previous = gallery_photos(adb)
    start = start_camera(adb)

    def at(t):
        time.sleep(max(0, start + t - time.monotonic()))

    at(5)
    adb("shell", "input", "tap", "585", "1260")
    previews = []
    for delay in (1.2, .65, .25):
        at(target - delay)
        t = time.monotonic() - start
        image = adb("exec-out", "screencap", "-p")
        (folder / f"preview-{len(previews)}.png").write_bytes(image)
        view = cv2.imdecode(np.frombuffer(image, dtype=np.uint8), cv2.IMREAD_COLOR)
        if measure(view)["auto"]:
            raise ValueError("计时实验要求关闭自动快门")
        previews.append((t, frame_number(view[144:1104])))
    at(target)
    press = time.monotonic() - start
    adb("shell", "input", "tap", "360", "1260")
    release = time.monotonic() - start
    at(target + 3.5)
    saved = gallery_photos(adb) - previous
    if len(saved) != 1 or press - target > .5 or release - press > .2:
        raise ValueError("本轮未得到唯一成片，或点按命令延迟过大")
    path = folder / next(iter(saved))
    path.write_bytes(adb("exec-out", "cat", GALLERY + "/" + path.name))
    frame = frame_number(cv2.imread(str(path)))
    return dict(press=press, release=release, previews=previews, photo=path.name, pictureFrame=frame,
                lagFromPreview=round(preview_lag(previews, press, frame), 3))


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--apk", type=Path, help="可信的本地离线调试包，默认重新构建")
    args = parser.parse_args()
    apk = args.apk.resolve() if args.apk else build()
    output = BUILD / "results" / datetime.now().strftime("timing-%Y%m%d-%H%M%S-%f")
    output.mkdir(parents=True)
    print(f"计时证据 {output}", flush=True)
    with tempfile.TemporaryDirectory(dir=BUILD) as temp:
        folder = Path(temp)
        video = numbered_video(folder)
        report = dict(apkSha256=sha256(apk), videoSha256=sha256(video), shots=[])
        with emulator(folder, video, output / "emulator.log", 5584) as adb:
            install(adb, apk)
            for i, t in enumerate((12, 10.5, 12.4)):
                result = trial(adb, output / str(i), t)
                report["shots"].append(result)
                (output / "report.json").write_text(json.dumps(report, indent=2))
                print(f"第 {i + 1} 次　成片第 {result['pictureFrame']} 帧　"
                      f"相对预览 {result['lagFromPreview']:+.2f} 秒", flush=True)


if __name__ == "__main__":
    main()
