<div align="center">

# Lumi

**Android 实时 AI 摄影导演相机**  
*在按下快门之前，帮你看懂主体、焦段与构图，一步到位拍出好照片。*

<p>
  <a href="./README.md">English</a> ·
  <a href="./README.zh-CN.md"><strong>简体中文</strong></a>
</p>

<p>
  <img src="https://img.shields.io/badge/平台-Android%208.0%2B%20(API%2026%2B)-3DDC84?logo=android&logoColor=white" alt="Android 8.0+" />
  <img src="https://img.shields.io/badge/语言-Kotlin-7F52FF?logo=kotlin&logoColor=white" alt="Kotlin" />
  <img src="https://img.shields.io/badge/界面-Jetpack%20Compose-4285F4?logo=jetpackcompose&logoColor=white" alt="Jetpack Compose" />
  <img src="https://img.shields.io/badge/相机-CameraX%201.5-0F9D58" alt="CameraX" />
  <img src="https://img.shields.io/badge/端侧视觉-ML%20Kit%20%2B%20MediaPipe-FF6F00" alt="ML Kit + MediaPipe" />
</p>

</div>

---

## 试用 0.4.5

在 [GitHub Release](https://github.com/1122414/Lumi/releases/tag/v0.4.5) 下载签名 APK。多数近年的 Android 手机选 `arm64-v8a`，32 位 ARM 设备选 `armeabi-v7a`，x86_64 设备或模拟器选 `x86_64`。文件校验值见同页 `SHA256SUMS.txt`。

打开后置相机，选「智能」，点「离线构图」。设置好视觉模型后，按钮会显示「AI 构图」。人多时长按想拍的人，顺着箭头调整手机，让绿环靠近白点。

- **人和环境**　人物占比小，头顶上方有清晰的水平线且两侧都有景物细节时，Lumi 会保留远景。普通空墙仍可建议拉近。想主动留景，可选择「人景」。
- **用光**　根据选中人脸的明暗判断侧光、逆光、顶光和高光。合影看整组光差，忽略未选中的路人。
- **机位**　构图到位后点开具体建议。近景参考眼高，半身可在胸口至眼睛之间。全身需要看见膝、踝和脚。广角合影会留意边缘的人。

这些判断在端侧运行。画面证据不足时可能没有提示。机位和用光建议不会锁住手动快门，也不要求按建议移动才能自动拍照。云端精修需要自行配置兼容的视觉模型。

## 为什么做 Lumi？

拍照时先选好想拍的人，Lumi 负责提示下一步。人物转身、遮挡或短暂走出画面时，先确认主角，再决定能不能自动拍。默认用本地识别和手机传感器给出构图，联网复核可选。

---

## 核心特性

| 核心能力 | 体验说明 |
| :--- | :--- |
| **先看到建议** | 本地识别人脸、人物、合照与静物，实时计算构图。网络响应和取景刷新速度取决于模型、设备与现场。 |
| **选人和对焦分开** | 轻点对焦测光。长按选择要跟的人或物。点「换主角」按选人时的左右位置选择，合照在最后。人物已经换位时，直接长按现在的位置。安静模式下长按只对焦。 |
| **连续跟拍** | 结合脸、人体、衣着、短时位移和相机姿态更新蓝框。短时遮挡可以保留位置提示。「正在确认主体」期间暂停自动拍。 |
| **保护构图** | 按脸、头肩、合照成员及腿部证据留边，按光线和背景给提示。建议倍率可一键切换，具体档位取决于设备。 |
| **取景界面** | 首次使用 3:4 画幅和「智能」构图，默认关闭三分网格。点顶部画幅可切换比例，已有选择会保留。需要时可选三分、对称、人景、显高、对角和特写。 |
| **快门由你决定** | 可手动拍照。可另开「自动拍」，同时检查主角、画面稳定和构图要求。 |
| **图像和凭据** | 应用内保存的密钥由 Android Keystore 保护。联网操作会将压缩图像交给所选服务。调试版会在应用私有目录保留近期构图样本，最多 150 条，可能含取景图、检测结果和模型回复。 |

---

## 工作流程

1. 进入取景器，直接按快门，或点「离线构图」。配置了视觉模型后，按钮显示「AI 构图」。初次使用的小提示可关闭，完整引导可在设置里重看。
2. 人多时长按想拍的人。蓝框标记跟随范围。调整取景时跟随箭头，让绿环靠近白点。
3. 看到「可以拍」后按快门。想再调一调，可点开「用光建议」或「机位建议」。想自动拍时，点顶部取景框图标，开启「到位自动快门」。遇到遮挡先等确认，长时间没找回时重新长按。
4. 只想对焦时轻点画面。需要换构图风格时直接选快门上方的预设。

见[移动主体与混元取景验收](docs/qa/2026-12-28_移动主体与混元取景验收.md)，包含固定视频、断框和误跟的判定及已知限制。

---

## 快速开始

### 环境要求

- **JDK**：17 及以上（推荐直接使用 Android Studio 内置 JDK 21 JBR）
- **Android SDK**：Platform `36`、Build Tools `36.0.0`
- **运行设备**：Android 8.0 及以上（`minSdk 26`），建议使用真机后置相机体验

### 构建、测试与安装

```bash
# macOS 下可直接使用 Android Studio 内置 JDK
export JAVA_HOME="/Applications/Android Studio.app/Contents/jbr/Contents/Home"

# 运行单元测试、编译 Debug APK 并执行 Lint 检查
./gradlew :app:testDebugUnitTest :app:assembleDebug :app:lintDebug

# 连接手机后直接安装到真机
./gradlew :app:installDebug
```

各架构的调试包位于 `app/build/outputs/apk/debug/`。配置本地签名后，分两次构建并校验发布产物。

```bash
./gradlew :app:assembleRelease
./gradlew :app:bundleRelease :app:verifyReleaseArtifacts
```

---

## 配置视觉模型

Lumi 支持兼容 **OpenAI Chat Completions** 且可接收内嵌 Base64 JPEG `image_url` 的视觉服务。打开云端模型后，构图、长按选人和「换主角」可发送当前取景帧。主动模式可能在停稳后发送，参考构图可能同时发送参考图和现场画面。

### 方式一：应用内热配置（推荐）

1. 点击左上角 **Lumi**，或到相机设置里打开「云端视觉模型」。托管版本可能限制修改。
2. 填写接口地址、模型名和服务密钥。地址可以填到 `/v1` 或完整的 `/chat/completions`。
3. 点击「测试连接」，确认通过后保存。正式版使用 HTTPS。

#### 调试版通过 USB 连接本机 Magpie

让 Magpie 在电脑上运行并启用 WorkBuddy。连接可信的调试设备，运行 `adb reverse tcp:3425 tcp:3425`。在模型设置点「使用本机 Magpie · 混元 4.1 Flash」，核对 `http://127.0.0.1:3425/v1` 和 `workbuddy/hy4.1-flash`，填入 Magpie 密钥并测试。该预设会验证模型能否正确识别内置红苹果图片。多台设备时用 `adb -s <设备序列号> reverse …` 指定设备。测试后可用 `adb reverse --remove tcp:3425` 断开。

单人智能构图符合条件时，混元只复核朝向，由手机决定是否采用。照片已拍、主体不再可靠或新建议会破坏既有构图时，保留本地方案。USB 转发只连接手机和电脑，Magpie 仍会把请求交给模型服务。

### 方式二：Debug 构建默认值（`local.properties`）

本地开发调试时，可在仓库根目录未纳入版本控制的 `local.properties` 中追加默认值（保留原有 `sdk.dir`）：

```properties
LUMI_LLM_BASE_URL=https://your-service.example/v1
LUMI_LLM_MODEL=your-vision-model
LUMI_LLM_API_KEY=your-local-test-key
```

> 请勿提交 `local.properties` 或分发包含个人密钥的调试包。调试时优先使用应用内已保存的配置。正式构建不打包 `LUMI_LLM_*` 的个人调试配置，托管网关由构建配置决定。

---

## 演进路线图

- [x] **阶段 S1 — 端云协同体验基线（已完成）**
  - 端侧人脸、合照、物体候选框编号与取景器长按选主体
  - 光学焦段建议与切倍率后绿环无缝衔接
  - 极简水平仪、到位轻震反馈、自动拍开关与仰俯角防漂移锚定
  - `512px` 极简协议提速 + 主体联动 AF/AE 对焦测光
- [x] **阶段 S2 — 实时摄影导演（已完成）**
  - 单点最高优先级执导协议（构图/焦段、背景避障、光线利用、人像一句话姿势提示）
  - 三档 AI 主动程度模式（`安静` / `主动` / `手动`）
  - 拍后 3 秒轻复盘 + 基于主体掩码的端侧零成本美学二次构图裁剪（保留原图底片）
- [x] **阶段 S3 — 空间护城河与审美记忆（已完成）**
  - 跨视差「挪步」机位引导（`左/右/靠近/后退` 实时背景锚点视差进度条，解决背景柱子/杂物遮挡）
  - 拍后四维「好照片」评估卡（主体突出 × 画面平衡 × 背景干净 × 自然度）+ 本地轻量个人审美偏好记忆（自动注入云端先验，可随时重置）
- [x] **阶段 S4 — 专业光影与参数控制层（已完成）**
  - 实时物理光影遥测（Camera2 `ISO` / 快门 / 光圈 / `EV` + 环境光 `Lux` + 逐帧高光/暗部溢出与逆光比），自动注入云端导演决策
  - 三档曝光控制模式（`自动` / `AI自动` / `M手动`），并与主动程度联动（`手动` 下弹出「应用」确认胶囊，`主动` 下自动平滑下发并支持一键「还原」）
  - `M手动` 逐项 `AUTO` 半自动优先模式（`EV / ISO / S / WB` + 硬件自适应光圈 `F`），支持单锁快门自动算 ISO 防黑屏，以及一键「抄 AI 参数」「全 AUTO」
- [x] **阶段 S5 — 参考图复刻与超越复刻导演（已完成）**
  - 可选导入参考图（缩略图 + 一键开关 25% 半透明叠图与透明度微调 + 拍摄处方卡），与常规拍摄完全解耦
  - 同机位人像复刻提供可直接张嘴复述的动作修正口令，并额外给出「超越复刻」升级建议（抄作业但不止抄作业）

完整的产品定位、竞品分析与阶段规划见 [`plan_/11.26/2026-11-26_Lumi下一步产品与技术战略.md`](plan_/11.26/2026-11-26_Lumi下一步产品与技术战略.md)。

---

## 项目结构

```text
Lumi/
├── app/src/main/java/com/lumi/camera/
│   ├── camera/        # CameraX 相机会话、光学变焦档位、传感器姿态与坐标映射
│   ├── guidance/      # 四元数旋转引导、横滚水平角与停稳到位判定
│   ├── shotplan/      # 候选框协议、语义构图策略、VLM 客户端与三维目标锚定
│   ├── vision/        # ML Kit 检测、MediaPipe 前景分割与轻量 2D SubjectTracker
│   └── ui/            # Jetpack Compose 取景器、变焦轮盘、模型配置与诊断视图
├── app/src/test/      # 纯 Kotlin 单元测试（光学换算、引导算法、协议解析、防漂移与兜底）
├── tools/m1_framing/  # 离线四边取景比对工具
├── tools/video_replay/ # 后摄视频回放、跟随标注和相册检查
├── plan_/             # 产品战略与阶段架构设计文档
└── AGENTS.md          # 协作开发与 Conventional Commit 提交规范
```

---

## 端侧模型与开源许可说明

下表列出人物、物体和姿态模型。第三个前景分割模型见表后说明。三个模型在 APK 中均不压缩，供识别器只读加载。

| 本地用途 | 模型原文件 | SHA-256 |
| --- | --- | --- |
| [人物和物体候选](https://ai.google.dev/edge/mediapipe/solutions/vision/object_detector) | [EfficientDet Lite0 INT8 v1](https://storage.googleapis.com/mediapipe-models/object_detector/efficientdet_lite0/int8/1/efficientdet_lite0.tflite) | `0720bf247bd76e6594ea28fa9c6f7c5242be774818997dbbeffc4da460c723bb` |
| [全身关键点](https://ai.google.dev/edge/mediapipe/solutions/vision/pose_landmarker) | [Pose Landmarker Lite FP16 v1](https://storage.googleapis.com/mediapipe-models/pose_landmarker/pose_landmarker_lite/float16/1/pose_landmarker_lite.task) | `59929e1d1ee95287735ddd833b19cf4ac46d29bc7afddbbf6753c459690d574a` |

前景主体分割完全在手机本地运行，基于 **MediaPipe Tasks Vision 0.10.35** 及随应用打包的 **Google Magic Touch v1** 模型：

- **模型文件**：`magic_touch.tflite`（`6,227,884` 字节）
- **SHA-256**：`e24338a717c1b7ad8d159666677ef400babb7f33b8ad60c4d96db4ecf694cd25`
- **相关链接**：[模型来源](https://storage.googleapis.com/mediapipe-models/interactive_segmenter/magic_touch/float32/1/magic_touch.tflite) · [Google 模型卡](https://storage.googleapis.com/mediapipe-assets/Model%20Card%20MagicTouch.pdf) · [Apache 2.0 许可](app/src/main/assets/magic_touch.LICENSE.txt)

仓库内另保留离线取景评估工具 [`tools/m1_framing`](tools/m1_framing/README.md) 可单独运行。
