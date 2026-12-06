# 构建 Jiangtherapee Cam

## JCam V7.3

`v7.3.0` 使用 Android 版本号 38。N7 原生库使用 `native/n7v5.cpp` 和 `native/n7_dng_raster.hpp` 写入镜头补偿前的线性 RGB，黑电平为 8192，白电平为 65535。`mobile-jsr-sf/n7_dng.py` 使用无损 JPEG 压缩，并将镜头增益表独立写入 `DNGPrivateData`，供机内 JTL 在高光恢复后应用。用 `tools/build_r62.py` 打包，传入下文所列的 libjpeg-turbo 源码和静态库参数。

## JCam V7

标签 `v7.0.0` 对应 JCam V7 源码。发行 APK 复用经验证的 R6.4.3 运行时，包含本标签的 Java、资源、M9 Python 和原生色彩插值实现。`tools/build_r62.py` 可用 R6.4.3 APK 作基础，重新构建时会编译 `native/m9_lut.cpp` 并打包对应的 M9 Python 源码。沿用下节的工具链和依赖。

## JCAMR6.4.3

发布标签 `JCAMR6.4.3` 包含 JTL 导出提速和一瞬多芯片兼容。Android 源码在 `app/src/`，LiteRT 桥接在 `native/n7_litert.cpp`，JTL Python 在 `mobile-jtl/`，N7 Python 在 `mobile-jsr-sf/`。打包入口为 `python -B tools/build_r62.py --help`。

已验证的发行 APK 使用既有 R6.4 运行时的资源和依赖。构建需要 Android 35 工具链、JDK 17、Java 依赖、匹配的 R6 基础 APK、两份 N7 TFLite 模型、原生库与自己的签名密钥。打包入口的输出目录也接收已编译的 `libprism.so` 和 `libJCamN7.so`。模型与第三方运行时随发行 APK 分发。

`--litert-sdk` 使用 LiteRT 2.4.1 的 C 头文件与 Android arm64 库。将对应标签的 `litert/c/` 置于 `include/litert/c/`，并取同一标签的 `litert/build_common/config/build_config_gpu_npu.h` 作为 `include/litert/build_common/build_config.h`。从 Maven 的 `litert`、`litert-gpu`、`litert-npu-runtime-mediatek` 三个 2.4.1 AAR 提取共享库至 `jni/arm64-v8a/`，在 SDK 根目录放入同一标签的 `LICENSE`。APK 同时打包原版 Prior 和供 LiteRT 使用的兼容图。构建需安装 Python 的 `ai-edge-litert`、`flatbuffers` 和 `numpy`，用于等价改写 Prior 的边缘填充算子。

## 构建 code27

本仓库包含 code27 使用的 Android Java 源码、资源和清单，M9 RAW 前后处理 Python/C++ 源码、NPU 图像适配源码，以及实际打包的 JTL Python 模块。

默认构建重编译 Java、资源、共享 RAW 解码适配 `native/base/prism.cpp` 和 `native/m9_lut.cpp`，并打包仓库中可编辑的 M9/JTL Python 文件。共享 RAW 解码适配复用 Prism RAW Android 工作区的原生依赖。模型、Qualcomm SDK、Python 解释器和扩展从对应的公开 APK 复用，逐项 SHA-256 校验。

## 工具

- Python 3.11+（构建入口仅用标准库）。
- JDK 17。
- Android API 35 的 `android.jar`，包含 `aapt2`、`zipalign`、`d8.jar`、`apksigner.jar` 的 Android build-tools。
- Android NDK r29，用于构建 arm64 / API 29 的原生适配。
- 已构建的 Prism RAW Android 工作区和与其对应的 LibRaw 0.22.1 源码。`--prism-deps` 接收包含 `work/native`、`work/neural`、`work/tone` 和 `third_party` 的 Prism RAW 目录，`--libraw-source` 接收 LibRaw 源码根目录。
- JSR‑SF 默认使用本仓库 `mobile-jsr-sf/classic/` 中的 JSR v19.2.1 Classic 2× 模块和参数表。Android Vulkan 运行库和头文件来自 Prism RAW 工作区的 `work/k14`。
- 网络用于首次下载三个固定版本的 Java 编译依赖。已有校验通过的 `.cache/java/*.jar` 会复用。

## 准备运行时

