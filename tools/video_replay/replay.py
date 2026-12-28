"""Feed fixed videos through the real Lumi debug APK, CameraX and MediaStore."""

import argparse
from contextlib import contextmanager
from datetime import datetime
import json
import os
from pathlib import Path
import platform
import re
import subprocess
import tempfile
import time
import uuid
from xml.etree import ElementTree

import cv2

from scenes import (QUICK_EXIT, RESELECT_AT, SCENES, STANDING_REFERENCE, compare_photo, failures,
                    measure, prepare, reference_at, sha256)


ROOT = Path(__file__).resolve().parents[2]
BUILD = ROOT / "app/build/video-replay"
SDK = Path(os.getenv("ANDROID_HOME") or os.getenv("ANDROID_SDK_ROOT") or Path.home() / "Library/Android/sdk")
ABI = "arm64-v8a" if platform.machine() in ("arm64", "aarch64") else "x86_64"
PACKAGE = "com.lumi.camera"
GALLERY = "/sdcard/Pictures/Lumi"
SAMPLES = "files/debug_samples"
RUN_AS = ("run-as", PACKAGE)


def build():
    env = os.environ.copy()
    for key in ("LLM_BASE_URL", "LLM_MODEL", "LLM_API_KEY", "GATEWAY_URL", "GATEWAY_MODEL", "GATEWAY_TOKEN"):
        env[f"LUMI_{key}"] = "offline"
    jbr = Path("/Applications/Android Studio.app/Contents/jbr/Contents/Home")
    if jbr.exists():
        env.setdefault("JAVA_HOME", str(jbr))
    subprocess.run(["./gradlew", "--offline", "--console=plain", ":app:assembleDebug"], cwd=ROOT, env=env, check=True)
    return ROOT / f"app/build/outputs/apk/debug/app-{ABI}-debug.apk"


@contextmanager
def emulator(home: Path, video: Path, log: Path, port: int):
    name = "LumiReplay_" + uuid.uuid4().hex[:12]
    image = f"system-images/android-36/default/{ABI}/"
    if not (SDK / image / "system.img").is_file():
        raise FileNotFoundError(f'缺少系统镜像，请先运行 sdkmanager "system-images;android-36;default;{ABI}"')
    avd = home / f"{name}.avd"
    avd.mkdir()
    (home / f"{name}.ini").write_text(f"avd.ini.encoding=UTF-8\npath={avd}\ntarget=android-36\n")
    arch = "arm64" if ABI == "arm64-v8a" else ABI
    (avd / "config.ini").write_text(f"""AvdId={name}
abi.type={ABI}
hw.cpu.arch={arch}
hw.cpu.ncore=4
hw.ramSize=4096
hw.gpu.enabled=yes
hw.lcd.width=720
hw.lcd.height=1440
hw.lcd.density=320
hw.accelerometer=yes
hw.gyroscope=yes
hw.sensors.orientation=yes
hw.sensors.magnetic_field=yes
hw.camera.back=emulated
hw.camera.front=emulated
hw.mainKeys=no
hw.keyboard=yes
disk.dataPartition.size=6G
image.sysdir.1={image}
tag.id=default
vm.heapSize=256
""")
    adb_path = SDK / "platform-tools/adb"
    serial = f"emulator-{port}"
    if re.search(rf"^{serial}\s", subprocess.check_output([adb_path, "devices"], text=True), re.M):
        raise RuntimeError(f"{serial} 已占用，请用 --port 换一个端口")
    cmd = [SDK / "emulator/emulator", "@" + name, "-port", str(port), "-no-snapshot",
           "-no-window", "-no-audio", "-no-boot-anim", "-gpu", "swiftshader",
           "-camera-back", f"videofile:{video}", "-camera-front", "emulated"]
    env = dict(os.environ, ANDROID_AVD_HOME=str(home), ANDROID_HOME=str(SDK), ANDROID_SDK_ROOT=str(SDK))
    with log.open("wb") as output:
        process = subprocess.Popen(cmd, env=env, stdout=output, stderr=subprocess.STDOUT)

    def adb(*args, data=None):
        if process.poll() is not None:
            raise RuntimeError(f"回放模拟器已退出，详见 {log}")
        return subprocess.check_output([adb_path, "-s", serial, *args], input=data, timeout=45,
                                       stderr=subprocess.PIPE)

    try:
        deadline = time.monotonic() + 150
        while time.monotonic() < deadline:
            try:
                if adb("shell", "getprop", "sys.boot_completed").strip() == b"1":
                    break
            except subprocess.CalledProcessError:
                pass
            time.sleep(1)
        else:
            raise TimeoutError(f"模拟器启动超时，详见 {log}")
        if (adb("shell", "getprop", "ro.boot.qemu").strip() != b"1" or
                adb("shell", "getprop", "ro.boot.qemu.avd_name").strip() != name.encode()):
            raise RuntimeError("设备身份不符，未安装或更改应用")
        yield adb
    finally:
        if process.poll() is None:
            process.terminate()
            try:
                process.wait(30)
            except subprocess.TimeoutExpired:
                process.kill()
                process.wait()


