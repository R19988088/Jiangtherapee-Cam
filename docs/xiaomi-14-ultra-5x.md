# 5× 镜头与 5 帧连拍（Xiaomi 14 Ultra 验证版）

基线：`v7.3.0`（e26d504）。只改四处 Java，外加一个打包脚本。

## 底座版本（不要混用）

- 仓库 `main` 在本次提交前的 `e26d504` 就是官方 v7.3.0 的发布提交；自编 dex 与
  `JCam-V7.3.apk` 中 572 个 `com.prismraw.camera.*` 类一一对应。
- 打包必须用官方 `JCam-V7.3.apk`（versionCode 38 / versionName 7.3.0，
  SHA-256 `2ab5ff562286b7c50a1cb9812960c06dd09dbee5d204dbd324e989287aad261a`）。
  它的 assets 414.2 MB、lib 341.0 MB，是色彩/降噪/显影正确的那一套；
  此前 367 MB 的开发包用的是 0.14 测试版（code27）的 assets/libs，颜色会偏，已废弃。
- `build_dev.py` 会校验底座 SHA-256，不匹配直接退出。

## 改动

1. `CameraCatalog.discover()`
   - 公开相机列表之外，探测 `0..11` 号隐藏 id；能取到合法 `LENS_FACING` 的就纳入（取不到会抛异常，直接跳过）。
     本机补出 `2`(23mm)、`3`(12mm)、`4`(74mm)、`5`(117mm)、`6`/`9`(逻辑组)。
   - 按等效焦距 ±0.6mm 去重，`0/2/6/9` 合并成一个 23mm 按钮。
2. `JsrSfBurst.FRAME_COUNT` 10 → 5：快门只拍 5 张。
3. `MainActivity`：新增 `JSR_SF` 采集模式，左上角菜单项为「JSR-SF 连拍 · 5 张」；
   快门直接调用 `CameraEngine.captureJsrSf()`，连拍期间禁用快门，结束后自动复位。
   倍率色差校正 / 高级去伪影读取原有的 `jsrSfTca`、`jsrSfArtifact` 偏好。
4. `JsrSfProcessor`
   - `job.json` 写入 `frameCount`。
   - 随包发布的 `libJCamJsrSf.so` 只接受 **10 个输入槽**（`count == 10` 是硬校验），
     所以 5 帧采集后按 `i % 5` 补齐到 10 个 DNG 再送融合；实际曝光仍是 5 张，处理时间与 10 帧一致。

## 打包

`build_dev.py`：javac（87 文件）→ d8 → aapt2 → 用官方 `JCam-V7.3.apk` 的 assets/libs 组装
→ 就地改写 `assets/jsr-sf-runtime.zip` 里的 `run.py`（按 `job.json` 的 `frameCount` 取帧）
→ zipalign → debug 签名。产物包名 `com.jcam.camera.dev`，可与官方 `com.jcam.camera.beta` 并存。

依赖：JDK 17、build-tools 35、`~/Downloads/JCam-V7.3.apk`、`~/.android/debug.keystore`。

## 已实测

- 镜头条：`12 mm / 23 mm / 74 mm / 117 mm / 前置 1`。
- 117 mm 出片：4096×3072 DNG，EXIF `FocalLength 19.4 mm`、`FocalLengthIn35mmFilm 120`、`F2.5`。
- 5 帧连拍：快门连拍 5 张，融合走 10 槽补齐。

## N7 是什么

N7 是 JCam 自带的神经 RAW 管线（N7 V5，权重名 `N7-N20 Fast-steered EMA 5600`）：
连拍一簇 RAW（默认 20 帧）→ 帧筛选/配准 → 在高通 NPU（QNN TFLite delegate）上做去噪与去马赛克
→ 输出 2× 线性 DNG + JPEG。Java 层是 `N7Job`、`N7Htp`、`N7LiteRt`、`N7Sharpness`。

## 左上角 N7 帧数控件

- 固定在取景框左上角，宽度为屏幕 1/4；标题 `N7`，下面 `− / 数字 / +` 三个可点块。
- 点标题切换/进入 N7 模式；`+`/`−` 调整帧数，N7 范围 2–20，JSR-SF 范围 2–10，写回
  `preferences`（`n7Frames` / `jsrSfFrames`），下次启动保留；拍摄/合成期间禁用。
