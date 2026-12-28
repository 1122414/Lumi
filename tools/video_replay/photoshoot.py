"""Replay local, calibrated portrait clips through Lumi and keep each full camera session."""

import argparse
from concurrent.futures import ThreadPoolExecutor
from contextlib import contextmanager
from datetime import datetime
import json
import math
from pathlib import Path
import re
import shutil
import struct
import subprocess
import tempfile
import time
from xml.etree import ElementTree

import cv2
import numpy as np

import replay
import release_replay
from scenes import measure, sha256


LEAD = 4
MODES = ("smart", "select", "manual", "manualselect", "refocus", "retarget")


def read_case(folder, name, entry):
    """Only local, hash-checked camera inputs; no URLs, paths or shell fragments from the manifest."""
    key, _, mode = name.partition("+")
    mode = mode or "smart"
    if not re.fullmatch(r"[A-Za-z0-9][A-Za-z0-9_-]{0,63}", key) or mode not in MODES:
        raise ValueError(f"无效场景或操作 {name}")
    path = folder / f"{key}.mp4"
    if path.is_symlink() or sha256(path) != entry["videoSha256"]:
        raise ValueError(f"输入视频校验失败 {name}")
    seconds = float(entry["seconds"])
    if not 5 <= seconds <= 120:
        raise ValueError(f"片长须在 5 到 120 秒内 {name}")
    if mode in ("refocus", "retarget"):
        at, x, y = entry["again"]
        if not 7.5 <= at <= LEAD + seconds - 1:
            raise ValueError(f"重选时刻超出画面范围 {name}")
    elif mode.endswith("select"):
        x, y = entry["point"]
    else:
        x, y = .5, .5
    if not (0 < x < 1 and 0 < y < 1):
        raise ValueError(f"选人坐标须落在取景器内 {name}")
    if "expectPerson" in entry and not isinstance(entry["expectPerson"], bool):
        raise ValueError(f"主体类型 expectPerson 必须为布尔值 {name}")
    seen = set()
    for mark in entry.get("lockChecks", []):
        at, box = mark["at"], mark["box"]
        if at in seen or at not in timeline(LEAD + seconds):
            raise ValueError(f"跟踪标注须使用唯一的截图预约时刻 {name} {at}")
        seen.add(at)
        if box is not None:
            l, t, r, b = box
            if not (0 <= l < r <= 1 and 0 <= t < b <= 1):
                raise ValueError(f"主体框须位于可见取景器内 {name} {at}")
    return path, key, mode, LEAD + seconds


def timeline(end):
    return [5.7, 6.6] + [i / 2 for i in range(16, int((end - .15) * 2), 3)] + [
        round(end + .5, 3), round(end + 2.35, 3),
    ]


def check_locks(screens, marks):
    """Compare the visible UI with independently annotated bounds, not detector outputs."""
    by_time = {s["scheduled"]: s for s in screens}
    results = []
    for mark in marks:
        at, target = mark["at"], mark["box"]
        frame = by_time.get(at)
        if frame is None or "outlineBox" not in frame:
            raise ValueError(f"缺少跟踪标注对应的截图或位置 {at}")
        box = frame["outlineBox"]
        result = dict(at=at, target=target, outline=box)
        if target is None:
            # A clipped edge may not span enough of the screen to form a box.
            result["state"] = "residual" if frame["outlinePixels"] >= 100 else "clear"
        elif box is None:
            result["state"] = "missing"
        else:
            l, t, r, b = target
            x, y, u, v = box
            intersection = max(0, min(r, u) - max(l, x)) * max(0, min(b, v) - max(t, y))
            iou = intersection / ((r - l) * (b - t) + (u - x) * (v - y) - intersection)
            inside = l <= (x + u) / 2 <= r and t <= (y + v) / 2 <= b
            result.update(iou=round(iou, 4), state="onTarget" if inside and iou >= .35 else "offTarget")
        results.append(result)
    return results


