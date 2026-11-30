# Jiangtherapee Cam · JCam

[下载最新一瞬测试版 code27](https://github.com/y-g-jiang/Jiangtherapee-Cam/releases/download/v0.14.0-instant-code27/JCam-RAW-OffLineM9.apk) · [查看发布说明](https://github.com/y-g-jiang/Jiangtherapee-Cam/releases/tag/v0.14.0-instant-code27) · [此前公开内测 0.14.0-beta](https://github.com/y-g-jiang/Jiangtherapee-Cam/releases/tag/v0.14.0-beta)

code27 将 OffLineM9 的 RAW 前后处理接入 JCam，提供一瞬、JTL 本地显影及云端二瞬。原始 DNG 保留，5000K 锁定默认开启，云端功能由使用者登录自己的小米账号。

**兼容性**：ARM64 Android 10+，拍摄需 Camera2 RAW。完整新增 RAW 链已在小米 17 Ultra（SM8850）实测，同套 NPU 三网曾在小米 14（SM8650）验证。其他品牌及芯片尚未通过验证，非高通平台不能保证 RAW 一瞬可用；各厂家颜色与速度也不能保证一致。请阅读发布页附件 `COMPATIBILITY.md`。

17 Ultra 热运行处理保存约 3～6 秒，升级后的首次模型准备约 27 秒。预览为近似效果，原厂多帧融合/AI 降噪、动态 AI 色彩矩阵及 UltraHDR 尚未完整复现。

**签名区别**：code27 沿用实测研究版签名，可覆盖同签名研究版；此前公开 `0.14.0-beta` 签名不同，不能直接覆盖。请先备份应用设置等需要保留的数据再安排安装。旧公开内测的应用内更新信号保持原样。

APK SHA-256：`778a1c839f75b7916ea0d4f3a0f4ba9652c426e85ff4d72f021293850927787e`。