下载 [对应的 code27 APK](https://github.com/y-g-jiang/Jiangtherapee-Cam/releases/download/v0.14.0-instant-code27/JCam-RAW-OffLineM9.apk)。文件应为 365,716,949 字节，SHA-256 为 `778a1c839f75b7916ea0d4f3a0f4ba9652c426e85ff4d72f021293850927787e`。文件放在 Git 工作区以外或忽略目录内，不要提交到仓库。

```powershell
python -B build.py --runtime-apk /path/to/JCam-RAW-OffLineM9.apk --verify-only
```

`source-manifest.json` 记录每项运行时组件的身份。构建脚本只读取下载的 APK，不改变它，不从手机提取个人资料。

## 编译

Windows PowerShell 示例；把路径替换为自己的 SDK/JDK/NDK 位置：

```powershell
$env:JCAM_ANDROID_JAR = '/path/to/android-sdk/platforms/android-35/android.jar'
$env:JCAM_BUILD_TOOLS = '/path/to/android-sdk/build-tools/35.0.0'
$env:JCAM_JDK_BIN = '/path/to/jdk-17/bin'
$env:JCAM_NDK = '/path/to/android-ndk-r29'
python -B build.py --runtime-apk /path/to/JCam-RAW-OffLineM9.apk `
  --prism-deps /path/to/PrismRaw --libraw-source /path/to/LibRaw-0.22.1 `
  --turbojpeg-source /path/to/libjpeg-turbo --turbojpeg-lib /path/to/libturbojpeg.a
```

生成 `build/JCam-code27-unsigned.apk` 和 `build/build-report.json`。也可用同名命令参数传入工具路径；其他桌面系统的工具链选择已写入入口，但本次构建实测平台为 Windows。

JSR-SF 的预览编码和 N7 的 16 位无损 JPEG DNG 使用 [libjpeg-turbo 3.1.4](https://github.com/libjpeg-turbo/libjpeg-turbo/releases/tag/3.1.4)。为 Android arm64 / API 29 配置 CMake，开启 `WITH_SIMD` 和 `ENABLE_STATIC`，关闭 `ENABLE_SHARED`、`WITH_TOOLS` 和 `WITH_TESTS`，构建 `turbojpeg-static` 目标。向 `build.py` 或 `tools/build_r62.py` 传入 `--turbojpeg-source`（解包后的源码目录）及 `--turbojpeg-lib`（生成的 `libturbojpeg.a`）。

This software is based in part on the work of the Independent JPEG Group. The TurboJPEG BSD license is included at `assets/third-party/libjpeg-turbo-LICENSE.md`.

签名时使用自己的密钥：

```powershell
$env:JCAM_SIGN_PASSWORD = '<your signing password>'
python -B build.py --runtime-apk /path/to/JCam-RAW-OffLineM9.apk `
  --prism-deps /path/to/PrismRaw --libraw-source /path/to/LibRaw-0.22.1 `
  --turbojpeg-source /path/to/libjpeg-turbo --turbojpeg-lib /path/to/libturbojpeg.a `
  --keystore /path/to/your.keystore --key-alias your-key
```

仓库不包含任何开发者私钥。你自己的签名不能覆盖开发者已有签名包。预编译运行时中的 SDK 和模型保持各自条款，见 [组件来源](third_party/README.md)。

## 修改入口

| 目录 | 内容 |
| --- | --- |
| `app/src/com/prismraw/camera/` | 相机、图库、滤镜库和 JTL 显影任务 |
| `app/src/org/local/leicainstant/` | 手机一瞬编排与图像准备 |
| `m9/m9_mobile.py` | RAW 黑白位、CFA、阴影网格、DCP、场景参数与 IPE LUT |
| `m9/m9/` | 固定版本 OffLineM9 算法和调校数据 |
| `native/m9_lut.cpp` | 移动端 LUT、RGB 读取、snapshot 暗角 |
| `native/instant_npu/` | 人物分割、风格和48块 Colorfix 的图像适配源码 |
| `mobile-jtl/jtl/` | code27 实际使用的可编辑 JTL Python 模块及声明 |
| `mobile-jsr-sf/` | JSR‑SF 移动端配准、PTC、DNG 封装及随 APK 打包的 Classic 2× 模块 |

构建报告只说明编译和打包成功，不能替代新设备上的相机/显影实测。兼容范围与已知限制见 [COMPATIBILITY.md](docs/COMPATIBILITY.md)。
