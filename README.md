# Jiangtherapee Cam · JCam

## JCAMR6.4.1

[下载 APK](https://github.com/y-g-jiang/Jiangtherapee-Cam/releases/download/JCAMR6.4.1/JCAMR6.4.1.apk) · [发布说明与 SHA-256](https://github.com/y-g-jiang/Jiangtherapee-Cam/releases/tag/JCAMR6.4.1)

相机提供单帧 DNG 与 JSR N7。JSR N7 连拍 20 张并筛选清晰帧，向相册保存合成 DNG 与 JPEG。右下角滤镜库用于单帧照片，保留一瞬、JTL、绿色黑白和光谱胶片。此版隐藏云端二瞬入口，旧设置若选中了它会回到无滤镜。

此预发布版已在小米 14 上验证。适用于 Android 10+ ARM64，应用内显示 JCAMR6.2（版本码 29）。[R6.4.1 源码与构建说明](BUILD.md#jcamr641)

## code27 历史版本

[下载 JSR‑SF 测试版 APK](https://github.com/y-g-jiang/Jiangtherapee-Cam/releases/download/v0.14.0-jsr-sf-bayer-code27/JCam-code27-signed.apk) · [查看 JSR‑SF 发布说明](https://github.com/y-g-jiang/Jiangtherapee-Cam/releases/tag/v0.14.0-jsr-sf-bayer-code27) · [一瞬 code27 发布页](https://github.com/y-g-jiang/Jiangtherapee-Cam/releases/tag/v0.14.0-instant-code27)

JSR‑SF 默认连拍 10 张，输出 2× Bayer DNG，保留原片的 RGGB、BGGR、GRBG 或 GBRG 排列。启用模式时，顶部菜单提示「请手持拍摄，勿使用三脚架」。倍率色差校正默认开启，高级去伪影默认关闭，开启后保留标准和去伪影两份 DNG。触摸取景画面指定对焦位置，构图线由顶部按钮控制。JSR‑SF 已在小米 14 上实测。

JSR‑SF APK SHA-256：`6ad748d4ebfc748e75ef0f798afa834ed7c7f4b1750f091730cb9c6ce844075c`。

code27 将 OffLineM9 的 RAW 前后处理接入 JCam，提供一瞬、JTL 本地显影及云端二瞬。原始 DNG 保留，5000K 锁定默认开启，云端功能由使用者登录自己的小米账号。

**兼容性**：ARM64 Android 10+，拍摄需 Camera2 RAW。完整新增 RAW 链已在小米 17 Ultra（SM8850）实测，同套 NPU 三网曾在小米 14（SM8650）验证。其他品牌及芯片尚未通过验证，非高通平台不能保证 RAW 一瞬可用；各厂家颜色与速度也不能保证一致。请阅读发布页附件 `COMPATIBILITY.md`。

17 Ultra 热运行处理保存约 3～6 秒，升级后的首次模型准备约 27 秒。预览为近似效果，原厂多帧融合/AI 降噪、动态 AI 色彩矩阵及 UltraHDR 尚未完整复现。

**签名区别**：code27 沿用实测研究版签名，可覆盖同签名研究版；此前公开 `0.14.0-beta` 签名不同，不能直接覆盖。请先备份应用设置等需要保留的数据再安排安装。旧公开内测的应用内更新信号保持原样。

此前一瞬 code27 APK SHA-256：`778a1c839f75b7916ea0d4f3a0f4ba9652c426e85ff4d72f021293850927787e`。


## 源码

仓库可直接查看和修改 Android 客户端与配套源码。code27 的历史版本可从对应 Release 标签下载。

- [Android 相机、图库和三模式界面](app/src/com/prismraw/camera/)
- [M9 RAW 前后处理](m9/) · [原生移动适配](native/) · [JTL Python 实现](mobile-jtl/jtl/)
- [JSR‑SF 移动实现及使用的 Classic 2× 模块](mobile-jsr-sf/)
- [构建说明](BUILD.md) · [运行时与源码身份清单](source-manifest.json) · [组件声明](third_party/README.md)

模型和大型运行时复用此前的一瞬 code27 APK，逐项核对校验值。构建重编译 Java、资源、RAW 和 JSR‑SF 原生适配，并重新打包可编辑的 Python 实现。第三方 SDK、既有原生库和参考 Java 核心依赖按构建文档复用。
