# Keystore 轮换与配置提交顺序

当模型设置保存失败后，旧地址还在但凭据无法读取，分别检查密钥是否仍可用、配置指向哪个 alias，以及持久化提交的返回值。临时 Keystore 错误不能证明密钥永久失效。Android 的 SharedPreferences 即使磁盘提交失败，也可能已修改进程内可见的值。

[ModelConfigStore](../../../app/src/main/java/com/lumi/camera/shotplan/ModelConfigStore.kt) 在同一把锁下更新地址、模型、alias、IV 和密文。历史配置缺少 alias 字段时读取原有密钥。对确认永久失效或已丢失的密钥，先在另一槽写入新配置，提交成功后再退役原 alias。提交失败时恢复先前的内存快照，以免同一进程的下一次保存误删旧密钥。显式清除也先提交配置移除，再删除密钥。

[ModelSettingsSecurityTest](../../../app/src/test/java/com/lumi/camera/shotplan/ModelSettingsSecurityTest.kt) 用可失败的偏好存储和内存密钥验证了旧格式、临时失败、轮换提交失败、清除失败与重启读回。验证覆盖事务顺序，实际设备 TEE 故障未注入。
