# 用视频测试 Lumi 拍照

在仓库根目录执行。首轮会下载并校验所选场景的公开样片，编译离线调试包，启动专用 Android 模拟器，把视频接到后置相机。脚本会点按取景界面，读取 Lumi 产生的检测记录、系统截图和相册 JPEG。结束时关闭本次模拟器，删除临时设备数据。

```sh
python3 tools/video_replay/replay.py
```

只检查走廊离场、背影和换人时，可以缩短回放。

```sh
python3 tools/video_replay/replay.py --case exit --case back --case replace
```

没有调试采样器的版本（如 0.2.0）可显式选择只读取景和相册。用同一段走廊视频检查在场有框、离场清框和相册变化。

```sh
python3 tools/video_replay/replay.py --viewfinder-only --case exit
```

这种模式在结果中标注 `viewfinderOnly`，不验证内部候选类型、合照人数、重选身份和首条建议时间。仍会核对自动快门开关、取景截图、离场提示及相册。画面中出现框不能单独证明已经选中人物。旧版本有时将背影选作物体，不能当作人像通过。默认模式不会在缺少记录时自行降级。

## 运行条件和隔离

- 使用具备 `LumiZoom` 首帧日志和离线构图按钮的 Lumi 调试包。默认模式还需要 `DebugSampleStore`，在当前 0.3.0 工作区验证。
- 使用 Python 3.11+、项目四边比对工具已有的 OpenCV 和 NumPy、带 libx264 的 FFmpeg、curl。Android SDK 需要 platform-tools、Emulator 和 API 36 default 镜像。Gradle 使用本机离线缓存。
- 在 Apple Silicon 上验证了 Android Emulator 37.1.11、`system-images;android-36;default;arm64-v8a`。缺少镜像时使用 `sdkmanager "system-images;android-36;default;arm64-v8a"`。SDK 路径按 `ANDROID_HOME`、`ANDROID_SDK_ROOT`、macOS 默认位置查找。其他架构及模拟器版本需重新核对可见画幅和控件位置。
- 默认选 5584 端口。端口占用时会退出，可用 `--port 5582` 另选空闲端口。建议一次只跑一个模拟器，避免抢占图形资源或共用的模拟网络服务随另一台设备退出。
- 每次生成不同的 AVD 名称，核对模拟器属性和名称后才安装、操作。仅在这台空白设备中预设已完成引导、3:4 画幅和测试权限。后摄使用 [Emulator 的 videofile 参数](https://developer.android.com/studio/run/emulator-commandline)，前摄为模拟图案。不会调用电脑摄像头、连接实体手机或读取原有相册。
- 默认构建临时覆盖模型和网关环境变量，不修改本地配置。应用启动前开启飞行模式并关闭 Wi-Fi 和移动网络。可用 `--apk /本地路径/旧离线调试包.apk` 对同一批素材作版本对照，只使用可信的离线调试包。

## 跟踪本地实拍片

[photoshoot.py](photoshoot.py) 复用上面的隔离设备和离线调试包。它记录从打开相机到相册发布的全程录屏、点按时间、首选与重选样本、分时截图、快门日志和成片。支持任意有权使用的本地片段，脚本不请求视频站点。以下示例把 10 秒原片适配到这台模拟器的 3:4 可见区，首帧停 4 秒以打开控件，末尾追加灰画面，二者均不算实拍。

```sh
mkdir -p app/build/shoots/inputs
ffmpeg -n -i /本地路径/原片.mp4 -an -vf 'trim=duration=10,setpts=PTS-STARTPTS,scale=540:720:force_original_aspect_ratio=decrease,pad=540:720:(ow-iw)/2:(oh-ih)/2:color=gray,setsar=1,pad=1280:720:160:0,fps=24,tpad=start_duration=4:start_mode=clone:stop_duration=16:stop_mode=add:color=gray' -c:v libx264 -crf 17 -pix_fmt yuv420p app/build/shoots/inputs/portrait.mp4
python3 - <<'PY'
import hashlib, json
from pathlib import Path
root = Path("app/build/shoots")
digest = hashlib.sha256((root / "inputs/portrait.mp4").read_bytes()).hexdigest()
entry = dict(videoSha256=digest, seconds=10, point=[.5, .38], again=[9, .56, .42])
(root / "manifest.json").write_text(json.dumps({"portrait"+mode:entry for mode in ("", "+select", "+manual", "+refocus", "+retarget")}))
PY
python3 tools/video_replay/photoshoot.py app/build/shoots/manifest.json
```

清单的 `seconds` 为原速内容秒数（5 至 120），`point` 是首选人物在可见取景器内的归一化坐标。`again` 依次为再次操作的时刻和坐标，计时起点为首次可分析的相机帧。默认点击离线构图，`+select` 长按指定主角，`+refocus`、`+retarget` 分别在指定时刻短按对焦、长按重选。`+manual`、`+manualselect` 关闭自动拍摄，在第 7 秒点快门。可用 `--case portrait --case portrait+manual` 限定场景，`--apk` 指定另一个离线调试包，`--output` 指定尚不存在的目录。

自动模式第 2 秒点菜单，3.35 秒点「到位自动快门」，4.35 秒长按指定主角或 4.85 秒点构图。旧记录中第二次点击在第 2.5 秒，冷启动时曾点成取景器对焦。失败操作保留在原目录，另开目录复测。先核对开关状态与操作相符，再评估是否漏拍。手动模式跳过菜单。

对比版本时复用同一份清单和输入，另查每次检测截图里主体的实际位置。报告中 `ready` 只汇总限频日志，`photos[].at` 由文件名估算提交时间，均不能证明曝光时刻。未出片可能是未对齐、没有同时确认所有人、已成像后被拦截等，需结合 `events.log`、`screen.mp4` 和相册原图复核。空景尾段只检查清框，不代替人物自然离场。

自动快门零张本身不判错。人像校验通过却没有相册成片，或自动保存了所有像素完全同色的 JPEG（`photos[].uniform`），脚本会保留证据并报错。手动快门允许主动拍摄纯色画面。有噪声的空景、仅剩半个人或拍错主角仍应看原图，不能仅凭该字段判断。

每张截图记录预约时刻 `scheduled`、实际请求时刻 `at` 和返回时刻 `done`。脚本给长按操作预留时间，请求比预约晚超过 1 秒，或单次截屏耗时超过 1.5 秒时，保留原始证据并报错。用同一输入和 `--case` 在新目录补跑，避免把卡顿时的错位画面计成离场或漏拍。连续启动隔离设备时，可用 `--port 5586` 等空闲偶数端口避开上一台设备的退出过程。

手动模式分别预约第 5.7 秒和 6.6 秒的两次预览截图，并在第 7 秒请求按键。两次截图可同时传输，按预约顺序写入报告。第 6.5 秒另查相册，确保按键前没有新图。操作记录也包含 `scheduled`、`at` 和 `done`。如果按键请求比预约早或晚超过 0.25 秒，或第 6.6 秒的截图请求没有先于按键发出，保留证据并报告错时。按键准时仍可能报截图超时。这里校验的是主机发起操作的时间，不能代替实际曝光时刻。历史记录没有 `scheduled` 时需要另查原始计划。

模拟器压缩截图较慢时，可在 `photoshoot.py` 命令中加 `--host-png`。分时截图会把 [Android screencap 输出](https://android.googlesource.com/platform/frameworks/base/+/main/cmds/screencap/screencap.cpp)的原始像素传到电脑，再写入无损 PNG。`report.json` 顶层记录 `hostPng: true`，省略该字段时仍由模拟器编码。仅支持本工具 API 36 模拟器的 720 × 1440、RGBA_8888、sRGB 输出。尺寸、格式或长度不符时直接报错，不重复截取另一时刻。单次传输约 4 MiB，传输慢时可能适得其反。先用同一视频交替对照耗时，保留原始结果。首帧对齐、录屏、快门时刻和超时标准保持不变。

### 检查移动中的主角

只计蓝色像素会让跟错人的测试也通过。`photoshoot.py` 在每张无损截图上另记录 `outlineBox`。在清单条目内加入可选的 `"lockChecks": [{"at": 8, "box": [0.2, 0.3, 0.5, 0.9]}, {"at": 16.35, "box": null}]` 可以按原片人工标注逐点验收。这里第二个时刻对应 10 秒原片。用 `photoshoot.timeline(4 + seconds)` 取得预约时刻，每个时刻只标一次。坐标为可见取景器内的左、上、右、下，范围 0 到 1。`lockAspect` 默认为 `3:4`，换画幅必须重标。

在场时，排除零散蓝点后取蓝框像素的 1% 和 99% 分位边界。至少 100 个有效像素、两轴均展开、中心在目标框内且交并比 ≥ 0.35 记为 `onTarget`，否则区分 `missing` 和 `offTarget`。标注 `null` 时，100 个以上蓝色像素即记为 `residual`，包括只剩一条边的情况。其余记为 `clear`。三种异常都会让命令返回非零。出现错时、取景裁切不同、原片本身有大量同色元素或人物重叠时，需对照实际截图，不可从交并比推断个体身份。

[九段本地样片的标注](portrait_motion.json)保留原始来源页与**适配后**的输入摘要，未附视频。已有同一批已校验素材时，可将清单复制到 `inputs/` 的上一级目录运行。例如

```sh
cp -n tools/video_replay/portrait_motion.json app/build/photoshoot/portrait_motion.json
python3 tools/video_replay/photoshoot.py app/build/photoshoot/portrait_motion.json --host-png
```

这组标注以未叠加 UI 的原片为参照。51 个在场点覆盖灯架旁的红衣模特、街边边走边拍、湖边背对镜头的戴帽者、群舞前排、彩纸和芭蕾。13 个清框点包括环拍离开模特后出现摄影师的片段和九段灰尾。没有标注的过渡时刻不计分。手臂摆幅大时按头部和躯干的主要范围标注。取样是离散的，无法证明帧间稳定或实体镜头对焦准确。换用自己的视频时按前节生成输入、替换摘要并重做标注。

调试包的 `outlineContinuity` 统计首末在场标注之间应用向取景器发布主体框的时长。用 `visibleMs / windowMs` 看覆盖比例，`gapsMs` 给出每次中断的起止毫秒，`longestGapMs` 给出最长一次。时间从测试相机首帧起算，使用设备日志与回放时钟对齐，可能有少量计时偏差。单独的 `visible` 日志记录每次变化，避免用原有的 500 毫秒限频日志推算短暂丢框。序号中断、时间倒退、缺少起始状态、在场窗口不连续、少于两个在场点、旧包或正式包均返回 `null`。即使覆盖达到 100%，仍需逐点检查位置、遮挡、显示裁剪与离场清框。

`firstVisibleMs` 是整段日志里首次发布主体框的时间，可能早于标注区间。全程未见则为 `null`。它与首条构图建议的耗时分开记录。`gapStartReasons` 和 `gapsMs` 逐项对应，只标明框消失时最先触发的条件。旧记录缺少原因时保留 `null`。例如 `idle` 可能是第一次还没有出框，`staleMatch` 表示匹配已过期，`staleObservation` 表示画面观测已过期，`noPose` 表示缺少可用的手机姿态。单个条件不能证明整段中断的原因或判断人物是否仍然在场。

[暗光选人对照](tap_contrast.json)与上面的九段分开计分。把同一份已适配的车内视频分别放在清单同级的 `inputs/redFace.mp4` 与 `inputs/redWheel.mp4`，也可用普通硬链接。相同输入按人脸或方向盘，另用 `garage.mp4` 和 `gear.mp4` 核对普通车库人像和纯器材。调试包的 `expectPerson` 只接受布尔值，对照第一次检测记录的 `selected.person`。记录缺失、类型有误或与期望相反都判失败。物体类别通过不表示已经识别出方向盘这一具体零件。正式包没有检测记录，仍检查屏幕位置和清框，需另行目视确认类别。

车内人像按墨镜、头发与上半身标了 7 个位置，覆盖探身、侧转、摘眼镜和拨头发。最后一点为灰尾。划定的位置来自未叠加界面的原始取景区，不含伸开的手和长靴。与九段一样，输入摘要针对已适配视频，清单不包含素材。换画幅、输入时序或长按位置后应重新标注。

### 复核压缩后的正式包

对支持 0.3 取景界面的本地正式包，使用同一份清单和对应 ABI 的 APK。

```sh
python3 tools/video_replay/photoshoot.py app/build/shoots/manifest.json \
  --release --apk app/build/outputs/apk/release/app-arm64-v8a-release.apk
```

脚本仍然只在新建的离线模拟器上运行。它通过可见的首次使用界面进入指定画幅，在中部画面与输入首帧的灰度相关系数超过 0.8 时开始计时，并保存 `first.png`。请用有细节的画面开头。纯色或错位首帧会停止该次比较。正式包与调试包的起点判据不同，不能用两者的时间差推算快门延迟。

没有保存画幅偏好时，Lumi 和回放工具都默认使用 `3:4`。复核全屏取景时加 `--aspect full`，也可用 `--aspect 9:16`。这两个选项只用于 `--release`。回放准备步骤也兼容默认全屏的旧版本。报告中的 `ratio` 取自目标画幅。保留同一个视频输入时，画幅越窄，左右边缘越容易切人。点选位置相对于所选画幅，切换画幅后要核对相同坐标是否仍在目标身上。

| 画幅 | 720 × 1440 屏幕中的取景行 | 1280 × 720 输入中首帧匹配的列 | 此模拟器实测成片 |
| --- | --- | --- | --- |
| 3∶4 | [144, 1104) | [160, 700) | 960 × 1280 |
| 9∶16 | [80, 1360) | [227, 633) | 720 × 1280 |
| 全屏 | [0, 1440) | [250, 610) | 640 × 1280 |

9∶16 的左右参照各向外取整半个像素。脚本按所选画幅检查解码后的宽高比。以上范围仅适用于这台模拟器，换分辨率、方向或相机实现时要重新校准。

调试包的 `checks` 只记录人像复核，`colorChecks` 另记非人像自动成片的最终判断。旧版读取 `color variation`，新版读取 `object accepted`。画面有多种颜色时，原目标区域仍可能失去细节而被拒绝。空列表表示没有这类记录。两者都应与相册核对。多次尝试中可能先拒绝再通过。可用同一段带遮挡的人像，先自然播放，再在快门附近突切到均匀灰场，最后主动按快门拍灰场。注意区分模特被当作物体、已成像后拒绝、从未成像和手动直存。

正式包无须 `run-as`。私有检测样本、临时照片、就绪状态和两类成片校验不可见，相应字段记为 `null`。通过录屏、截图、系统相册和限于当前进程的 `events.log` 交叉检查。`visionWarnings` 命中 MediaPipe 初始化或日志调用栈故障会保留报告并返回非零状态。即使程序仍能拍照也要排查。没有告警时仍须核对实际选人和照片。

如果独立配置的测试包记录了 `LumiCamera: Cloud composition request failed`，报告将其单列为 `cloudRequestFailed`，仍返回非零状态。`fail` 保留其他失败日志，正式包已归入视觉告警的除外。两类错误可能同时发生。旧报告没有该字段时需回查日志。请求失败时端侧仍可能拍到照片，检查相册后再判断成片。脚本本身不配置模型服务。

## 场景与判据

| 场景 | 画面和操作 | 关键检查 |
| --- | --- | --- |
| `exit`、`side` | 同一人从走廊离开，两种裁切 | 在场能选中人物，空景清框，旧主角选项隐藏 |
| `back` | 背对镜头停好再离开，切换对称构图 | 人在时自动拍一次，离场后停止提示摆姿 |
| `turn` | 近景侧头、恢复 | 转头期间仍有框，不能重复拍 |
| `pair` | 两人一起入镜 | 选中合照并发现两位成员，最多一张 |
| `approach` | 走近镜头，站稳后由脚本点快门 | 点按前无新照片，之后恰好一张 |
| `empty` | 没有人的停车场片段 | 不识别人、不触发快门，记录是否选中了普通物体 |
| `replace` | 原人离开、新人进入、再次点离线构图 | 旧框不自动跟到新人，重选后出现新框 |
| `edge`、`dress`、`dark`、`jacket`、`coat` | 边缘人像、不同衣着和离场姿势 | 检查其他片段中是否仍有残框、过期提示或离场误拍 |
| `right`、`left` | 将 `jacket` 的人物放在右侧，再对同一裁切水平镜像 | 人物自行走出边缘时，不能因为跟踪中心越过画面边缘的 5% 区域就一直保留引导 |
| `walk-out`、`back-out` | 将两位人物起步的时机移到自动快门倒计时附近 | 可以在站定时拍一张，不能拍到只剩桌子或边缘残影的照片 |
| `manual-out` | 与 `walk-out` 使用完全相同的视频和对称构图，脚本在第 6.65 秒按下快门 | 即使人物已经在走也要保存一张，不进入自动人像检查 |

除了 `approach` 和 `manual-out`，脚本只开启「到位自动快门」并点按构图，不按快门。未达到就绪条件时允许零张，固定的背影正例必须拍到。成片需要新出现在 Pictures/Lumi、已由 MediaStore 发布且能够解码为竖幅 3:4。检测截图与成片分别计数。

只复测快门时，应同时跑一个站稳正例、两个自动离场和同片手动对照。

```sh
python3 tools/video_replay/replay.py --case back --case walk-out --case back-out --case manual-out
```

这三组快速离场在第 11.2 秒之前就可能产生坏片。脚本还会在第 5.9 至 10.5 秒取样。对它们以及 `back`、`jacket`、`dark` 的实际成片，从输入视频读取第 5 秒的站姿和末尾的空桌，比较相同区域的灰度平均绝对差。自动照片必须更接近站姿，手动照片只记录差值。这项检查只适用于这几段固定机位、已核对过动作时刻的视频，不能通用判断身体是否完整。建议查看相册 JPEG 复核。

`report.json` 的 `photoTimeline` 分别记录按文件名估计的快门提交时间 `submitted` 和第一次看到文件的扫描结束时间 `firstSeenBy`。两者都不能当作曝光时间。设备时钟取 ADB 请求中点，往返耗时记在 `clockSampleSeconds`。查看 `galleryScans` 中各次扫描起止与文件列表，结合原图和人物实际离场时刻复核。脚本最终单独检查相册发布状态。即使照片中人物完整，离场观察窗口内新增文件仍按失败报告。

查看 `report.json` 中的 `photoChecks`（成片与站姿、空桌的差值）和 `portraitChecks`（调试包在保存前的实际检查结果）。`false` 表明已经拍到但没有通过复核。空列表也可能表示拍照前就没有满足条件，或旧包没有此日志。脚本会单独报告已知保存错误和检查结束后留在应用缓存中的临时照片。两种模式都需要确认相册结果。

时间以应用收到首个可分析帧为起点。脚本先用有人的画面检查蓝框，再对照同一视频中已知的空景帧。离场用例要求第 16、18 秒的中央区域灰度平均绝对差不大于 8，且在场帧的差值曾大于 12。取景区内接近蓝框色 `#46A9FF` 的像素达到 100 即视为仍有框，同时检查 UI 文本和第 11.2 秒以后的新增成片。换人场景在再次主动选人前结束误拍观察。这些阈值仅用于这组已标注片段。脚本检查的是离散采样点，不能据此断言每个视频帧的行为。

居中摆姿线稿是浅色虚线，UI 文本和蓝色像素都看不到。脚本按 720 × 960 预览里原版 `CENTER_PORTRAIT` 的头部椭圆取样 360 次，比较线上与内外各 5 像素处的灰度。比两侧均亮超过 16 的点数记作 `poseStrokes`，两个空景时刻中任一次达到 100 即报错。此检查只针对固定居中模板，不能覆盖所有随脸移动的线稿。

## 证据和素材

每轮目录位于 `app/build/video-replay/results/`。查看 `report.json` 的实例错误、首建议耗时、每张截图的时间、蓝色像素、空景差值、照片名和输入哈希。每个场景保留截图、`detected.json`、`detected.jpg` 和实际成片。比较两个版本时，先核对同名场景 `videoSha256` 一致。任一场景失败会返回非零退出码。构建清理会移除这些本地证据。

片源为 Intel 的 [sample-videos 固定版本](https://github.com/intel-iot-devkit/sample-videos/tree/57978890822836f2b4743852f04f62fc511757e4)，按 [CC BY 4.0](https://creativecommons.org/licenses/by/4.0/) 使用。具体文件名及 SHA-256 见 [scenes.py](scenes.py)。视频经截取、静音、裁切或加边、适配相机和转为 24 fps，`left` 另做了水平镜像。尾帧延长以免下一位人物闯入。模拟器截图含 Lumi 界面。原视频与成片都不入库。新增场景时要先人工确认入场、离场和空景时刻。

```sh
python3 -m unittest discover -s tools/video_replay -v
```

## 对照快门和成片时刻

如果成片只剩离场者的一角，用带帧号的 `jacket` 做独立的手动点按对照。默认 18 组回放保持原画面。下面的命令在单独的模拟器中用脚本按三次快门，结果不计入正式回放的相册张数。

```sh
python3 tools/video_replay/timing.py
```

可用 `--apk /本地路径/旧离线调试包.apk` 对比旧版本。输出在 `app/build/video-replay/results/timing-*/`。每次保留点按前的 3 张取景截图和对应 JPEG。`report.json` 记录预览帧号、发起点按及返回的时间、成片帧号和相对预览的秒数 `lagFromPreview`。同一输入的两次测试应核对 `videoSha256`。

视频左侧黑白条编码 24 fps 下的帧号，首尾是亮暗参照，中间 9 位从低位到高位排列。对点按前 3 张截图，取「帧号 ÷ 24 减去截图请求时间」的中位数，估计点按时正在显示的画面。正值表示照片里的动作比点按时更晚。该估计包括模拟相机、ADB 和应用链路的影响，不能解释为 JPEG 保存耗时或真机快门延迟。

这套回放覆盖从 CameraX 取帧、端侧分析、取景提示到自动或手动快门和相册发布。它不验证手机镜头对焦、真实曝光、防抖、手持姿态、厂商相机延迟或云端建议。
