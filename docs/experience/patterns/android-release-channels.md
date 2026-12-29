# 从最终产物检查 AAB 和多 ABI APK

在 Lumi 使用的 AGP 8.10.1 中，三个 ABI 的 APK 有各自的 Manifest。实验中保持 ABI splits 开启并同时执行 assembleRelease 与 bundleRelease，任务图预检成功，实际 buildReleasePreBundle 却在选择唯一产物时失败。反过来，只要出现 bundle 参数就关闭 splits，也会悄悄改变同次命令的 APK 输出。

[构建配置](../../../app/build.gradle.kts) 继续禁止在同一个任务图内混合打包。POSIX [gradlew](../../../gradlew) 收到同时包含两个发布目标的全限定 app 任务列表时，自动先执行 APK 图，再执行 AAB 图。有 Gradle 命令行选项时，仍应分开调用。两个渠道共享基础版本码区间。AAB 还包含完整的 32 位 x86 原生库，直发端只生成 armeabi-v7a、arm64-v8a 和 x86_64 三个 APK。对两个渠道使用同一份 ABI 数量断言会误拒可发布的 AAB。

本项目先分别执行 assembleRelease 和 bundleRelease，再执行 verifyReleaseArtifacts 核对实际签名、版本、包名与 ABI。小版本升级时，新区间的起始码应高于上一版所有渠道的最高码。当前验收范围为本地证书签名的产物，Play 重新签名和实际覆盖安装需要独立验证。

校验任务也需要显式声明在打包结束后运行。Phase B 验收中观察到，若仅把任务名列在命令末尾，Gradle 可以在生成新 AAB 前检查磁盘上旧的同名文件。使用 `mustRunAfter` 排序即可保留单独核验现有文件的能力；验收日志应显示先完成 `bundleRelease`，再打印四个产物的校验结果。

Round 7 Wave 2 用同一条六任务命令复核了该顺序。两个任务图均成功，末尾的校验逐一确认 0.3.0 三个 APK 的版本码 91、92、93 和 AAB 的版本码 90，证书与各自的 ABI 清单均通过。