- N7 帧数直接决定 `JsrSfBurst.N7_FRAME_COUNT`；JSR-SF 仍按 10 槽补齐逻辑融合。

## 滤镜库闪退修复

开发包之前没有把 `com.qualcomm.qti.QnnDelegate` 打进 `classes.dex`，进入
`FilterLibraryActivity` 时 `InstantNpuRuntime.<clinit>` 抛 `NoClassDefFoundError` 闪退。
`build_dev.py` 的 d8 现在把 `litert.jar`、`litert-api.jar`、`qnn-litert-delegate.jar`
作为 program inputs 一起 dex，复现路径（开 N7 → 开滤镜库 → 关 N7）不再崩溃。

## 16 KB 页对齐

- 打包的 zipalign 从 `-p 4` 改为 `-P 16`，`zipalign -c -P 16 4` 校验通过。
- 机器本身页大小是 4096，系统弹的「16 KB 对齐」提示只是兼容性预告，不影响运行；
  官方 V7.3 里仍有 26 个上游 .so（libjtlmod0xx、libfreetype 等）ELF 段对齐是 0x1000，
  要彻底消掉只能重编这些库，没必要。弹窗点「不再显示」即可。

## JSR-SF 菜单可选性

- 原菜单用运行时 `engine.jsrSfAvailable` 判断，切镜头/重连窗口期该值为 false，
  `JSR-SF 连拍` 会被灰掉；现在改为按镜头静态能力 `CameraCatalog.supportsBurst()` 判断，
  5×（camera 5，MANUAL_SENSOR/BURST/RAW 4096×3072）也能选中。
- 实测：5 帧 JSR-SF 融合成功，产出 `JCam_JSR_SF_20261207_114929_472_2x.dng`（10 槽补齐逻辑生效）。

## 连拍帧数的真实范围

- JSR-SF：内核 `jsr_sf_vulkan.cpp` 要求输入正好 10 帧，Java 用 10 槽按 `i % N` 补齐，
  所以界面可以 1–10 自由调；超过 10 需要重编 Vulkan 库。
- N7：`libJCamN7.so` 的校验是 `(count - 8) <= 0x98 且 count % 8 == 0`
  （反汇编 0xe354–0xe378），即帧数必须是 8 的倍数、最小 8。20 这种值会被拒绝。
  界面因此按 8 / 16 / 24 步进，默认 8；再大受内存和临时空间限制。

## 16 KB 兼容性弹窗与 debuggable

- 官方 V7.3 本身也有 22 个 4 KB ELF 库（libjtlmod046/050…068、libfreetype、libopencv_java4），
  它们的 PT_LOAD `vaddr - offset` 不是 0x4000 同余，不能只改 `p_align`，必须重编才有真正的 16 KB 对齐。
- 官方包不弹窗，是因为它不是 debuggable；之前 dev 包为了 adb run-as 开了 `android:debuggable="true"`，
  系统对可调试包强制做 ELF 检查并弹框。去掉这个标志后与官方发布包一致，弹窗不再出现。
- 这不是隐藏问题：4 KB 库在页大小 4096 的设备上运行正常；只有未来 16 KB 页设备才需要上游重编这些库。

## JSR-SF 为什么 1 帧也不快

- `JsrSfProcessor.merge()` 固定生成 10 个槽位（不足按 `i % captured` 复制），
  `job.json` 的 `frameCount` 恒为 10；Vulkan 内核也只接受 10 帧。
- 所以 1 帧减少的只是拍摄时间，融合阶段仍是完整的 10 帧负载，耗时基本不变。
- 若要 1 帧真正快，只能绕过融合直接存单帧 DNG（输出不再是 2×）。

## JSR-SF 固定 10 帧

- 界面不再提供 JSR-SF 的帧数调节，固定 10；10 帧正好命中 `direct` 路径，
  不再复制 10 份 DNG，融合前的准备阶段也更快。
- N7 的 dock 仍保留，JSR-SF 模式下隐藏 dock。

## 相册查看页状态栏透明

