# 正式包的视觉能力悄悄降级

## 信号与机制

在 0.3.0 同一组实拍里，调试包能识别近景人物，压缩后的正式包却找不到主体。旧正式包仍能正常启动和手动保存 JPEG。筛选当前进程的 `LumiCamera` 告警，发现 `MediaPipe ObjectDetector unavailable`、`MediaPipe PoseLandmarker unavailable` 和点选时的 `Subject segmentation failed`。共同上游是 `Graph.<clinit>` 抛出 `no caller found on the stack`，物体检测可退回 ML Kit，不能用“相机能用”排除故障。

[FluentLogger](https://github.com/google/flogger/blob/flogger-0.6/api/src/main/java/com/google/common/flogger/FluentLogger.java) 初始化依赖[栈中的调用者](https://github.com/google/flogger/blob/flogger-0.6/api/src/main/java/com/google/common/flogger/backend/system/StackBasedCallerFinder.java)。本项目的 Flogger 0.6 字节码从指定深度开始找调用帧。故障包的 R8 映射显示 `findLoggingClass` 被内联到 `forEnclosingClass`，栈不再满足这个假设。仅有混淆类名或类似崩溃报告不足以证明原因。

## 排查与修复

1. 用[实拍回放工具](../../../tools/video_replay/README.md)的 `--release --apk` 跑真正压缩过的安装包。检查应用进程日志、取景截图和实际相册结果。正式包没有调试样本时，按可见预览首帧对齐。
2. 先核对安装包与同次构建的 `app/build/outputs/mapping/release/mapping.txt`。看是否有多个组件共享同一个栈查找错误，检查上述两方法的映射位置。模型文件缺失、普通检测失败或 GPU 回退需要分别诊断。
3. [发布规则](../../../app/proguard-rules.pro)只限制这两个方法的优化，允许重命名。保持 R8 和资源压缩，检查新映射里两方法的调用帧是否独立。同一视频和长按点复测，确认报错消失和原先缺失的能力恢复。
4. 2026-12-15 在 API 36 arm64 离线模拟器中，保持相机逻辑不变，仅更改上述规则。在街头微笑、红衣回场长按、沙发侧倚、沙地点选上重复复现错误，更新后这四例均无原始调用栈异常。原先失败的红衣回场重新框到人物，沙地点选也能保存黑裙模特。此结论限于上述构建和输入。升级依赖、编译器或更换设备时重新验证。
