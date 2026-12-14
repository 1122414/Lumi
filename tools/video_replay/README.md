# 用视频测试 Lumi 拍照

在仓库根目录执行。首轮会下载并校验所选场景的公开样片，编译离线调试包，启动专用 Android 模拟器，把视频接到后置相机。脚本会点按取景界面，读取 Lumi 产生的检测记录、系统截图和相册 JPEG。结束时关闭本次模拟器，删除临时设备数据。

```sh
python3 tools/video_replay/replay.py
```

只检查走廊离场、背影和换人时，可以缩短回放。

```sh
python3 tools/video_replay/replay.py --case exit --case back --case replace
```

## 运行条件和隔离

- 使用具备 `DebugSampleStore`、`LumiZoom` 首帧日志和离线构图按钮的 Lumi 调试包。当前工作区为 0.3.0。旧版缺少采样时会报错，不能把无记录当成没拍照。
- 使用 Python 3.11+、项目四边比对工具已有的 OpenCV 和 NumPy、带 libx264 的 FFmpeg、curl。Android SDK 需要 platform-tools、Emulator 和 API 36 default 镜像。Gradle 使用本机离线缓存。
- 在 Apple Silicon 上验证了 Android Emulator 37.1.11、`system-images;android-36;default;arm64-v8a`。缺少镜像时使用 `sdkmanager "system-images;android-36;default;arm64-v8a"`。SDK 路径按 `ANDROID_HOME`、`ANDROID_SDK_ROOT`、macOS 默认位置查找。其他架构及模拟器版本需重新核对可见画幅和控件位置。
- 默认选 5584 端口。端口占用时会退出，可用 `--port 5582` 另选空闲端口。建议一次只跑一个模拟器，避免抢占图形资源或共用的模拟网络服务随另一台设备退出。
- 每次生成不同的 AVD 名称，核对模拟器属性和名称后才安装、操作。仅在这台空白设备中预设已完成引导、3:4 画幅和测试权限。后摄使用 [Emulator 的 videofile 参数](https://developer.android.com/studio/run/emulator-commandline)，前摄为模拟图案。不会调用电脑摄像头、连接实体手机或读取原有相册。
- 默认构建临时覆盖模型和网关环境变量，不修改本地配置。应用启动前开启飞行模式并关闭 Wi-Fi 和移动网络。可用 `--apk /本地路径/旧离线调试包.apk` 对同一批素材作版本对照，只使用可信的离线调试包。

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

除 `approach` 外，脚本只开启「到位自动快门」并点按构图，不按快门。未达到就绪条件时允许零张，固定的背影正例必须拍到。成片需要新出现在 Pictures/Lumi、已由 MediaStore 发布且能够解码为竖幅 3:4。检测截图与成片分别计数。

时间以应用收到首个可分析帧为起点。脚本先用有人的画面检查蓝框，再对照同一视频中已知的空景帧。离场用例要求第 16、18 秒的中央区域灰度平均绝对差不大于 8，且在场帧的差值曾大于 12。取景区内接近蓝框色 `#46A9FF` 的像素达到 100 即视为仍有框，同时检查 UI 文本和第 11.2 秒以后的新增成片。换人场景在再次主动选人前结束误拍观察。这些阈值仅用于这组已标注片段。脚本检查的是离散采样点，不能据此断言每个视频帧的行为。

## 证据和素材

每轮目录位于 `app/build/video-replay/results/`。查看 `report.json` 的实例错误、首建议耗时、每张截图的时间、蓝色像素、空景差值、照片名和输入哈希。每个场景保留截图、`detected.json`、`detected.jpg` 和实际成片。比较两个版本时，先核对同名场景 `videoSha256` 一致。任一场景失败会返回非零退出码。构建清理会移除这些本地证据。

片源为 Intel 的 [sample-videos 固定版本](https://github.com/intel-iot-devkit/sample-videos/tree/57978890822836f2b4743852f04f62fc511757e4)，按 [CC BY 4.0](https://creativecommons.org/licenses/by/4.0/) 使用。具体文件名及 SHA-256 见 [scenes.py](scenes.py)。视频经截取、静音、裁切或加边、适配相机和转为 24 fps，`left` 另做了水平镜像。尾帧延长以免下一位人物闯入。模拟器截图含 Lumi 界面。原视频与成片都不入库。新增场景时要先人工确认入场、离场和空景时刻。

```sh
python3 -m unittest discover -s tools/video_replay -v
```

## 对照快门和成片时刻

如果成片只剩离场者的一角，用带帧号的 `jacket` 做独立的手动点按对照。默认 15 组回放保持原画面。下面的命令在单独的模拟器中用脚本按三次快门，结果不计入正式回放的相册张数。

```sh
python3 tools/video_replay/timing.py
```

可用 `--apk /本地路径/旧离线调试包.apk` 对比旧版本。输出在 `app/build/video-replay/results/timing-*/`。每次保留点按前的 3 张取景截图和对应 JPEG。`report.json` 记录预览帧号、发起点按及返回的时间、成片帧号和相对预览的秒数 `lagFromPreview`。同一输入的两次测试应核对 `videoSha256`。

视频左侧黑白条编码 24 fps 下的帧号，首尾是亮暗参照，中间 9 位从低位到高位排列。对点按前 3 张截图，取「帧号 ÷ 24 减去截图请求时间」的中位数，估计点按时正在显示的画面。正值表示照片里的动作比点按时更晚。该估计包括模拟相机、ADB 和应用链路的影响，不能解释为 JPEG 保存耗时或真机快门延迟。

这套回放覆盖从 CameraX 取帧、端侧分析、取景提示到自动或手动快门和相册发布。它不验证手机镜头对焦、真实曝光、防抖、手持姿态、厂商相机延迟或云端建议。
