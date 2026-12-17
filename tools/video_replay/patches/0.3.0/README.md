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

## G 版第二步 · 构图选择、实时口令和快门交接

从已应用第一步的独立副本继续，保留前面的 `patches` 路径。

```sh
git apply --check --whitespace=error "$patches/director.patch" &&
git apply --whitespace=error "$patches/director.patch" &&
git apply --reverse --check "$patches/director.patch"
```

这一步涉及 11 个文件。最终源码与混淆配置汇总应为 `1e99d7d0f0e7b82fc0b15497fe16aa0cfbdc952c3a87df100ff47f9f35f056fb`。从原 0.3 副本依次应用 F 和两个增量后，182 个文件与本次实测工作区一致。G 工作区通过 467 项单测和调试包构建，lint 为 0 错误、47 条警告。打签名包时单独运行 `./gradlew --offline --max-workers=1 :app:assembleRelease`，不要沿用回放工具给调试包设置的模型占位值。

验收时区分拍摄者操作、模特动作和相册结果。用 `KeepPortraitTest` 检查正脸居中和转脸留白，用 `CompatibilityAndGuidanceTest` 检查转镜头、挪步、调焦段、稳住的互斥提示及按所选人数摆姿，用 `CaptureReadinessTest` 检查倒计时和真正允许拍照的时刻。切换方向的文字保留时间上限为 240 毫秒，进入稳定区时立即停止提示转动。原身份、新鲜度和成片复核仍执行。

2026-12-17 签名测试包为 0.3.0（92）arm64-v8a，SHA-256 为 `97c578c687f07e8eb165d75e8a2a780bfb66fa43612e0bf9f92ce1db279a0b16`。与 F 同签名，六项模型配置留空。独立模拟器离线回放 `street` 在 6.60 秒截图已提示自动拍，得到 1 张人物 JPEG，15.03 秒空景无人框，无第二张。关闭自动快门的 `park+manual` 按键得到 1 张人物 JPEG。两段均无视觉组件警告。截图和文件名不能提供曝光时间。PKX110 上通过覆盖安装后读回的包与上述哈希一致，保留了首次安装时间，未在该手机上采集人像。

## H 版第一步 · 判断边缘干扰是否真的能移出画面

从 G 版副本继续，应用 `edge-trim.patch`。增量仅涉及 4 个文件，应用后 182 个文件的汇总为 `4b5ec2f2ef36d44007e9d562a165daa9d334147db188fbd01d7b981e3fef2654`。

```sh
git apply --check --whitespace=error "$patches/edge-trim.patch" &&
git apply --whitespace=error "$patches/edge-trim.patch" &&
git apply --reverse --check "$patches/edge-trim.patch"
```

`PhaseBCompositionTest` 的新对照在 G 版测到右侧亮斑仍选 KEEP，合影仅因纹理多就提示侧移。H 版在人像中不再凭整幅纹理要求换机位。它仅为中间区域的正脸单人预测左右三分的可见范围，保护主体、头脚和明确的视线，避免只裁掉边缘人脸的一部分。较大亮斑需能移出至少 80% 的亮点样本。两边都有干扰或旋转后出现未知区域时，不能声称新背景一定干净。已用四个方向的受控像素、手选三分、合影及人景样本验证。

## H 版第二步 · 用当前画面的横线指导机位高度

从第一步的副本继续，应用 `height.patch`。增量涉及 10 个文件，应用后 182 个文件汇总为 `37680feb2e733ef4b76396d5be890afb69babab01e1f4f67ca52b3dc9604a883`。

```sh
git apply --check --whitespace=error "$patches/height.patch" &&
git apply --whitespace=error "$patches/height.patch" &&
git apply --reverse --check "$patches/height.patch"
```

保留原有的强水平边界检测、身份和快门复核。只对本次选中的人脸检查，横线穿头时区分抬高和放低手机。横线经过中间、各成员结论冲突时不猜方向。横线移开后撤下旧提示。相机已经显示离线构图按钮，因此移除了成功时遮挡快门的离线配置提示，失败和断网消息仍保留。验证见 `ViewportAndMeteringTest`、`CaptureReadinessTest` 和 `CompatibilityAndGuidanceTest`。

## H 版第三步 · 同距离的人刚从边缘入镜

在第二步的副本应用 `edge-person.patch`，增量涉及 4 个文件。应用后 182 个文件汇总为 `8fc5dff708c422d76040836e83f866d01e194c9031519294f020d009bea0307a`。从 G 副本单独应用合并增量或从原浮动 0.3.0 副本开始按序应用，均已逐文件核对一致。

```sh
git apply --check --whitespace=error "$patches/edge-person.patch" &&
git apply --whitespace=error "$patches/edge-person.patch" &&
git apply --reverse --check "$patches/edge-person.patch"
```

仅在有既往检测时使用。原来的一个人或一组人至少两次被稳定识别，记录跨度达到 180 毫秒。新入镜者必须只有一位，脸与先前人物大小相近、贴着画面一侧且与原主角分开。最后一次只看到原成员后的 600 毫秒内，重新请求构图仍优先原成员。新人的连续出现不续期，原成员缺失、跟踪号不可靠、换取景方向或主动点选会放弃该判断。既定构图的跟踪与自动快门复核保持原规则。见 `RecognitionAccuracyTest` 中 `aNewFaceAtTheEdgeDoesNotRedefineAnEstablishedPortraitOrGroup` 和 `doNotInferAStrangerFromOneFrameOrWhenTheOriginalPersonMoves`。

三个阶段最后一次检查均通过。H 版执行 `:app:testDebugUnitTest :app:assembleDebug :app:lintDebug`，473 项单测，0 项跳过，lint 0 错误、47 条警告。G 到 H 的合并补丁 SHA-256 为 `220792b4f4337c6ed6eb7a7a1efb6704c7e77e36392f1e849e8c14bacf18f068`，从原 0.3.0 开始的完整补丁为 `ef48bbac00172f60ca0ed0667a2f6f1760c50f505eedc799948b2fafbd7f0c39`。两份均经过应用和反向检查。
