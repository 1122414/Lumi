# 人体候选编号与人脸跟踪编号各自的用途

无脸人体能产生候选和轮廓，却在离线建计划时返回 `UNCONFIRMED_FACE`，应沿候选生成、推荐、轮廓复核三个边界检查检测证据是否随同一实例传递。候选编号只在该批候选内有效。人体框中心可以作为构图锚点，不能用它的编号去匹配 ML Kit 的人脸跟踪编号。

多人重叠时，一个人体框里可能有两张脸。保留检测时与该人体关联的脸框，才能从同一帧取回对应的跟踪编号。线稿在新帧按该编号取真实脸框，丢失后隐藏。前置检测框进入参考坐标时已经镜像，预览映射只做缩放与裁剪；非对称模板只需反射相对脸中心的局部偏移。

已在 JVM 合成场景验证一次。覆盖无脸人体、证据不足、多人重叠、锁定脸离场、坐姿和前置镜像。这里的检测分数和锚点误差未做真机标定。可复核 [PortraitCompositionTest](../../../app/src/test/java/com/lumi/camera/shotplan/PortraitCompositionTest.kt) 与 [PoseSilhouetteLayoutTest](../../../app/src/test/java/com/lumi/camera/shotplan/PoseSilhouetteLayoutTest.kt)。

自动快门也要消费本帧的身份结果。仅对线稿按 ID 过滤，会留下另一条路径：模板仍匹配衣服或背景时，路人可以取得就绪资格。单人已有跟踪 ID 时只接受同一 ID；合照记录初始成员集合，缺员或建组时编号不全就无法确认。无脸人体计划仍使用原有轮廓证据。Android 8/9 的相册授权可能延迟实际快门，授权返回后需再次检查指引实例和当下的就绪状态。

本批在 JVM 合成输入复核了相同位置换人、原人回场、合照成员部分或全部替换，以及模板新鲜但人脸未确认的快门门限。见 [SubjectCandidatesTest](../../../app/src/test/java/com/lumi/camera/shotplan/SubjectCandidatesTest.kt)、[PoseSilhouetteLayoutTest](../../../app/src/test/java/com/lumi/camera/shotplan/PoseSilhouetteLayoutTest.kt) 与 [CaptureReadinessTest](../../../app/src/test/java/com/lumi/camera/camera/CaptureReadinessTest.kt)。这些检查不评估检测器误将同一 ID 分给两个人的概率。

点选编号只在产生它的候选批次内有效。重新取景时先核对几何和姿态，再用同一人脸 ID 或合照成员在新候选中重认。一次点选会使旧步伐、后台重检及其回调失效。测光直接采样已确认的人脸和邻近背景；固定全图网格可能完全错过小脸。对应的 JVM 案例见 [PortraitCompositionTest](../../../app/src/test/java/com/lumi/camera/shotplan/PortraitCompositionTest.kt)、[ViewportAndMeteringTest](../../../app/src/test/java/com/lumi/camera/vision/ViewportAndMeteringTest.kt) 和 [DetectorLifecycleTest](../../../app/src/test/java/com/lumi/camera/vision/DetectorLifecycleTest.kt)。

分析耗时与证据年龄要分别验证。取景时认领的快照在请求期限内仍可生成静态构图；快门在触发时重新检查实时匹配。大跳暂扣只能沿用上次接受的位置和时间。显示可以短暂维持就绪，同一指引的快门锁跨掉帧及云端精修保留。已用 251/500 ms 的合成延迟、15 fps 帧龄抖动和跳变序列做 JVM 验证，未测真机延迟。见 [CaptureReadinessTest](../../../app/src/test/java/com/lumi/camera/camera/CaptureReadinessTest.kt) 和 [SubjectOutlineTest](../../../app/src/test/java/com/lumi/camera/vision/SubjectOutlineTest.kt)。