- targetSdk 35 在 Android 15+ 强制 edge-to-edge，`setStatusBarColor()` 失效，
  `stage` 的图片会画到状态栏下面。
- `GalleryViewerActivity` 在 `stage` 之上加了一条黑色 `statusScrim`，高度取
  `systemBars().top`，把状态栏区域盖住；底部和左右 inset 逻辑不变。
- 顶部日期/计数条自身不再绘制 `0xee000000 → 透明` 的整幅渐变遮罩，标题、时间、
  计数改用 `setShadowLayer` 的局部文字投影，避免照片顶部被一层暗幕压住。

## JSR-SF 屏蔽与 JPG 合成调节

- 采集模式菜单只保留单帧 DNG、N7（以及 SuperRAW），`availableMode()` 不再接受 JSR-SF；
  旧会话或 Intent 里的 JSR-SF 会回落到 N7。JSR-SF 代码仍保留，方便以后重新启用。
- N7 dock 右上角的 `JPG` 打开「JPG 合成」：对比、高光、阴影、彩色降噪、亮度降噪、暗角六项。
- 单帧（包括「无滤镜」）和 N7 共用同一组参数；单帧在 `RawRenderPipeline` 的
  `renderCapture` 之后处理，N7 在 `N7Job` 的 native 预览位图之后处理。
- 降噪是 3×3 可分离的 Y/CbCr 近似：彩色降噪只模糊 R-G / B-G，亮度降噪只模糊 G，
  并按局部差值做边缘保护；0 表示关闭，不增加处理时间。
- 暗角按归一化半径做平滑衰减，中心不动、四角压暗；0 表示关闭。
- 原生 `n7::Preview` 的固定 DC-S5M2X 曲线已替换为中性 sRGB：`libprism.so` 与 `libJCamN7.so` 的 49 点输出表在 `build_dev.py` 打包时同步替换，`native/n7_preview.hpp` 也已改为同一组中性节点；JPG 色调调节不再叠加在固定 S 曲线上。
- 相机主界面顶部的取景参数条与底部 Support Me 条已移除；支持入口仍在其它页面保留。
- 默认值：对比 -10、高光 -15、阴影 +10、彩色降噪 0、亮度降噪 0、暗角 0；「归零」把六项全部设为 0。

## RAW 方向与相册旋转锁定

- `MainActivity` 在原有加速度计 `OrientationEventListener` 之外注册 `TYPE_GAME_ROTATION_VECTOR`（无则回退 `TYPE_ROTATION_VECTOR`）。当屏幕法线与重力夹角小于约 35°（`abs(R[2][2])>0.82`）时判定为平放，改用旋转矢量的 yaw 增量量化到 90°，叠加上一次非平放时的 `deviceDegrees`，因此桌面俯拍绕竖轴旋转后 DNG 的 EXIF orientation 会跟随实际方向。
- 平放期间用 `flatNow` 门控，屏蔽 `OrientationEventListener` 的 `deviceDegrees` 回写，避免它用失效的加速度计角度覆盖 yaw 结果；离开平放状态后自动恢复。
- `GalleryViewerActivity` 读取 `Settings.System.ACCELEROMETER_ROTATION`：系统旋转锁定关闭时用 `SCREEN_ORIENTATION_USER` 跟随传感器；锁定开启时用 `SCREEN_ORIENTATION_LOCKED` 固定当前方向，不再自行旋转。
## 一瞬处理的分段诊断

- 每次成功的一瞬处理落一份 `Download/JCam/jcam-instant-<时间戳>.json`，快速通道失败时落 `jcam-instant-failed-*`。
  内容包含设备、引擎（NPU/GPU/CPU）、请求后端、自动回落原因、各阶段秒数、NPU 模型缓存状态，以及
  `native-stages.json`（分割/风格/Colorfix 推理秒数、每块 Colorfix 的最小/中位/最大耗时）。
- 成片提示也带引擎：`一瞬已保存 · 2.7 秒 · NPU`，不再需要猜当前跑在哪。
- NPU 空闲回收从 120 秒放宽到 600 秒，连续调片不用每次重付模型加载。

实测（SM8650，sdk 37，1309×1080 JPG，high 预设，模型已缓存）：

