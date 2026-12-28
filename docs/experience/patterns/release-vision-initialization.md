# 正式包的视觉能力悄悄降级

## 信号与机制

在 0.3.0 同一组实拍里，调试包能识别近景人物，压缩后的正式包却找不到主体。旧正式包仍能正常启动和手动保存 JPEG。筛选当前进程的 `LumiCamera` 告警，发现 `MediaPipe ObjectDetector unavailable`、`MediaPipe PoseLandmarker unavailable` 和点选时的 `Subject segmentation failed`。共同上游是 `Graph.<clinit>` 抛出 `no caller found on the stack`，物体检测可退回 ML Kit，不能用“相机能用”排除故障。

[FluentLogger](https://github.com/google/flogger/blob/flogger-0.6/api/src/main/java/com/google/common/flogger/FluentLogger.java) 初始化依赖[栈中的调用者](https://github.com/google/flogger/blob/flogger-0.6/api/src/main/java/com/google/common/flogger/backend/system/StackBasedCallerFinder.java)。本项目的 Flogger 0.6 字节码从指定深度开始找调用帧。故障包的 R8 映射显示 `findLoggingClass` 被内联到 `forEnclosingClass`，栈不再满足这个假设。仅有混淆类名或类似崩溃报告不足以证明原因。

## 排查与修复

1. 用[实拍回放工具](../../../tools/video_replay/README.md)的 `--release --apk` 跑真正压缩过的安装包。检查应用进程日志、取景截图和实际相册结果。正式包没有调试样本时，按可见预览首帧对齐。
2. 先核对安装包与同次构建的 `app/build/outputs/mapping/release/mapping.txt`。看是否有多个组件共享同一个栈查找错误，检查上述两方法的映射位置。模型文件缺失、普通检测失败或 GPU 回退需要分别诊断。
3. [发布规则](../../../app/proguard-rules.pro)只限制这两个方法的优化，允许重命名。保持 R8 和资源压缩，检查新映射里两方法的调用帧是否独立。同一视频和长按点复测，确认报错消失和原先缺失的能力恢复。
4. 2026-12-15 在 API 36 arm64 离线模拟器中，保持相机逻辑不变，仅更改上述规则。在街头微笑、红衣回场长按、沙发侧倚、沙地点选上重复复现错误，更新后这四例均无原始调用栈异常。原先失败的红衣回场重新框到人物，沙地点选也能保存黑裙模特。此结论限于上述构建和输入。升级依赖、编译器或更换设备时重新验证。

## 切换画幅时进程退出或姿态识别降级

2026-12-28 在 API 36 arm64 上，固定群舞画面，长按中间人，改选左侧，打开再关闭摆姿，3:4 切全屏。两次出现 `SIGBUS / BUS_ADRERR`。一次在 `drishti` 工作线程，另一次在 `OnDevicePoseDetector.prepare` 对应的 `PoseLandmarker.createFromOptions`。后者有两个线程在 22 毫秒内加载同一姿态模型。与 [MediaPipe #6369](https://github.com/google-ai-edge/mediapipe/issues/6369) 的相对路径缓存重写问题吻合，未直接观测文件截断。与上面的正式包混淆问题分开排查。

- [d23a417](../../../app/src/main/java/com/lumi/camera/vision/MediaPipeDetectors.kt) 把模型打包为未压缩资源，按 APK 内的起点和长度为每次加载提供独立的只读映射。核对 APK 内的三个模型均为 `ZIP_STORED` 且字节与源文件相同。切换、重建、预热仍可能重叠。
- 仅改映射后，10 轮画幅往返未退出，却留下 10 次 `ClosedByInterruptException`。中断正在进行的文件映射会关闭通道。取消过期任务的结果，允许运行中的原生操作完成，关闭执行器时跳过尚未开始的预热。参见 [DetectorLifecycleTest](../../../app/src/test/java/com/lumi/camera/vision/DetectorLifecycleTest.kt) 的 `discardObsoleteRequestsWithoutInterruptingAFileReadInsideTheDetector`。
- 同时核对进程连续性、崩溃缓冲区、`LumiCamera` 告警和重选结果。单搜 `FATAL EXCEPTION` 会漏掉原生信号。修正后同一进程完成 10 轮画幅往返和 12 次前后镜头切换，末尾可重新锁定人物，未出现上述模型告警。压力序列在该模拟器验证一次，其他厂商设备待复核。