def install(adb, apk: Path, *, debug=True):
    adb("shell", "cmd", "connectivity", "airplane-mode", "enable")
    adb("shell", "svc", "wifi", "disable")
    adb("shell", "svc", "data", "disable")
    if adb("shell", "settings", "get", "global", "airplane_mode_on").strip() != b"1":
        raise RuntimeError("无法确认飞行模式，停止回放")
    adb("shell", "input", "keyevent", "KEYCODE_WAKEUP")
    adb("shell", "wm", "dismiss-keyguard")
    adb("install", "-g", apk)
    adb("shell", "mkdir", "-p", GALLERY)
    if not debug:
        return
    adb("shell", *RUN_AS, "mkdir", "-p", "shared_prefs", SAMPLES)
    # Only this newly created, offline AVD receives synthetic test preferences.
    prefs = {
        "privacy": '<int name="accepted_policy_version" value="2"/>',
        "onboarding": '<boolean name="completed_or_skipped" value="true"/>'
                      '<boolean name="explicitly_skipped" value="true"/>',
        "ui": '<boolean name="scheme2_full_default_v1" value="true"/><string name="aspect_ratio">3_4</string>',
    }
    for key, xml in prefs.items():
        adb("shell", "-T", f'run-as {PACKAGE} sh -c "cat > shared_prefs/lumi_{key}_prefs.xml"',
            data=f"<map>{xml}</map>".encode())


def collect_sample(adb, folder, names, stem):
    if len(names) != 1:
        raise ValueError(f"需要一条新的实际检测记录，发现 {len(names)} 条")
    filename = next(iter(names))
    raw = adb("exec-out", *RUN_AS, "cat", f"{SAMPLES}/{filename}")
    (folder / f"{stem}.json").write_bytes(raw)
    sample = json.loads(raw)
    jpg = filename.removesuffix(".json") + ".jpg"
    if sample.get("imageFile") != jpg or sample.get("cloudReply"):
        raise ValueError("没有对应的离线检测截图")
    path = folder / f"{stem}.jpg"
    path.write_bytes(adb("exec-out", *RUN_AS, "cat", f"{SAMPLES}/{jpg}"))
    if cv2.imread(str(path)) is None:
        raise ValueError("检测截图无法解码")
    return sample


def camera_pid(adb, expected=None):
    """A native crash can leave the launcher visible without a Java exception."""
    try:
        current = adb("shell", "pidof", PACKAGE).decode().strip()
    except subprocess.CalledProcessError as error:
        raise ValueError("未找到 Lumi 进程，请检查模拟器的崩溃记录") from error
    if not current.isdecimal() or (expected is not None and current != expected):
        raise ValueError("Lumi 进程中断或重启，请检查模拟器的崩溃记录")
    return current


def start_camera(adb) -> float:
    # Activity startup and the opening of the video camera can differ by seconds on a cold AVD.
    adb("shell", "am", "start", "-W", "-n", PACKAGE + "/.ui.MainActivity")
    pid = camera_pid(adb)
    deadline = time.monotonic() + 15
    while time.monotonic() < deadline:
        if b"ratio=" in adb("logcat", "-d", "--pid=" + pid, "-s", "LumiZoom:D"):
            return time.monotonic()
        time.sleep(.1)
    raise TimeoutError("Lumi 没有收到首个可分析的相机帧")


def gallery_photos(adb):
    names = adb("shell", "ls", "-1", GALLERY).decode().splitlines()
    return {p for p in names if re.fullmatch(r"Lumi_\d+\.jpg", p)}


def capture_failed(logs):
    return any(msg in logs for msg in ("Portrait capture failed", "Automatic capture failed", "Save failed",
                                       "Filtered capture failed", "Unable to start capture",
                                       "Unable to start filtered capture"))