def outline_continuity(events, clock, marks):
    """Measure app visibility only. Independent screenshots still judge identity and bounds."""
    ticks = sorted(marks, key=lambda t: t["at"])
    positive = [i for i, t in enumerate(ticks) if t["box"] is not None]
    if len(positive) < 2 or positive[-1] - positive[0] + 1 != len(positive):
        return None
    start, stop = [round(ticks[i]["at"] * 1000) for i in (positive[0], positive[-1])]
    edges = []
    for line in events:
        match = re.search(r"\bLumiGuidance\s*:\s*visible=(true|false) seq=(\d+)\b(?: reason=(\w{1,32})\b)?", line)
        if not match:
            continue
        at = round((float(line.split()[0]) - clock) * 1000)
        visible = match[1] == "true"
        if int(match[2]) != len(edges) + 1 or (edges and (edges[-1][0] > at or edges[-1][1] == visible)):
            return None
        edges.append((at, visible, match[3]))
    if not edges or edges[0][0] > start:
        return None
    gaps = []
    reasons = []
    first_visible = next((at for at, state, _ in edges if state), None)
    visible = False
    reason = None
    previous = start
    for at, state, trigger in edges:
        if at <= start:
            visible, reason = state, trigger
            continue
        if at >= stop:
            break
        if not visible and at > previous:
            gaps.append([previous, at])
            reasons.append(reason)
        previous, visible, reason = at, state, trigger
    if not visible:
        gaps.append([previous, stop])
        reasons.append(reason)
    durations = [b - a for a, b in gaps]
    return dict(windowMs=stop - start, visibleMs=stop - start - sum(durations),
                longestGapMs=max(durations, default=0), gapsMs=gaps,
                firstVisibleMs=first_visible, gapStartReasons=reasons)


def manual_previews(times, snapshot, press):
    # A slow first PNG must not postpone the second request or the shutter.
    with ThreadPoolExecutor(max_workers=2) as workers:
        pending = [workers.submit(snapshot, at) for at in times]
        press()
        return [shot.result() for shot in pending]


@contextmanager
def recording(port, adb, end, folder):
    remote = "/sdcard/lumi-shoot.mp4"
    cmd = [replay.SDK / "platform-tools/adb", "-s", f"emulator-{port}", "shell", "screenrecord",
           "--time-limit", str(math.ceil(end + 5)), "--bit-rate", "3500000", "--size", "720x1440", remote]
    with subprocess.Popen(cmd, stdout=subprocess.PIPE, stderr=subprocess.PIPE) as proc:
        try:
            yield
            out, err = proc.communicate(timeout=15)
            if proc.returncode:
                raise RuntimeError((out + err).decode(errors="replace")[:300])
            video = folder / "screen.mp4"
            video.write_bytes(adb("exec-out", "cat", remote))
            cap = cv2.VideoCapture(str(video))
            try:
                duration = cap.get(cv2.CAP_PROP_FRAME_COUNT) / max(.01, cap.get(cv2.CAP_PROP_FPS))
                if not cap.read()[0] or duration < end:
                    raise ValueError(f"录屏不完整 {video}")
            finally:
                cap.release()
        finally:
            if proc.poll() is None:
                proc.kill()


def published_photos(adb, names, clock, folder, viewport=release_replay.DEFAULT):
    if not names:
        return []
    rows = adb("shell", "content", "query", "--uri", "content://media/external/images/media",
               "--projection", "_display_name:is_pending:relative_path").decode().splitlines()
    photos = []
    for name in sorted(names):
        path = folder / name
        path.write_bytes(adb("exec-out", "cat", replay.GALLERY + "/" + name))
        image = cv2.imread(str(path))
        if image is None or image.shape[1] * viewport.height != image.shape[0] * 720:
            raise ValueError(f"无效的 {viewport.label} 成片 {name}")
        if not any(name in row and "is_pending=0" in row and "Pictures/Lumi" in row for row in rows):
            raise ValueError(f"相册没有已发布的成片 {name}")
        # Filename time is submission, not the exposure time of the saved image.
        photos.append(dict(file=name, at=round(int(name[5:-4]) / 1000 - clock, 3),
                           shape=list(image.shape[:2]), sha256=sha256(path),
                           uniform=bool(np.all(image == image[0, 0]))))
    return photos


def capture_checks(logs):
    return {
        "checks": [v == "true" for v in re.findall(r"portrait accepted=(true|false)\b", logs)],
        "colorChecks": [v == "true" for v in re.findall(r"(?:color variation|object accepted)=(true|false)\b", logs)],
    }


def log_failures(logs, vision_warnings=()):
    cloud = other = False
    for line in logs.splitlines():
        if "failed" not in line.lower():
            continue
        if re.search(r"\bLumiCamera\s*:\s*Cloud composition request failed\s*$", line):
            cloud = True
        elif not any(w in line for w in vision_warnings):
            other = True
    return dict(cloudRequestFailed=cloud, fail=other)


