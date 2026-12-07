# 5× 镜头与 5 帧连拍（Xiaomi 14 Ultra 验证版）

基线：`v7.3.0`（e26d504）。只改四处 Java，外加一个打包脚本。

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