| 阶段 | 秒 | 占比 |
| --- | --- | --- |
| 读入 | 0.012 | 0.4% |
| 解码+缩放+补边 | 0.220 | 8% |
| 分割推理 | 0.002 | 0.1% |
| 风格推理 | 0.141 | 5% |
| Colorfix 48 块 | 1.510 | 57% |
| 原生搬运+JPEG | 0.634 | 24% |
| 片尾 LUT | 0.069 | 3% |
| 存盘 | 0.059 | 2% |
| 合计 | 2.667 | |

- Colorfix 每块 544×544，中位 31.4 ms（最小 29.8、最大 37.1），48 块几乎完全串行，且耗时分布极窄，
  说明是每块固定的图执行开销加上模型本身，不是 CPU 在算。
- 三个推理全部走 `htp`，`automaticFallback` 为空，`modelsReused=true`：NPU 已经是主力。
- 剩下的 CPU 部分是原生桥的 544×544 输入拼装/回贴与 JPEG 编码（约 13 ms/块），
  以及解码缩放；前者在 `libPortableNpuBridge.so` 里，Java 层改不动。
- 输出分辨率固定 4096×3072，与实际输入大小无关，所以小块图也要付满 48 块的成本。

## 一瞬低配链（17³ LUT，0.46 秒）

完整链的三段推理在 4096×3072 输出下固定要付 2.3 秒左右，其中 Colorfix 48 块占 57%，且每块耗时分布极窄，
说明是图执行次数决定的，不是算力不够。想再快，只能换一条更简单的链。

新增 `LutInstant.java`：取景器已经在用的那张 17³ LUT（`assets/instant-preview/high.png` / `low.png`）
按三线性插值直接铺到全分辨率，跳过分割、风格、Colorfix 三段推理，输出仍是 4096×3072，JPEG 95。

实测（同一张 1309×1080 JPG，日光）：

| 阶段 | 秒 |
|---|---|
| 读入 | 0.008 |
| 解码 + 缩放到 4096×3072 + LUT + JPEG | 0.400 |
| 存盘 | 0.052 |
| 合计 | **0.460** |

比完整链快 5.8 倍，代价是没有分割/风格层的局部调色，观感对齐取景器预览而不是完整成片。
滤镜库「一瞬」栏新增「低配 LUT · 快」按钮，走 `preset=high-lut|low-lut` 分支（`InstantService.renderLut`）。
RAW 不支持这条链（`BitmapFactory` 解不了 DNG），会明确提示改用完整版。

## N7「下一张」24 秒的真实分布

`N7Job` 现在也把分段耗时落到 `Download/JCam/jcam-n7-<时间戳>.json`。一次 8 帧、输出 6144×8192：

| 阶段 | 秒 | 说明 |
|---|---|---|
| NPU prior（48 块） | 9.60 | 单块约 200 ms，真正的算力大头 |
| DNG 收尾 | 3.31 | 写出 140 MB DNG |
| 帧检查 | 2.67 | 8 帧 f32/u16 读入与校验 |
| 对齐注册 | 2.65 | ARM NEON，8 帧 |
| JPEG（含六项调节） | 1.98 | 50 MP 上的 Java 循环 + 编码 |
| RAW 解码 | 1.76 | 8 帧 |
| OpenCL 渲染 | 1.14 | |
| 其他（发布、特征、DNG 栅格） | ~0.95 | |
| 合计 | **24.06** | `networkBackend=Qualcomm HTP`，`lookaheadWaitMs=0.35` 说明重叠已经生效 |

结论：NPU 只占 40%，剩下 14 秒是解码、对齐、帧校验、50 MP 的 Java 调节与 140 MB DNG 写入。
减少帧数或按需跳过 DNG，比继续压 NPU 更划算。

## N7：DNG 开关与推理后端开关

「偏好设置 → N7 连拍」新增两项：

- **保留 N7 的 DNG**：默认关闭。关闭时 N7 只写 JPEG，不再起 DNG 打包进程。实测 24.06 秒 → 22.80 秒，
  `dngFinalizeMs` 从 3.31 秒降到 0，`dngBytes` 为 0；少写 140 MB。
- **N7 推理后端**：自动 / HTP / GPU / CPU 循环切换，重开应用生效。只改探测顺序，失败仍按原链回退。