def save_preview(adb, path, *, host_png=False):
    if not host_png:
        png = adb("exec-out", "screencap", "-p")
        image = cv2.imdecode(np.frombuffer(png, dtype=np.uint8), cv2.IMREAD_COLOR) if png else None
        if image is None:
            raise ValueError("模拟器截图无法解码")
        path.write_bytes(png)
        return image

    # API 36 screencap writes width, height, pixel format, color space, then packed rows.
    # Restrict this path to the replay AVD's RGBA_8888 sRGB buffer. A retry would sample a later pose.
    raw = adb("exec-out", "screencap")
    if len(raw) != 16 + 720 * 1440 * 4 or struct.unpack_from("<4I", raw) != (720, 1440, 1, 1):
        raise ValueError("模拟器原始截图格式或长度不符，请移除 --host-png 并另开目录复测")
    pixels = np.frombuffer(raw, dtype=np.uint8, offset=16).reshape(1440, 720, 4)
    image = cv2.cvtColor(pixels, cv2.COLOR_RGBA2BGR)
    if not cv2.imwrite(str(path), image, [cv2.IMWRITE_PNG_COMPRESSION, 1]):
        raise OSError("无法写入取景截图")
    return image


def play(adb, port, movie, folder, case, entry, *, release=False, viewport=release_replay.DEFAULT,
         host_png=False):
    path, key, mode, end = case
    folder.mkdir()
    adb("shell", "am", "force-stop", replay.PACKAGE)
    # Always copy to a separate inode, also for consecutive controls on the same clip.
    incoming = movie.with_name("next.mp4")
    shutil.copyfile(path, incoming)
    incoming.replace(movie)
    if sha256(movie) != entry["videoSha256"]:
        raise ValueError(f"输入视频在准备期间发生变化 {key}")

    def samples():
        if release:
            return set()
        names = adb("shell", *replay.RUN_AS, "ls", "-1", replay.SAMPLES).decode().splitlines()
        return {n for n in names if re.fullmatch(r"[\w-]+_auto_[\w-]+\.json", n)}

    before, gallery = samples(), replay.gallery_photos(adb)
    actions, screens = [], []
    manual = mode.startswith("manual")

    def stamp():
        return round(time.monotonic() - start, 3)

    def wait(at):
        time.sleep(max(0, start + at - time.monotonic()))

    def action(at, event, x, y, hold=False):
        wait(at)
        x, y = str(round(x)), str(round(y))
        begin = stamp()
        if hold:
            adb("shell", "input", "swipe", x, y, x, y, "680")
        else:
            adb("shell", "input", "tap", x, y)
        actions.append(dict(event=event, scheduled=at, at=begin, done=stamp(), x=int(x), y=int(y)))

    def snapshot(at):
        wait(at)
        begin = stamp()
        file = f"{at:05.2f}.png"
        image = save_preview(adb, folder / file, host_png=host_png)
        rows = slice(viewport.top, viewport.top + viewport.height)
        return dict(file=file, scheduled=at, at=begin, done=stamp(), **measure(image, preview_rows=rows, locate=True))

    def manual_shutter():
        wait(6.5)
        if replay.gallery_photos(adb) != gallery:
            raise ValueError("手动点按前已有新照片")
        action(7, "manual", 360, 1260)

    with recording(port, adb, end + (2 if release else 0), folder):
        if release:
            start, similarity = release_replay.start_camera(adb, movie, folder, viewport)
        else:
            start = replay.start_camera(adb)
        pid = replay.camera_pid(adb)
        clock = int(adb("shell", "date", "+%s%3N").strip()) / 1000 - stamp()
        if not manual:
            action(2, "menu", 565, 94)
            # Leave time for the menu to open without delaying subject selection.
            action(3.35, "auto", 205, 484)
        if mode.endswith("select"):
            x, y = entry["point"]
            action(4.35, "select", 720 * x, viewport.y(y), True)
        else:
            action(4.85, "compose", 585, 1260)
        second = entry["again"] if mode in ("retarget", "refocus") else None
        initial = None
        times = timeline(end)
        if manual:
            screens.extend(manual_previews(times[:2], snapshot, manual_shutter))
            times = times[2:]
        for at in times:
            if second and second[0] <= at:
                initial = samples()
                when, x, y = second
                action(when, mode, 720 * x, viewport.y(y), mode == "retarget")
                second = None
            screens.append(snapshot(at))
        after = samples()
        first = initial if initial is not None else after
        sample = None
        for names, stem in ((first - before, "detected"), (after - first, "reselected")):
            if names:
                data = replay.collect_sample(adb, folder, names, stem)
                if stem == "detected":
                    sample = data
        logs = adb("logcat", "-d", "--pid=" + pid, "-v", "epoch", "-s",
                   "LumiZoom:D", "LumiAuto:D", "LumiGuidance:D", "LumiCamera:W").decode()
        events = [l for l in logs.splitlines() if re.search(r"\sLumi(Zoom|Auto|Camera|Guidance)\s*:", l)]
        (folder / "events.log").write_text("\n".join(events))
        adb("shell", "uiautomator", "dump", "/sdcard/shoot-end.xml")
        tree = ElementTree.fromstring(adb("exec-out", "cat", "/sdcard/shoot-end.xml"))
        if release and not release_replay.selected_viewport(tree, viewport):
            raise ValueError(f"回放结束时未确认 {viewport.label} 取景器")
        end_text = " ".join(n.get("text") for n in tree.iter("node") if n.get("text"))
    latest = replay.gallery_photos(adb)
    if not gallery <= latest:
        raise ValueError("回放期间已有相册照片丢失")
    photos = published_photos(adb, latest - gallery, clock, folder, viewport)
    staged = [] if release else adb("shell", *replay.RUN_AS, "ls", "-1", "cache").decode().splitlines()
    replay.camera_pid(adb, pid)
    adb("shell", "am", "force-stop", replay.PACKAGE)
    # Guidance transitions are throttled in the app. Missing log entries do not prove absence.
    hits = [dict(at=round(float(l.split()[0]) - clock, 3), ready="ready=true" in l, outline="outline=true" in l)
            for l in events if "LumiGuidance" in l and "outline=" in l]
    warnings = release_replay.vision_warnings(logs) if release else []
    result = dict(key=key, mode=mode, sourceSha256=entry.get("sourceSha256"), videoSha256=sha256(movie),
                action=actions, lead=LEAD, end=round(end, 3), clock=clock, screens=screens, guide=hits,
                lockChecks=check_locks(screens, entry.get("lockChecks", [])),
                outlineContinuity=None if release else outline_continuity(events, clock, entry.get("lockChecks", [])),
                ready=any(h["ready"] for h in hits), **capture_checks(logs),
                staged=sum(s.startswith("lumi_auto_") for s in staged),
                expectPerson=entry.get("expectPerson"), person=((sample or {}).get("selected") or {}).get("person"),
                **log_failures(logs, warnings), sampleCount=len(after - before),
                subject=((sample or {}).get("selected") or {}).get("name"), advice=(sample or {}).get("firstAdviceMs"),
                photos=photos, endText=end_text, auto=sum(x["auto"] for x in screens) > len(screens) / 2)
    if release:
        result.update(release=True, similarity=similarity, sampleCount=None, staged=None,
                      ready=None, checks=None, colorChecks=None, guide=None, visionWarnings=warnings)
    return result


