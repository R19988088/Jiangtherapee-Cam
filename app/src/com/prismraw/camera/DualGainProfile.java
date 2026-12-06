package com.prismraw.camera;

import android.graphics.ImageFormat;
import android.hardware.camera2.CameraCharacteristics;
import android.hardware.camera2.CaptureResult;
import android.os.Build;
import java.io.IOException;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

/** Calibration for a device which exposes two independently identified Bayer gain banks. */
final class DualGainProfile {
    final String device, evidence;
    final int secondFormat, isoMin, isoMax, cfa;
    final boolean maximumResolution;
    final DualGainFusion.Calibration calibration;

    private DualGainProfile(String device, String evidence, int secondFormat, int isoMin, int isoMax,
                            int cfa, boolean maximumResolution, DualGainFusion.Calibration calibration) {
        this.device = device;
        this.evidence = evidence;
        this.secondFormat = secondFormat;
        this.isoMin = isoMin;
        this.isoMax = isoMax;
        this.cfa = cfa;
        this.maximumResolution = maximumResolution;
        this.calibration = calibration;
    }

    static DualGainProfile parse(JSONObject json) throws JSONException {
        String device = json.getString("device").trim();
        String evidence = json.getString("calibrationSource").trim();
        int bits = json.getInt("lowRawBits");
        int format = bits == 10 ? ImageFormat.RAW10 : bits == 12 ? ImageFormat.RAW12 : 0;
        int isoMin = json.getInt("isoMin"), isoMax = json.getInt("isoMax"), cfa = json.getInt("cfa");
        if (device.isEmpty() || evidence.isEmpty() || format == 0 || isoMin <= 0 || isoMax < isoMin || cfa < 0 || cfa > 3)
            throw new JSONException("双增益镜头缺少有效的设备、位深或校准条件");
        try {
            DualGainFusion.Calibration calibration = new DualGainFusion.Calibration(
                    phases(json, "blackHigh"), phases(json, "blackLow"), phases(json, "scaleHigh"), phases(json, "scaleLow"),
                    phases(json, "transitionStart"), phases(json, "transitionEnd"), json.getInt("whiteHigh"), json.getInt("whiteLow"));
            if (calibration.whiteLow >= 1 << bits) throw new IllegalArgumentException("低增益白电平超出位深");
            return new DualGainProfile(device, evidence, format, isoMin, isoMax, cfa,
                    json.getBoolean("maximumResolution"), calibration);
        } catch (IllegalArgumentException invalid) {
            throw new JSONException("双增益校准无效：" + invalid.getMessage());
        }
    }

    private static float[] phases(JSONObject json, String name) throws JSONException {
        JSONArray array = json.getJSONArray(name);
        if (array.length() != 4) throw new JSONException("需要四个 Bayer 相位：" + name);
        float[] values = new float[4];
        for (int i = 0; i < 4; i++) values[i] = (float)array.getDouble(i);
        return values;
    }

    boolean supports(CameraEngine.Lens lens, CameraCatalog.Stream stream) {
        if (!device.equals(Build.DEVICE) || stream.maximumResolution != maximumResolution ||
                !Integer.valueOf(cfa).equals(lens.characteristics.get(CameraCharacteristics.SENSOR_INFO_COLOR_FILTER_ARRANGEMENT))) return false;
        return lens.streams.stream().anyMatch(other -> other.format == secondFormat &&
                other.raw.equals(stream.raw) && other.maximumResolution == stream.maximumResolution);
    }

    void validate(CaptureResult result, CameraCharacteristics characteristics) throws IOException {
        Integer iso = result.get(CaptureResult.SENSOR_SENSITIVITY);
        Integer white = result.get(CaptureResult.SENSOR_DYNAMIC_WHITE_LEVEL);
        if (white == null) white = characteristics.get(CameraCharacteristics.SENSOR_INFO_WHITE_LEVEL);
        if (iso == null || iso < isoMin || iso > isoMax || !Integer.valueOf(calibration.whiteHigh).equals(white))
            throw new IOException("双增益帧超出镜头校准范围");
    }
}
