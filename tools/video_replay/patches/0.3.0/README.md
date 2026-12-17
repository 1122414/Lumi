# 0.3.0 实拍构图补丁

本轮开始时，开发中的 0.3.0 已在本地使用独立的候选主体、摆姿协议和相机界面。仓库当时的提交基线仍为 0.2。这里仅保存本轮工作相对原 0.3.0 的增量，未收录此前的整份开发代码、密钥、素材或设备数据。当前已调优的工作区无需重打补丁。

- `composition.patch` 覆盖 18 个适配文件，包括构图与摆姿的模型结果校验、主体选择、界面引导、追踪和对应回归测试。SHA-256 为 `a8808b790402f85f4b3d3b7d78efc8dfdf9ba4a14655663eacd61acd8f375aa0`。
- 另有 6 个文件直接复用 `0a10078` 与 `b371ba0` 的通用改动，涉及正式包视觉初始化、自动快门、成片校验和移步提示。下面合成一个没有重复路径的完整补丁。

## 复现

需要一份本轮开始前的 0.3.0 源码副本，包含当时尚未入库的文件（如 `PoseDirectorProtocol.kt`）。单独检出 0.2 无法还原这份基线。先在包含本目录的仓库根目录执行以下命令，保留输出路径。

```sh
bundle="$(mktemp -d)/Lumi-0.3.0.patch"
git diff e7a79041c92ef9a58ead25f0844fe4dec1552110 b371ba02c3cbff6018bba273b6264292380932ae -- \
  app/proguard-rules.pro \
  app/src/main/java/com/lumi/camera/camera/PortraitAutoCapture.kt \
  app/src/main/java/com/lumi/camera/camera/PortraitJpeg.kt \
  app/src/main/java/com/lumi/camera/guidance/ParallaxStepGuidance.kt \
  app/src/test/java/com/lumi/camera/camera/PortraitAutoCaptureTest.kt \
  app/src/test/java/com/lumi/camera/camera/PortraitPresenceTest.kt > "$bundle" &&
cat tools/video_replay/patches/0.3.0/composition.patch >> "$bundle" &&
git apply --stat "$bundle"
printf '%s\n' "$bundle"
```

应有 24 个文件。保持同一终端，进入独立副本的根目录，在不影响开发工作区的前提下执行。检查失败就停止，先比对基线。只需复核已应用的工作区时，跳过前两行。

```sh
git apply --check --whitespace=error "$bundle" &&
git apply --whitespace=error "$bundle" &&
git apply --check --reverse "$bundle" &&
(find app/src -type f -print0 && printf 'app/proguard-rules.pro\0') |
  LC_ALL=C sort -z | xargs -0 shasum -a 256 | shasum -a 256
```

本次验证中，源码和混淆配置的汇总 SHA-256 为 `e28981eb9ba411d7c76ef12ab12dbe5803c62e11cbfdb738c9189cb403f7a596`。汇总包含整个 `app/src`，后续新增文件也会改变结果。确认基线一致后，使用项目的 JDK 和 Android SDK 执行以下检查。模型服务配置与真机拍摄需另行验证。

```sh
./gradlew --max-workers=1 :app:testDebugUnitTest :app:assembleDebug :app:lintDebug :app:assembleRelease
```

2026-12-17 在独立副本上正向应用并通过反向检查。核对了 189 个构建输入，均与实测工作区一致。458 项单测全部通过，调试版与正式版构建成功，lint 共 0 个错误和 47 个警告。

## G 版第一步 · 前景主角与合照

在上述 F 版副本上按顺序应用增量。已经包含这些修改的工作区不要重复应用。先在仓库根目录设置 `patches="$PWD/tools/video_replay/patches/0.3.0"`，然后进入 F 版副本执行。

```sh
git apply --check --whitespace=error "$patches/foreground.patch" &&
git apply --whitespace=error "$patches/foreground.patch" &&
git apply --reverse --check "$patches/foreground.patch"
```

这一步涉及 7 个文件。按上文方法计算源码与混淆配置汇总应为 `a85aa28dfdebfa1ed1eee60a64e492627f8d92424a4e1bf82447c162682d3c2b`。本地已核对 182 个文件并通过 461 项单测。

只在可比较的人脸或人体面积有明显断层时优先取前景。近处多人共用一个取景范围，仍保留整组合照选项。手动改选优先于推断，模型不能用另一编号或自由画框覆盖已确定的主角。见 `RecognitionAccuracyTest` 新增的背影、前排两人、远处行人和重选用例。面积差无法判断相近距离的陌生人，也可能分开前后站位差异很大的合影，需保留用户选择。
