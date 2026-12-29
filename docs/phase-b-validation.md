# Phase B 构图与建议验收

2026-12-09，在当前工作树执行。原有 343 项测试文件未改，新增 [PhaseBCompositionTest](../app/src/test/java/com/lumi/camera/shotplan/PhaseBCompositionTest.kt) 的 17 项 JVM 回归。下列“修前”区分审计中已经复现的反例和由源码推导的结果。

## 改动与取舍

| ID | 问题与修前证据 | 改动及预期行为 | 未修风险／改动取舍 | 状态 |
| --- | --- | --- | --- | --- |
| B1 | 审计复现同高框共用中心、对角目标跨中线突跳；按几何推导，强拉全身眼线会裁脚 | 成片坐标内按景别求解，保护锁定脸、身体与成员外界，和 KEEP 比较。允许静物轮廓重心和可信水平线参与 | 裁掉头脚／不可行时会保持原构图 | 通过 |
| B2 | 审计复现 KEEP 放大到 1.04H、贴顶脸在特写中投到负坐标、相邻宽度给出不同档位 | 用最终机位和焦段投影四角，按吸附后的镜头反算框；显示及点击建议时复查当前尺度 | 引导框与成片不符／靠近边界时可能少推一个焦段 | 通过 |
| B3 | 审计复现水平横拍误报调平；检测和 JPEG 旋转不一致由源码确认 | 同帧冻结成片方向。检测、JPEG、候选和方向建议共享旋转，云框返回预览，水平判断使用有效横滚角 | 左右上下错置／改变持机方向后旧构图需要重新推荐 | 通过 |
| B4 | 空背景自由框可通过解析，再以矩形兜底，流程由审计源码确认 | 在建计划时区分分割前景与矩形兜底。自由框需有包含种子的连通域或独立检测支持，失败时保留离线计划或提示点选 | 错认背景／无法分割且无检测的真实主角也会被暂缓确认 | 通过 |
| B5 | 固定位置、只改变脸的朝向，旧选侧公式不变（推导） | 用照片坐标内的头部朝向选前方留白，弱证据结合左右背景纹理和原位置；同一对象的自动选侧设有滞回，显式三分侧优先 | 反向留白／头部朝向仅是视线代理，低头时降低权重 | 通过 |
| B6 | 审计复现背景霓虹误导光向、普通暗光遮蔽脸部逆光 | 对锁定脸双颊取去饱和中位数；分别记录环境暗光、脸与背景反差和双颊差，冲突时不发侧光口令 | 错误转脸或曝光提示／样本不足时少给方向结论 | 通过 |
| B7 | 审计确认两个 prompt 枚举不一致、主请求重复索要摆姿、改选后残留旧步伐 | 同一枚举按现场和模式裁剪，主请求仅索要一条建议；独立摆姿、曝光、滤镜和参考模式分开。改选时刷新理由并清除相关指令 | 文案与绿环矛盾／改写后可能暂时无额外建议 | 通过 |
| B8 | 审计复现咖啡切类和小人像扣分；衣纹进入背景统计、首条建议未按严重度选择由源码确认 | 使用选中主体和最终构图意图，排除主体及跨入主体的梯度采样；每条扣分携带其可执行建议 | 误导下一张拍摄／主体框很大时可能没有足够背景样本 | 通过 |

## 定量回归

下表各行的实际结果来自同一次完整构建。测试名以对应的 `b1` 至 `b8` 开头。