## 推理后端实测：HTP 仍是最快

同一场景、8 帧、6144×8192、DNG 关闭：

| 阶段 | HTP | LiteRT GPU |
|---|---|---|
| prior（48 次） | 9.97 | 10.97 |
| frameCheck | 2.54 | 2.82 |
| 对齐注册 | 3.17 | 2.91 |
| JPEG | 3.36 | 2.24 |
| 合计 | 22.80 | 22.86 |

GPU 在 prior 上反而慢约 1 秒，说明这条图更适合 HTP 的定点/矩阵单元；后端选择不是提速杠杆。

## prior 这 9.6 秒到底是什么

单次 prior 的输入是 `stats`（320×320×16×18 个 float，约 118 MB）加 `aux`（9.8 MB），输出 `delta`（19.7 MB）；
`libJCamN7LiteRt` 的 `transfer()` 每次 `LiteRtLockTensorBuffer` 后整块 `memcpy` 一次，48 个分块合计约
6.6 GB 进出。按实测 200 ms/块折算约 690 MB/s，与 frameCheck（39 MB / 37 ms，约 1.0 GB/s）同量级，
更像是被 HTP 张量搬运带宽限制，而不是算力打满。

按这个假设，压这一层就要在原生侧把 `stats` 直接写进已锁定的 NPU 张量（省掉每块 138 MB 的 memcpy），
即重编 `libJCamN7LiteRt.so`（仅 `n7_litert.cpp`，231 行）。

## 但实测不是带宽：NPU 已经到地板

拍摄期间对 `/proc/<pid>/task/*/stat` 前后各取一次快照，得到各线程真实 CPU 时间（墙钟 25 秒，进程合计 5.46 秒）：

| 线程 | CPU 秒 |
|---|---|
| `n7-inference` | 1.53（user 1.01 / sys 0.52） |
| `RenderThread` | 1.01 |
| 主线程 | 0.57 |
| `binder:*` | 各 ≤ 0.5 |

推理线程 25 秒墙钟只用了 1.53 秒 CPU，说明 prior 那 9.6 秒基本都在**等 HTP 算完**，不在 host 侧搬数据。
即便 memcpy 全免，上限收益也只有 1.5 秒/24 秒。`N7Htp` 的 QNN 配置已经是 `HTP_PRECISION_FP16` +
`HTP_PERFORMANCE_BURST` + `HTP_CONV_HMX_ON` + 缓存目录，没有更激进的开关；`prior.tflite` 与
`prior-compatible.tflite` 体积几乎相同（59,739,520 vs 59,743,324 字节），互换无预期收益。

**结论：重编 .so 省 memcpy 这条路不再做；NPU 侧已无可动的软件杠杆。** 剩下能动的只有 host 侧 CPU 活。

## 50 MP 三项调节改成多线程（省约 2.3 秒）

`JpegTone` / `JpegDenoise` / `JpegVignette` 原来是单线程逐行 Java 循环，50 MP 上共占 2~3 秒。
新增 `RowBands`：把画面按行切成最多 8 带、每线程只写自己那一段；`JpegDenoise` 需要上下各一行邻域，
就在开工前把每带上边界（`from-1`）和下边界（`to`）各拷一份只读副本，再在带内滚三行窗口。
算术一行没改，输出与原实现逐像素一致；线程数取 `min(8, availableProcessors, height)`，返回前 `join`。

实测（8 帧、6144×8192、DNG 关）：

| 版本 | 合计 | JPEG 阶段 |
|---|---|---|
| 单线程调节 | 22.80 | 3.36 |
| 多线程调节（第 1 张） | 18.97 | 1.07 |
| 多线程调节（第 2 张） | 18.68 | 0.96 |

JPEG 阶段 3.36 → 1.0 秒，整条"下一张"22.8 → 18.7~19.0 秒（约 −17%）。

拼接检查：把成片按 8 带边界逐行求纵向梯度，边界行的带符号均值与上下 40 行基准差在 ±0.35/255 内且正负交替，
不构成接缝（真接缝会是整行一致的偏移）；普通单张 JPG 路径同样无接缝。

## 低配 LUT 缺后处理、暗角过陡（成片比取景暗）

