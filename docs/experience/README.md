# Lumi 开发经验

| 机制 | 何时查阅 | 验证状态 |
| --- | --- | --- |
| [正式包的视觉组件初始化失败](patterns/release-vision-initialization.md) | 调试包看得到人，正式包找不到主体、点选失效，仍能手动拍照。 | 已在 API 36 压缩包对照核对栈帧、组件告警、主体框与成片。 |
| [实拍选人、构图跳动与成片核查](patterns/keep-portrait-framing.md) | 近景找不到人、构图跳动、纯色背景仍有框、就绪后没照片，或无法判断模型是否接手。 | JVM 与 API 36 已复核指定样本。0.3.0 另核对了真实模型调用、切换、[重复进度](patterns/portrait-auto-capture.md#区分进度重启和重复出片)和相册。模拟移镜和帧差不能代替真机标定。 |
| [自动人像在成像前离场](patterns/portrait-auto-capture.md) | 取景就绪但拍到半个人、空桌、纯色画面，或加强防误拍后站稳也拍不到。 | JVM 与 API 36 已复核站稳、自然离场、受控突切和手动对照，非真机延迟标定。 |
| [视频回放中的离场残框](patterns/portrait-exit-replay.md) | 人走后仍框住空墙、摆姿卡残留，或新模拟器首轮取景时间偏移。 | JVM 与 API 36 回放已重复核对，画幅和时间参照限于该模拟配置。 |
| [模板外观更新落后于画面旋转](patterns/rotating-template.md) | 局部模板能跟住平移，但缓慢转动相机时突然消失。 | 已在 M1 合成旋转序列验证一次；未做真机标定。 |
| [半像素移动导致弱匹配或模板漂移](patterns/subpixel-template.md) | 慢移时标记消失，或仍显示但不再贴住点击的笔画。 | 两个可独立复现的合成回归；真机误差需用圆环之外的参照核对。 |
| [固定背景掩盖快门前后的局部移动](patterns/framing-motion.md) | 比较照片四边时，仅部分参照在动，整体构图似乎稳定。 | 已验证离线局部位移和横拍两侧标记的裁切、回投；非真机标定。 |
| [人体候选与人脸身份传递](patterns/portrait-lock-evidence.md) | 背影合照建计划失败、线稿跟错人、旧重检把移动主体拉回，或锁定人离场后仍可自动拍。 | JVM 已复核选人、双颊测光、特写最终投影、四向镜像、合照成员、快门身份、300 ms 延迟重检、点选重认、精修交接、多人 AF/AE 区域、间歇采样的脸部反差和换人后的摆姿缓存。真机标定待验证。 |
| [最终可见画幅的坐标](patterns/visible-frame-coordinates.md) | 有裁切时预览暗角改变，或拉平后自动特写切掉脸侧。 | SwiftShader 已验证裁切和无裁切的九点读回，JVM 已验证正负角度拉平后的四角包含。 |
| [JPEG 已写入但 MediaStore 发布失败](patterns/media-publication.md) | 精裁或滤镜返回保存成功，其他图库却找不到新照片。 | 已用 JVM 受控写入和发布结果验证一次；OEM 供应方与进程被杀待真机验证。 |
| [Keystore 轮换与配置提交顺序](patterns/model-key-commit.md) | 保存或清除失败，旧密文仍在但应用找不到对应密钥。 | JVM 故障注入已验证一次，硬件 TEE 待设备验证。 |
| [AAB 和多 ABI APK 的产物校验](patterns/android-release-channels.md) | 混合任务改变 APK 形态或 AAB 的 ABI 清单与直发 APK 不同。 | 已在 AGP 8.10.1 复核分渠道打包与最终文件校验；Play 跨渠道覆盖待实机验证。 |

[待验证：PKX110 静止点选没有持续标记](unresolved.md)（初选拒绝和中途丢失已可区分；原测试画面的具体原因尚未证实）。