def failures(result):
    errors = []
    manual = result["mode"].startswith("manual")
    expected = result.get("expectPerson")
    if not result.get("release") and expected is not None and result.get("person") is not expected:
        errors.append("未确认首个主体为" + ("人物" if expected else "物体"))
    for check in result.get("lockChecks", []):
        if check["state"] not in ("onTarget", "clear"):
            errors.append(f"主体跟踪 {check['at']}s {check['state']}")
    # Leave room for an intentional 680 ms long press, but don't compare
    # a stalled capture with a different pose or with the gray tail.
    if any(s["at"] - s.get("scheduled", s["at"]) > 1 or s["done"] - s["at"] > 1.5
           for s in result.get("screens", [])):
        errors.append("取景截图错过采样时段，请单独重跑该场景")
    for action in result.get("action", []):
        if action["event"] != "manual" or "scheduled" not in action:
            continue
        if abs(action["at"] - action["scheduled"]) > .25:
            errors.append("手动快门与预约时刻相差超过 0.25 秒，请单独重跑该场景")
        if any(s.get("scheduled") == 6.6 and s["at"] >= action["at"] for s in result.get("screens", [])):
            errors.append("快门前的取景截图请求过晚，请单独重跑该场景")
    if result["auto"] == manual:
        errors.append("自动快门开关与操作不符")
    if result.get("cloudRequestFailed"):
        errors.append("云端构图请求失败，请复核模型响应和端侧引导")
    if result["fail"] or result["staged"]:
        errors.append("拍摄报错或存在未清理的成片")
    if len(result["photos"]) > 1 or (manual and not result["photos"]):
        errors.append("请复核相册照片数")
    if not manual and any(p.get("uniform") for p in result["photos"]):
        errors.append("自动快门保存了整张纯色的照片，请检查成片")
    if True in (result.get("checks") or []) and not result["photos"]:
        errors.append("人像校验通过但相册中没有对应照片")
    color_checks = result.get("colorChecks")
    if color_checks and (manual or any(color_checks) != bool(result["photos"])):
        errors.append("自动物体成片校验与快门操作或相册结果不符")
    if result.get("visionWarnings"):
        errors.append("视觉组件异常，请复核 events.log")
    if not result.get("release") and not result["sampleCount"]:
        errors.append("未取得检测记录，请复核录屏和调试包")
    return errors


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("manifest", type=Path, help="本地输入清单，视频位于同目录的 inputs 下")
    parser.add_argument("--case", action="append", help="清单中的场景，可重复")
    parser.add_argument("--port", type=int, default=5584)
    parser.add_argument("--apk", type=Path, help="本地安装包，默认重新编译离线调试包")
    parser.add_argument("--release", action="store_true", help="通过正式包界面操作，须指定 --apk")
    parser.add_argument("--host-png", action="store_true", help="从 API 36 模拟器取原始像素，在本机压缩分时截图")
    parser.add_argument("--aspect", choices=release_replay.VIEWPORTS, default="3:4",
                        help="回放画幅，默认 3:4。9:16 和全屏 full 需要 --release")
    parser.add_argument("--output", type=Path, help="新建的证据目录，不覆盖旧结果")
    args = parser.parse_args()
    if args.release and not args.apk:
        parser.error("--release 需要本地 --apk")
    viewport = release_replay.VIEWPORTS[args.aspect]
    if viewport != release_replay.DEFAULT and not args.release:
        parser.error("调试包回放只预设 3:4，请使用 --release --apk 复核其他画幅")
    if args.port not in range(5554, 5683, 2):
        parser.error("模拟器端口必须为 5554 到 5682 之间的偶数")
    manifest = json.loads(args.manifest.read_text())
    names = list(dict.fromkeys(args.case or manifest))
    if not names or any(n not in manifest for n in names):
        parser.error("请指定清单中存在的场景")
    if any(manifest[n].get("lockChecks") and manifest[n].get("lockAspect", "3:4") != args.aspect for n in names):
        parser.error("跟踪标注画幅与回放画幅不一致，请对当前画幅重新标注")
    cases = {n: read_case(args.manifest.parent / "inputs", n, manifest[n]) for n in names}
    apk = args.apk.resolve() if args.apk else replay.build()
    output = args.output or replay.BUILD / "shoots" / datetime.now().strftime("%Y%m%d-%H%M%S-%f")
    output.mkdir(parents=True, exist_ok=False)
    print(f"回放证据 {output}", flush=True)
    report = dict(apkSha256=sha256(apk), manifestSha256=sha256(args.manifest), abi=replay.ABI,
                  ratio=viewport.label, scenes={})
    if args.host_png:
        report["hostPng"] = True
    with tempfile.TemporaryDirectory(dir=output.resolve()) as tmp:
        movie = Path(tmp) / "camera.mp4"
        shutil.copyfile(cases[names[0]][0], movie)
        with replay.emulator(Path(tmp), movie, output / "emulator.log", args.port) as adb:
            replay.install(adb, apk, debug=not args.release)
            if args.release:
                release_replay.prepare(adb, viewport)
            for name in names:
                try:
                    item = play(adb, args.port, movie, output / name, cases[name], manifest[name],
                                release=args.release, viewport=viewport, host_png=args.host_png)
                    item["errors"] = failures(item)
                except (OSError, RuntimeError, subprocess.SubprocessError, ValueError, ElementTree.ParseError,
                        cv2.error) as err:
                    item = dict(errors=[str(err)])
                report["scenes"][name] = item
                (output / "report.json").write_text(json.dumps(report, ensure_ascii=False, indent=2))
                print(name, item.get("subject"), item.get("advice"), len(item.get("photos", [])),
                      item.get("checks"), item["errors"], flush=True)
    return int(any(item["errors"] for item in report["scenes"].values()))


if __name__ == "__main__":
    raise SystemExit(main())