用户反馈"简化版后处理不明显"和"滤镜曝光不对"。先说核查结论：**中性 sRGB 的曲面补丁没有丢**。
现装 APK 里 `libprism.so`、`libJCamN7.so` 各只有一份 49 结曲线，且都是中性表（旧 DC-S5M2X 表 0 份）；
全部 assets 与官方包逐字节比对，只有 `jsr-sf-runtime.zip`（帧数补丁）不同。

实测三组成片与取景对比（同一场景、3:4 构图、亮度均值）：

| 条件 | 取景预览 | 成片 |
|---|---|---|
| 后处理全 0 | 92 | 102 |
| 用户后处理（暗角 64 + 降噪 36/5） | — | 85 |
| 后处理 + 光谱胶片 Pro 400H | 116 | 65 |

后处理全 0 时成片与预览基本一致，说明曲面本身没问题；暗的是**后处理只在成片上叠、取景里完全看不到**，
其中暗角最重：原实现 `strength = amount/100*0.85`，暗角 64 时四角只剩 52% 亮度，等于把画面压暗一档。

两处修改：

- `JpegVignette`：`strength` 系数 0.85 → 0.55。实测 100/62 两张同场景配对，四角增益比 0.726、中心 1.000，
  反解得平滑项 0.906，与几何预测一致；暗角 64 时四角约 69%（原来 52%）。
- `LutInstant`：低配链补上完整后处理，顺序与 `N7Job`／`RawRenderPipeline` 一致（降噪 → 对比/高光/阴影 → 暗角）。
  实测同一张 JPG：0.46 秒 → 0.88 秒，输出仍 4096×3072，四角/中心比 0.26（输入本身已带暗角，属叠加）。

## 胶片成片比取景暗一截：光谱引擎从不测光

现象：手机不动、三秒内连拍同机位，无滤镜（相机原色）mean 94.3 / p50 96，KODAK Gold 200 mean 61.6 / p50 50，
绿色黑白 mean 88.8 / p50 89。胶片在中低段压到 0.52×、高光段 0.86–0.98×，越暗的场景越明显，
亮场景（早上那种窗光）几乎看不出来——所以"早上没问题、现在发黑"。

排查结论（都不是）：

- 49 结中性 sRGB 曲面仍在位，`libprism.so` / `libJCamN7.so` 各一份，未回退；
- 胶片路径不叠三项后处理（`writeJpeg` 里 `cameraLook = captureName != null && r.mode == 0`），
  把 JPG 合成整面板归零再拍，Gold 200 仍然偏暗；
- 今日三次提交（`3a52a06` / `f5e48bb` / `2478acc`）都没碰 `spectralGraded` 与 `EditRecipe` 的胶片参数。

真正的成因在 `prism.cpp` 的 `spectralGraded`：

```cpp
p.auto_exposure=0; p.exposure_compensation_ev=exposure; p.scan_film=scanFilm;
```

即光谱引擎按**传感器绝对曝光**显影，自己不做任何归一；而相机原色路径走 `renderCapture`，
内部用 `libJCamDarktableAE.so` 的 `jcam_darktable_auto_exposure` 测光后套 `exp2(ev)`。
暗场景 AE 抬高曝光后，胶片成片自然比取景低一截，亮场景 AE 本来就 0，两者就一致。

修法：新增 `FilmMeter`。它复用光谱引擎自己的输入预览（`NativeRaw.linearPreview` 的 box 平均，一次遍历，
约 1024 px 长边），取画面亮度 P99，按 `ev = log2(target / P99)` **只抬不压**、上限 4 档，
叠加到 `exposure_compensation_ev`。基准默认 0.90（画面高光抬到 0.90），偏好设置里可改 0.70–1.00，
也可整体关掉。测光失败时静默回 0，不影响出片。

实测（同机位，JPG 合成按用户原值 7 / −2 / 3 / 36 / 5 / 64）：

| | 无滤镜 | Gold 200 修前 | Gold 200 修后 |
|---|---|---|---|
| mean | 100.9 | 61.6（另一组机位） | 83.6 |
| p50 | 96 | 50 | 76 |
| p95 | 184 | 146 | 186 |