合照建计划时应逐人核对来源。把两个人体分数取平均会掩盖弱成员，按合照框重新收集所有脸也会把背景路人当成成员。先做脸身一对一分配，再把每人的观测带入合照。两个可信背影可以产生构图建议；缺少完整成员 ID 时继续保留实时快门的身份限制。重叠到同一脸框的两个 tracking ID 也必须分别保留。已用 [RecognitionAccuracyTest](../../../app/src/test/java/com/lumi/camera/shotplan/RecognitionAccuracyTest.kt) 的双背影、弱成员和重合脸框样例验证。

重检的到达时间和取景时间也要分开。先在采集帧位置和尺度上匹配，再把检测残差叠加到当前位移。按原锚点直接清零会抹掉等待期间的真实移动。[RecognitionFrameTest](../../../app/src/test/java/com/lumi/camera/vision/RecognitionFrameTest.kt) 在确定性纹理序列上验证了延迟 300 ms 的回放、同类交叉和过期丢弃。匹配阈值仍需标注实拍样本标定。

同一张锁定脸在拍摄建议里还有两个用途。测光只取其脸内双颊，先剔除饱和像素再取中位数。背景和脸的左右明暗相反时，背景亮点不能单独证明主光方向。特写则先确定最终镜头倍率，再用同一副镜头的逆投影画预览框。按吸附前的理想裁框画框，会在吸附后改变额头位置。

[PhaseBCompositionTest](../../../app/src/test/java/com/lumi/camera/shotplan/PhaseBCompositionTest.kt) 已用锁定脸与旁人交换顺序、贴顶脸吸附 3×、暗环境中的背光脸，以及四向前后摄坐标往返复核。构图、脸部朝向和左右测光在成片坐标计算，IMU 投影和跟踪保留预览坐标。在两者之间变换时，预览已有的前置镜像必须保留。合成用例可验证几何与规则，不能衡量 ML Kit 在真实弱光下的角度误差。

Round 7 的两种编号有不同的有效期。静物按钮可以保留一秒以上；点选时把旧种子投影到新检测帧，按类别及几何唯一关联，并在安装计划前核对新证据的 250 ms 时效。同批云端精修可以通过已选候选 ID 换算实时位移。换对象时两个追踪器并行工作，直到新对象提供所属帧的证据。特写另存瞄准点在锁定脸框内的归一化坐标，使用观测该脸时的姿态重算目标。JVM 已验证静物歧义不切换、不同对象不继承位移，以及特写脸横移和缩放。见 [Round7Wave1TrackingTest](../../../app/src/test/java/com/lumi/camera/vision/Round7Wave1TrackingTest.kt) 与 [Round7Wave1GuidanceTest](../../../app/src/test/java/com/lumi/camera/guidance/Round7Wave1GuidanceTest.kt)。真实检测延迟和 ID 重用仍需设备样本。

同一组脸有两种不同的测量单元。合照宽度可以用外包框估计，AF/AE 区域则要按成员提交。用两张分居画面左右的脸和中间亮窗检查最终区域，再交换检测顺序和两人的位置，能区分按 tracking ID 选人与按位置选人。亮度反差应记录实测帧的身份和采集时间。一次实测为零应覆盖旧值，跳过检测的帧不能延长旧值有效期。已在 JVM 复核 [分区测光](../../../app/src/test/java/com/lumi/camera/camera/Round7Wave2ExposureAndMeteringTest.kt) 与 [连续十轮间歇检测](../../../app/src/test/java/com/lumi/camera/filter/Round7Wave2FilterTest.kt)。区域选择已验证，HAL 实际对焦与测光效果仍待实拍。

摆姿图片上的人物标记、网络回包和屏幕上可读的缓存需要共享同一次选人身份。即使云端返回前后镜头、机位和人群类别完全一致，也要用同一组跟踪 ID 和选人代次验证缓存。用两个不同动作分别检查迟到回复和已经显示的线稿，再移除请求帧中的指定人，确认等待期间没有发送旁人的图。[摆姿与裁切回归](../../../app/src/test/java/com/lumi/camera/shotplan/Round7Wave2PoseAndRecropTest.kt) 已在 JVM 验证这些时序。