def photo_timeline(saved, clock, scans):
    # CameraSession puts the request's wall clock in the filename. Neither time measures exposure.
    return [dict(file=name, submitted=round(int(name[5:-4]) / 1000 - clock, 3),
                 firstSeenBy=next(scan["done"] for scan in scans if name in scan["files"]))
            for name in sorted(saved)]


def run_scene(adb, name, video, folder, *, viewfinder_only=False):
    scene = SCENES[name]
    folder.mkdir()
    adb("shell", "am", "force-stop", PACKAGE)
    # The camera opens the file again on each camera session. Replace it atomically.
    prepared = video.with_name("next.mp4")
    prepare(scene, BUILD / "sources", prepared)
    prepared.replace(video)
    reference = reference_at(video, min(scene.duration, 17)) if scene.leaves else None
    standing = reference_at(video, scene.trigger) if name in STANDING_REFERENCE else None

    def samples():
        names = adb("shell", *RUN_AS, "ls", "-1", SAMPLES).decode().splitlines()
        return {p for p in names if re.fullmatch(r"[0-9a-f_-]+auto_[0-9a-f-]+\.json", p)}

    initial = gallery_photos(adb)
    previous = None if viewfinder_only else samples()
    start = start_camera(adb)
    pid = camera_pid(adb)
    clock_start = time.monotonic()
    wall_time = int(adb("shell", "date", "+%s%3N").strip()) / 1000
    clock_end = time.monotonic()
    clock = wall_time - ((clock_start + clock_end) / 2 - start)
    scans = []

    def scan_gallery():
        begin = time.monotonic() - start
        names = gallery_photos(adb)
        scans.append(dict(at=round(begin, 3), done=round(time.monotonic() - start, 3), files=sorted(names - initial)))
        return names

    def at(t):
        time.sleep(max(0, start + t - time.monotonic()))

    def tap(t, x, y):
        at(t)
        adb("shell", "input", "tap", str(x), str(y))

    if not scene.manual:
        tap(2, 565, 94)
        tap(2.5, 205, 484)
    if scene.symmetry:
        tap(3.5, 265, 1145)
    tap(scene.trigger, 585, 1260)
    frames = []

    def screenshot(t):
        at(t)
        path = folder / f"{t:04.1f}.png"
        elapsed = round(time.monotonic() - start, 3)
        path.write_bytes(adb("exec-out", "screencap", "-p"))
        frames.append(dict(at=t, elapsed=elapsed, **measure(cv2.imread(str(path)), reference)))
        if scene.leaves and 12 <= t <= 16:
            scan_gallery()

    if name in QUICK_EXIT:
        screenshot(5.9)
        screenshot(6.4)
        if scene.manual:
            if gallery_photos(adb) != initial:
                raise ValueError("脚本按快门前已有新增照片")
            tap(6.65, 360, 1260)
        for t in (6.85, 7.4, 8.1, 8.8, 10.5):
            screenshot(t)
    else:
        for t in (scene.trigger + 1, 9, 10.5):
            screenshot(t)
    at(11.2)
    early = scan_gallery()
    if scene.manual and name not in QUICK_EXIT:
        if early != initial:
            raise ValueError("脚本按快门前已有新增照片")
        tap(12, 360, 1260)
    end_text = ""
    if scene.leaves:
        for t in (12, 12.5, 13, 13.5, 14, 14.5, 15, 16, 18):
            screenshot(t)
        adb("shell", "uiautomator", "dump", "/sdcard/end.xml")
        xml = adb("exec-out", "cat", "/sdcard/end.xml")
        end_text = " ".join(node.get("text", "") for node in ElementTree.fromstring(xml).iter("node")
                            if node.get("text"))
    else:
        screenshot(14)
    current = sample = None
    if previous is not None:
        current = samples()
        sample = collect_sample(adb, folder, current - previous, "detected")
    reselected = None
    reselected_sample_at = None
    if name == "replace":
        screenshot(25)
        screenshot(28)
    late = scan_gallery() - early if scene.leaves else set()
    if name == "replace":
        tap(RESELECT_AT, 585, 1260)
        screenshot(31)
        screenshot(33)
        if current is not None:
            new = collect_sample(adb, folder, samples() - current, "reselected")
            reselected = (new.get("selected") or {}).get("person", False)
            if isinstance(new.get("timestampMs"), int):
                reselected_sample_at = round(new["timestampMs"] / 1000 - clock, 3)
        # The second shutter can fire while the last screenshot is being read.
        # Keep that scan, then allow the same save interval as the first request.
        scan_gallery()
        at(RESELECT_AT + (11.2 - scene.trigger))
    saved = scan_gallery() - initial
    published = adb("shell", "content", "query", "--uri", "content://media/external/images/media",
                    "--projection", "_display_name:is_pending:relative_path").decode().splitlines()
    photo_checks = []
    for filename in sorted(saved):
        if not any(filename in row and "is_pending=0" in row and "Pictures/Lumi" in row for row in published):
            raise ValueError(f"相册没有发布成片 {filename}")
        path = folder / filename
        path.write_bytes(adb("exec-out", "cat", GALLERY + "/" + filename))
        photo = cv2.imread(str(path))
        if photo is None or photo.shape[1] * 4 != photo.shape[0] * 3:
            raise ValueError("相册成片无法解码或不符合竖幅 3:4")
        if standing is not None:
            photo_checks.append(compare_photo(photo, standing, reference))
    logs = adb("logcat", "-d", "--pid=" + pid, "-s", "LumiAuto:D", "LumiCamera:W").decode()
    checks = [v == "true" for v in re.findall(r"portrait accepted=(true|false)", logs)]
    staged = adb("shell", *RUN_AS, "ls", "-1", "cache").decode().splitlines()
    camera_pid(adb, pid)
    adb("shell", "am", "force-stop", PACKAGE)
    result = dict(videoSha256=sha256(video), viewfinderOnly=viewfinder_only,
                  photoChecks=photo_checks, portraitChecks=checks,
                  stagedPhotos=sum(f.startswith("lumi_auto_") for f in staged),
                  captureFailure=capture_failed(logs), clockSampleSeconds=round(clock_end - clock_start, 3),
                  galleryScans=scans, photoTimeline=photo_timeline(saved, clock, scans),
                  frames=frames, photos=sorted(saved), latePhotos=sorted(late), endText=end_text, reselected=reselected,
                  reselectedSampleAt=reselected_sample_at)
    if sample is not None:
        result.update(subject=(sample.get("selected") or {}).get("name"),
                      candidates=[c["label"] for c in sample["candidates"]],
                      personCount=sum(c["person"] for c in sample["candidates"]),
                      firstAdviceMs=sample.get("firstAdviceMs"))
    result["errors"] = failures(name, result)
    return result


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--case", choices=SCENES, action="append", help="可重复，默认运行全部场景")
    parser.add_argument("--port", type=int, default=5584)
    parser.add_argument("--apk", type=Path, help="已在本地构建的离线 Lumi 调试包，默认重新构建")
    parser.add_argument("--viewfinder-only", action="store_true", help="仅核对取景和相册，跳过内部检测记录")
    args = parser.parse_args()
    if args.port not in range(5554, 5683, 2):
        parser.error("模拟器端口必须为 5554 到 5682 之间的偶数")
    cases = list(dict.fromkeys(args.case or SCENES))
    apk = args.apk.resolve() if args.apk else build()
    output = BUILD / "results" / datetime.now().strftime("%Y%m%d-%H%M%S-%f")
    output.mkdir(parents=True)
    print(f"回放证据 {output}", flush=True)
    report = {"apkSha256": sha256(apk), "abi": ABI, "scenes": {}}
    with tempfile.TemporaryDirectory(dir=BUILD) as tmp:
        video = Path(tmp) / "camera.mp4"
        prepare(SCENES[cases[0]], BUILD / "sources", video)
        with emulator(Path(tmp), video, output / "emulator.log", args.port) as adb:
            install(adb, apk)
            for name in cases:
                try:
                    result = run_scene(adb, name, video, output / name, viewfinder_only=args.viewfinder_only)
                except (OSError, subprocess.SubprocessError, ValueError, ElementTree.ParseError) as error:
                    result = {"errors": [str(error)]}
                report["scenes"][name] = result
                (output / "report.json").write_text(json.dumps(report, indent=2, ensure_ascii=False))
                status = " / ".join(result["errors"]) or "通过"
                detail = "仅取景与相册" if args.viewfinder_only else (
                    f"{result.get('subject')}  {result.get('firstAdviceMs')} ms")
                print(f"{name}  {status}  {detail}  {len(result.get('photos', []))} 张", flush=True)
    return int(any(item["errors"] for item in report["scenes"].values()))


if __name__ == "__main__":
    raise SystemExit(main())
