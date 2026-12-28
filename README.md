<div align="center">

# Lumi

**Real-Time AI Photography Director for Android**  
*See the scene, frame the shot, and nail the composition — before you press the shutter.*

<p>
  <a href="./README.md"><strong>English</strong></a> ·
  <a href="./README.zh-CN.md">简体中文</a>
</p>

<p>
  <img src="https://img.shields.io/badge/Platform-Android%208.0%2B%20(API%2026%2B)-3DDC84?logo=android&logoColor=white" alt="Android 8.0+" />
  <img src="https://img.shields.io/badge/Language-Kotlin-7F52FF?logo=kotlin&logoColor=white" alt="Kotlin" />
  <img src="https://img.shields.io/badge/UI-Jetpack%20Compose-4285F4?logo=jetpackcompose&logoColor=white" alt="Jetpack Compose" />
  <img src="https://img.shields.io/badge/Camera-CameraX%201.5-0F9D58" alt="CameraX" />
  <img src="https://img.shields.io/badge/On--Device%20Vision-ML%20Kit%20%2B%20MediaPipe-FF6F00" alt="ML Kit + MediaPipe" />
</p>

</div>

---

## Try 0.4.5

Download a signed APK from the [GitHub release](https://github.com/1122414/Lumi/releases/tag/v0.4.5). Most recent phones use `arm64-v8a`. Choose `armeabi-v7a` for 32-bit ARM devices or `x86_64` for compatible devices and emulators. Check the file against `SHA256SUMS.txt` on the release page.

Open the rear camera in Smart (智能) and tap 离线构图. The button reads AI 构图 when a vision model is configured. In a crowd, long-press the person you want to photograph. Follow the arrow to bring the green ring to the white dot.

- **Environmental portraits** keep a small subject in context when a clear horizon sits above the head and both sides show detail. For intentional negative space, select Scenic (人景).
- **Lighting** follows the selected faces. Lumi checks side light, backlight, overhead shadows and bright highlights. Group guidance considers the spread of light across the group.
- **Camera position** depends on the angle to the subject. Look for an eye-level suggestion for a close-up, a waist-level cue for a full-length portrait or an edge warning in a group. Tap the tip for details once aligned.

These cues work on device and depend on visible evidence. They leave both shutter modes available. Cloud refinement requires a compatible vision model configured separately.

## Why Lumi?

Start with the person you want to photograph. Lumi suggests the next adjustment before you press the shutter. Tracking and framing run on the phone. If someone turns away or leaves the scene, auto-shoot waits for confirmation. Cloud review is optional.

---

## Key Features

| Capability | What It Does |
| :--- | :--- |
| **Local guidance** | On-device detection finds people, groups and objects first. Advice latency and preview frame rate vary by device and scene. |
| **Focus and selection** | Tap to focus and meter. Long-press to select someone. In 换主角, choices run from left to right as they appeared at selection, with groups last. Long-press again if people have changed places. In Quiet mode a long press only focuses. |
| **Moving subjects** | Face and body measurements, clothing colours, recent motion and camera orientation update the blue outline. It can stay visible briefly while identity is uncertain. Auto-shoot pauses during confirmation. |
| **Framing and zoom** | Lumi checks headroom, shoulders, group members and visible legs before suggesting a move. The phone determines which zoom stops are available. |
| **Viewfinder** | New installs start in Smart mode at 3:4 with the grid off. Tap the aspect ratio in the top bar to change it. Lumi keeps your saved choice. The presets include thirds, symmetry, environmental portraits, low angles, diagonals and close-ups. |
| **Shutter** | Use the manual shutter or opt into auto-shoot, which also checks identity, stability and framing. |
| **Image handling** | Saved credentials use Android Keystore. Cloud actions send compressed images to the selected provider. Debug builds retain up to 150 recent composition samples in private app storage, which may include viewfinder images, detections and model replies. |

---

## How It Works

1. Open the viewfinder and shoot immediately, or tap **离线构图** for guidance. With a configured model the button reads **AI 构图**. Dismiss the first-use hint or open the optional walkthrough in Settings.
2. In a crowd, long-press the subject. Watch the blue corners and follow the arrow until the green ring reaches the white dot.
3. Shoot when you see **可以拍**. Tap **用光建议** or **机位建议** for optional lighting or camera position advice. Tap the target icon in the top bar and enable 到位自动快门 for auto-shoot. Wait for confirmation after an obstruction, or long-press again if the subject stays lost.
4. Tap to refocus. Pick a new composition from the row above the shutter at any time.

See the [motion and vision test report](docs/qa/2026-12-28_移动主体与混元取景验收.md) for the replay clips, identity and visibility checks, and limits.

---

## Quick Start

### Prerequisites

- **JDK**: 17+ (JDK 21 bundled with Android Studio JBR works out of the box)
- **Android SDK**: Platform `36`, Build Tools `36.0.0`
- **Minimum Device**: Android 8.0 (`minSdk 26`), physical rear camera recommended

### Build, Test & Install

```bash
# Optional on macOS when using Android Studio's bundled JDK
export JAVA_HOME="/Applications/Android Studio.app/Contents/jbr/Contents/Home"

# Run unit tests, assemble debug APK, and run lint
./gradlew :app:testDebugUnitTest :app:assembleDebug :app:lintDebug

# Install directly to a connected Android device via ADB
./gradlew :app:installDebug
```

The per-ABI debug APKs are in `app/build/outputs/apk/debug/`. With local signing configured, build the two release channels separately and verify the actual files.

```bash
./gradlew :app:assembleRelease
./gradlew :app:bundleRelease :app:verifyReleaseArtifacts
```

---

## Model Configuration

Lumi accepts compatible **OpenAI Chat Completions** vision endpoints with inline Base64 JPEG `image_url` inputs. With cloud features enabled, composition, long-press selection and 换主角 can send a frame. Proactive mode may send a frame when the camera settles. Reference matching can send the reference and the live view together.

### Option A: Configure In-App (Recommended)

1. Tap **Lumi** at the top left or open **云端视觉模型** in Settings. Managed builds may restrict editing.
2. Enter the endpoint, model and credential. Use either a base URL ending in `/v1` or the full `/chat/completions` endpoint.
3. Tap **测试连接**, then save after a successful test. Release builds use HTTPS.

#### Connect a debug build to Magpie over USB

Start Magpie with WorkBuddy enabled on the computer. Connect a trusted development device and run `adb reverse tcp:3425 tcp:3425`. Select **使用本机 Magpie · 混元 4.1 Flash** in model settings. Check `http://127.0.0.1:3425/v1` and `workbuddy/hy4.1-flash`, enter the Magpie credential and run the connection test. The preset checks for a correct description of a built-in red apple image. For multiple devices, specify `adb -s <serial> reverse …`. Disconnect with `adb reverse --remove tcp:3425`.

For eligible single-person Smart shots, the model checks facing direction. The phone retains local framing if the shot has fired, identity is uncertain or changing the composition would conflict with the current guidance. USB connects the phone to the computer. Magpie still passes the request to the model provider.

### Option B: Debug Build Defaults (`local.properties`)

For personal development, you can pre-populate debug defaults in your local (git-ignored) `local.properties`:

```properties
LUMI_LLM_BASE_URL=https://your-service.example/v1
LUMI_LLM_MODEL=your-vision-model
LUMI_LLM_API_KEY=your-local-test-key
```

> Keep `local.properties` private and avoid distributing debug builds with personal credentials. Saved in-app settings take precedence in debug builds. Release builds omit personal `LUMI_LLM_*` settings and may use a managed gateway.

---

## Roadmap

- [x] **Stage S1 — Core Hybrid Experience**
  - On-device face, group and object candidates with long-press selection
  - Optical zoom recommendations with seamless guidance carry-over
  - Horizon level bar, haptic ready cue, auto-shoot toggle & anti-drift elevation anchoring
  - 512 px / compact JSON cloud pipeline + subject-linked AF/AE focus & metering
- [x] **Stage S2 — Real-Time Photography Director**
  - Single highest-priority director cue per scene (composition, background clearance, lighting, or 1-line portrait pose tip)
  - Adjustable AI proactivity modes (`Quiet` / `Proactive` / `Manual`)
  - 3-second post-shot mini review + zero-cost on-device aesthetic recrop suggestions (preserves original negative)
- [x] **Stage S3 — Spatial Moat & Aesthetic Memory**
  - Cross-parallax **"step sideways / step closer"** guidance with live background-anchor progress bar
  - 4-dimension post-shot **"Good Photo" evaluation** (`Subject`, `Balance`, `Background`, `Naturalness`) + on-device personal aesthetic preference memory feeding the VLM prior
- [x] **Stage S4 — Pro Exposure & Light Telemetry Layer**
  - Real-time physical light telemetry (`ISO`, shutter speed, aperture, `EV`, ambient `Lux`, highlight/shadow clipping, and subject-vs-background backlit ratio) fed to the VLM director
  - Three exposure control modes (`Auto` / `AI Auto` / `M Manual`) integrated with proactivity levels (confirmable `[Apply]` pill in `Manual` mode; smooth auto-apply + `[Revert]` in `Proactive` mode)
  - Per-item `AUTO` semi-automatic priority in `M Manual` (`EV`, `ISO`, `S`, `WB`, plus hardware-gated aperture `F`), one-tap `Copy AI` and `All AUTO`
- [x] **Stage S5 — Reference Shot Coach (`Copy + Beyond-Copy`)**
  - Optional reference photo upload with thumbnail + toggleable 25% translucent ghost overlay (adjustable opacity) & cached Shot Recipe card
  - Direct speakable portrait pose-correction cues + **beyond-copy upgrade suggestions** (same spot, better photo)

For detailed strategy and architecture decisions, see [`plan_/11.26/2026-11-26_Lumi下一步产品与技术战略.md`](plan_/11.26/2026-11-26_Lumi下一步产品与技术战略.md).

---

## Project Structure

```text
Lumi/
├── app/src/main/java/com/lumi/camera/
│   ├── camera/        # CameraX session, optical zoom stops, sensor pose & geometry
│   ├── guidance/      # Quaternion rotation guidance, horizon roll & steady-hold logic
│   ├── shotplan/      # Candidate protocol, composition choices, VLM client & target anchoring
│   ├── vision/        # ML Kit analyzer, MediaPipe segmentation, 2D SubjectTracker
│   └── ui/            # Jetpack Compose viewfinder, zoom wheel, model settings & diagnostics
├── app/src/test/      # Pure Kotlin unit tests (optics, guidance, protocol, tracker, fallback)
├── tools/m1_framing/  # Standalone offline framing comparison utility
├── tools/video_replay/ # Rear-camera playback, tracking annotations and gallery checks
├── plan_/             # Product strategy & milestone architecture docs
└── AGENTS.md          # Engineering & Conventional Commit conventions
```

---

## On-Device Models & Attribution

The APK stores three Google models uncompressed for read-only loading. The table covers object detection and pose estimation. See the segmentation model below it. Hashes refer to the original downloads.

| On-device use | Original file | SHA-256 |
| --- | --- | --- |
| [Person and object candidates](https://ai.google.dev/edge/mediapipe/solutions/vision/object_detector) | [EfficientDet Lite0 INT8 v1](https://storage.googleapis.com/mediapipe-models/object_detector/efficientdet_lite0/int8/1/efficientdet_lite0.tflite) | `0720bf247bd76e6594ea28fa9c6f7c5242be774818997dbbeffc4da460c723bb` |
| [Full-body landmarks](https://ai.google.dev/edge/mediapipe/solutions/vision/pose_landmarker) | [Pose Landmarker Lite FP16 v1](https://storage.googleapis.com/mediapipe-models/pose_landmarker/pose_landmarker_lite/float16/1/pose_landmarker_lite.task) | `59929e1d1ee95287735ddd833b19cf4ac46d29bc7afddbbf6753c459690d574a` |

Foreground subject segmentation runs fully on-device using **MediaPipe Tasks Vision 0.10.35** with the bundled **Google Magic Touch v1** model:

- **Model**: `magic_touch.tflite` (`6,227,884` bytes)
- **SHA-256**: `e24338a717c1b7ad8d159666677ef400babb7f33b8ad60c4d96db4ecf694cd25`
- **Resources**: [Model Source](https://storage.googleapis.com/mediapipe-models/interactive_segmenter/magic_touch/float32/1/magic_touch.tflite) · [Google Model Card](https://storage.googleapis.com/mediapipe-assets/Model%20Card%20MagicTouch.pdf) · [Apache 2.0 License](app/src/main/assets/magic_touch.LICENSE.txt)

Also includes [`tools/m1_framing`](tools/m1_framing/README.md) for offline framing evaluation.