| ID | 任务与输入 | 修前结果及依据 | 通过条件 | 实际结果 |
| --- | --- | --- | --- | --- |
| B1 | 六种景别，中心从 .490 扫到 .510，每次比较相距 .002 的输入；另测水平线与重复条纹 | 审计已复现 .499 → .501 时目标从 (.35,.38) 跳至 (.65,.62) | 可行特写、半身眼线在 .30–.38；全身和合照头脚不出框；目标跳变 ≤.03 | 3 项通过，所有扫描点和景别满足断言 |
| B2 | .30×.52 的 KEEP+2×，宽度 .279 至 .282，贴顶双脸交换顺序，以及人物靠近至 1.65 倍 | 审计已复现 1.04H、特写额头投到 −.0248、.280/.281 断档 | 禁止不可行档；相邻可行宽度均选 2×；锁定脸留在画内，3× 框四角外界误差 <.02；走近后撤回不安全焦段 | 3 项通过 |
| B3 | 四个物理朝向 × 前后摄；非中心标记、像素网格、眼脚与云端自由框 | 水平横拍误报已复现；侧躺模型输入由源码确认 | 8 组合误发调平 0 次；坐标误差 ≤1 源像素；检测图和云框往返一致 | 2 项通过 |
| B4 | 编号 0 和无候选两条路径，分别注入空分割、无关检测、同框检测和包含种子的前景 | 无独立证据的几何框仍可能晋升（旧路径推导） | 空背景晋升 0 次；两种有效证据均可通过，种子不在前景时拒绝 | 1 项通过，覆盖两条协议路径 |
| B5 | 左右转头、镜像、低头、弱置信、左右不对称纹理、连续中性噪声与显式右三分 | 只改变 yaw 不改变旧自动选侧（推导） | 可行时前方净空多 ≥.10W；镜像对称；弱证据选空旷侧，噪声无翻转；显式选侧保持 | 2 项通过 |
| B6 | 饱和点、脸左亮而右背景霓虹、mean=51 且 diff=−40、交换旁人顺序 | 错报右光、只报暗光已由审计复现 | 双颊中位数 130/118；冲突无侧向断言；同时保留逆光与暗光；锁定脸结论不随排序改变 | 2 项通过 |
| B7 | 7 种预设 × 2 种候选状态 × 曝光、滤镜、参考图开关，共 112 种组合；另测贴边右三分及无脚证据的显高请求 | 枚举不一致、旧动作残留已由审计确认 | 枚举均可解析，按功能附字段，该矩阵中每个主 prompt <900 字符；两种改选均清除冲突动作 | 2 项通过 |
| B8 | 咖啡 1×/1.16×、面积 .042 的人物、两种环境人像意图、只替换衣服纹理、多项扣分并存 | 切类、主体偏小 −16 已由审计复现；首条建议取插入顺序（推导） | 咖啡保持静物；环境人像无偏小扣分或 2× 提示；背景杂乱度变化 ≤.000001；首条建议对应 26 分倾斜扣分 | 2 项通过 |

## 构建与产物

```sh
export JAVA_HOME="/Applications/Android Studio.app/Contents/jbr/Contents/Home"
./gradlew :app:testDebugUnitTest :app:assembleDebug :app:lintDebug :app:assembleRelease :app:bundleRelease :app:verifyReleaseArtifacts
```

- 360 项测试全部通过，失败、错误、跳过均为 0。Debug Lint 报告为 0 错误、55 警告。Debug 和 Release 均完成构建。
- 指定命令通过 POSIX wrapper 顺序执行 ABI APK 与 AAB 两个任务图。`verifyReleaseArtifacts` 在新 AAB 打包完成后运行。
- 0.3.0 的 armeabi-v7a、arm64-v8a、x86_64 APK 版本码依次为 91、92、93，AAB 为 90。四个文件均通过实际包名、版本、ABI 和签名校验。
- ADB 未连接真机。没有进行标注实拍同图盲评或线上 VLM 延迟对照。以上结果验证几何与程序行为，不提供识别召回率、审美胜率或线上 P95。

## 改动文件

以下 Kotlin 文件位于 `app/src/main/java/com/lumi/camera/`。

| 路径 | 文件 |
| --- | --- |
| `shotplan/` | `CompositionChoice.kt`、`FramingGeometry.kt`、`OnDeviceCompositionAdvisor.kt`、`Recommendation.kt`、`RememberedComposition.kt`、`SelectedSubject.kt`、`ChatProtocol.kt`、`VisionChat.kt`、`CompositionDiagnostic.kt`、`AestheticEvaluation.kt` |
| `vision/` | `CaptureAxes.kt`、`CloseupFraming.kt`、`CompositionAnalyzer.kt`、`FaceMetering.kt`、`ForegroundMask.kt`、`LightFinder.kt`、`PostShotRecrop.kt`、`RecommendationFrame.kt`、`SubjectOutline.kt`、`SubjectPixels.kt` |
| `camera/`、`guidance/` | `CameraSession.kt`、`ParallaxStepGuidance.kt` |
| 构建与测试 | 根目录 `gradlew`、`app/build.gradle.kts`、[PhaseBCompositionTest.kt](../app/src/test/java/com/lumi/camera/shotplan/PhaseBCompositionTest.kt) |
| 文档 | 本文、[经验索引](experience/README.md)、[人物锁定与测光](experience/patterns/portrait-lock-evidence.md)、[发布渠道与校验顺序](experience/patterns/android-release-channels.md) |
