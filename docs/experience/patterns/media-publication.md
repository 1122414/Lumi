# 已编码的 JPEG 在 MediaStore 中发布失败

精裁和滤镜曾各自执行一次插入、写流、解除挂起。两条路径都把最后一次调用正常返回当作成功。当供应方返回零行时，UI 仍会拿到成功 URI。相册刷新无法修复这类保存失败。

在 [GalleryJpeg](../../../app/src/main/java/com/lumi/camera/gallery/GalleryJpeg.kt) 中，先在本地 JPEG 写完白名单 EXIF、正立方向和输出尺寸，再插入媒体行。API 29 起，完整复制文件并关闭输出流之后，只有解除挂起影响一行才交付 URI。写入或发布失败仅回滚本次新建的行。API 26–28 没有挂起列，写流结束后即可交付。

[GallerySaveTest](../../../app/src/test/java/com/lumi/camera/gallery/GallerySaveTest.kt) 用受控返回值验证了一次零行、多行、写流异常、发布异常和单行成功。该验证覆盖应用的事务判断。进程在发布前被系统杀死时，应用内回滚无法执行；OEM 供应方清理挂起行的时机和第三方图库可见性仍需真机核对。