修后中位 0.79×、高光 1.0×，视觉上就是正常的 Gold 200 反差，不再整体发黑。

绿色黑白（mode 2）走的是 `render()` 的 `process()`，本次没加抬升：实测 0.88×，属正常单色反差，暂不动。

顺带记一个 UI 细节：JPG 合成的 `SeekBar` 不吃"点到轨道"，必须从当前拇指位置起拖，且拇指贴边时
（值 0）要从 `128+22` 附近起拖，否则一直停在 0。

## 胶片「开滤镜就发黑」的第三次定位：不是曝光，是曲线

前两版都往光谱引擎里塞 EV，都失败：

- 第一版按 `linearPreview` 的 P99 反推 `ev = log2(0.90/P99)`。相机 AE 本来就把高光顶到接近白，这个式子几乎恒等于 0。
- 第二版让胶片去问 `renderCapture` 用的那条 darktable 测光，把 EV 原样转给 `spectralGraded`。同机位实测：**测光开/关、+0.00 EV 与 +1.00 EV，成片的均值分别是 69.1 / 69.5 / 68.2——一个像素都没动**，说明引擎内部的自动曝光把外部补偿吃掉了。
- 反向验证：把相机 EV 拉到 +3.7，画面确实大幅变亮，但 p95 只有 153，整幅压成一片白（引擎的高光肩部在高曝光下先饱和），所以「多给 EV」不是可用的旋钮。

真正的差别在曲线。同机位、同曝光下：

| 指标 | 无滤镜（原色） | Gold 200（胶片） | 比值 |
| --- | --- | --- | --- |
| mean | 89.2 | 69.1 | 0.77 |
| p10 | 27 | 16 | 0.59 |
| p50 | 79 | 52 | 0.66 |
| p90 | 184 | 179 | 0.97 |
| p95 | 202 | 186 | 0.92 |

暗部和中点被压低、高光基本对齐——这是一条更陡的印刷曲线，不是一个整体曝光差。所以任何固定 EV 都修不好：抬中点必然先把高光打爆。

### 做法：把胶片的中位亮度对齐到同一帧的原色

`ToneMatch` 在成片渲染时先让 `renderCapture` 把这一帧的原色画进同一块缓冲（这一步本来就要占用的内存，不额外分配），量其中位亮度 `refMid`；胶片渲染完再量一次 `filmMid`；用一个幂函数

```
out = 255 * (in / 255) ^ g,   g = ln(refMid/255) / ln(filmMid/255)   （钳在 0.55 ~ 1.0）
```

把两个中位数摞在一起。幂函数单调、保留胶片自己的肩部，高光是被塑形而不是被削掉；场景变了 `g` 自己跟着变；两边本来就一致时 `g≈1`，直接跳过（预览、已经正确的路径不会被二次加工）。求值只要一张 256 项 LUT，套用走 `RowBands` 分带，12 MP 约 0.2 s。

设置项相应改成「胶片亮度对齐 / 亮度微调」，原来的 ±EV 循环保留成对齐之后的手动 trim。

### 实测

15:24 同机位、单帧、连拍「无滤镜 → Gold 200」（降采样灰度相关系数 0.835）：

| 指标 | 无滤镜 | Gold 200 |
| --- | --- | --- |
| mean | 100.3 | 109.0 |
| p10 | 47 | 52 |
| p50 | 95 | 101 |
| p90 | 161 | 184 |
| p95 | 196 | 203 |

均值差 8.7、中位差 6，落在 JpegTone + 暗角（胶片不叠这两步）的预期范围内；Gold 的高光更亮、暗部更沉，是胶片该有的反差。修前同一场景的比值是 0.66~0.77。

### 踩坑记录

- 调试时手机上残留着上一轮实验的「亮度微调 +1.00 EV」，第一张验证照被 gamma 对齐之后再乘 2^1.0，整幅过曝到 p50 208。改设置项时要把 trim 归零再测。
- `spectralGraded` 的 `exposure` 参数本身是活的（EV 变化会改画面），但它改的是**输入曝光**，不是**输出曲线**，所以对「中点偏低」无能为力。
- `ToneMatch.mid` 用 1/8 缩略图求中位数，12 MP 约 30 ms，两次一共 60 ms，可以忽略。
