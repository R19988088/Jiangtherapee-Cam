package com.prismraw.camera;

import android.graphics.ImageFormat;
import android.hardware.camera2.CameraCharacteristics;
import android.hardware.camera2.CaptureRequest;
import android.os.Build;
import android.util.Size;
import java.util.*;
import org.json.*;

/** Import the camera setup portion of a MotionCam lens profile. */
final class CameraProfile {
    private final String cameraId;
    final String name;
    private final Size raw, preview;
    private final int rawFormat;
    final int sessionOpMode;
    final DualGainProfile dualGain;
    private final List<Tag> tags;

    private CameraProfile(String cameraId, String name, Size raw, int rawFormat, Size preview,
                          int sessionOpMode, List<Tag> tags, DualGainProfile dualGain) {
        this.cameraId = cameraId;
        this.name = name;
        this.raw = raw;
        this.rawFormat = rawFormat;
        this.preview = preview;
        this.sessionOpMode = sessionOpMode;
        this.tags = tags;
        this.dualGain = dualGain;
    }

    static CameraProfile parse(String text) throws JSONException {
        JSONObject root = new JSONObject(text);
        if (root.has("profileSchemaVersion") && root.getInt("profileSchemaVersion") != 0)
            throw new JSONException("不支持的镜头配置版本");
        JSONObject setup = root.optJSONObject("settings");
        if (setup == null) setup = root;
        JSONObject output = setup.optJSONObject("rawOutput");
        if (setup.optBoolean("rawOutputAuto", false)) output = null;
        JSONObject display = setup.optJSONObject("viewfinderOutput");
        Size raw = readSize(output), preview = readSize(display);
        int format = 0;
        if (output != null) {
            int bits = output.getInt("bits");
            if (bits == 16) format = ImageFormat.RAW_SENSOR;
            else if (bits == 10) format = ImageFormat.RAW10;
            else if (bits == 12) format = ImageFormat.RAW12;
            else throw new JSONException("不支持此 RAW 位深：" + bits);
        }
        List<Tag> tags = new ArrayList<>();
        int sessionOpMode = 0;
        JSONObject overrides = setup.optJSONObject("vendorOverrides");
        if (overrides != null && overrides.optBoolean("enabled")) {
            sessionOpMode = overrides.has("sessionOpMode") ? overrides.getInt("sessionOpMode") : 0;
            if (sessionOpMode != 0 && sessionOpMode < 0x8000)
                throw new JSONException("此会话类型不适用于 RAW 静态拍摄");
            JSONArray values = overrides.optJSONArray("requestTags");
            if (values != null) {
                for (int i = 0; i < values.length(); i++) {
                    Tag tag = Tag.parse(values.getJSONObject(i));
                    if (tags.stream().anyMatch(t -> t.name.equals(tag.name)))
                        throw new JSONException("厂商参数重复：" + tag.name);
                    tags.add(tag);
                }
            }
        }
        String cameraId = root.optString("cameraId", "").trim();
        if (sessionOpMode != 0 && cameraId.isEmpty())
            throw new JSONException("厂商专用会话配置需要明确的镜头 ID");
        JSONObject dual = setup.optJSONObject("dualGainRaw");
        DualGainProfile dualGain = null;
        if (dual != null) {
            if (cameraId.isEmpty() || raw == null || format != ImageFormat.RAW_SENSOR)
                throw new JSONException("双增益配置需要明确的镜头与 RAW_SENSOR 几何尺寸");
            dualGain = DualGainProfile.parse(dual);
        }
        return new CameraProfile(cameraId, root.optString("name", "镜头配置"),
                raw, format, preview, sessionOpMode, tags, dualGain);
    }

    private static Size readSize(JSONObject output) throws JSONException {
        if (output == null) return null;
        int width = output.getInt("width"), height = output.getInt("height");
        if (width <= 0 || height <= 0) throw new JSONException("无效的流尺寸");
        return new Size(width, height);
    }

    static List<String> vendorNames(CameraCharacteristics chars, boolean session) {
        List<CaptureRequest.Key<?>> keys = session ? chars.getAvailableSessionKeys()
                : chars.getAvailableCaptureRequestKeys();
        List<String> result = new ArrayList<>();
        if (keys != null) for (CaptureRequest.Key<?> key : keys)
            if (!key.getName().startsWith("android.")) result.add(key.getName());
        Collections.sort(result);
        return result;
    }

    boolean supports(CameraEngine.Lens lens, CameraCatalog.Stream stream) {
        if (!cameraId.isEmpty() && !cameraId.equals(lens.id)
                && !cameraId.equals(lens.openId + "/" + lens.id)) return false;
        if (raw != null && (!raw.equals(stream.raw) || stream.format != rawFormat)) return false;
        if (preview != null ? !preview.equals(stream.preview) : !stream.preferredPreview) return false;
        if (raw == null && stream.highResolution()) return false;
        for (Tag tag : tags) {
            if (!lens.vendorRequestKeys.contains(tag.name)) return false;
            if (tag.session && !lens.vendorSessionKeys.contains(tag.name)) return false;
        }
        if (dualGain != null && !dualGain.supports(lens, stream)) return false;
        return true;
    }

    boolean hasSessionParameters() { return tags.stream().anyMatch(tag -> tag.session); }

    boolean hasPhysicalParameters(Set<String> physicalKeys) {
        return tags.stream().anyMatch(tag -> physicalKeys.contains(tag.name));
    }

    void apply(CaptureRequest.Builder builder, boolean sessionOnly) {
        for (Tag tag : tags) if (!sessionOnly || tag.session) tag.apply(builder);
    }

    void applyPhysical(CaptureRequest.Builder builder, String id, Set<String> physicalKeys) {
        for (Tag tag : tags) if (physicalKeys.contains(tag.name)) tag.applyPhysical(builder, id);
    }

    static final class Tag {
        final String name;
        final boolean session;
        private final Class<?> type;
        private final Object value;

        private Tag(String name, boolean session, Class<?> type, Object value) {
            this.name = name;
            this.session = session;
            this.type = type;
            this.value = value;
        }

        static Tag parse(JSONObject json) throws JSONException {
            String name = json.getString("keyName").trim();
            if (name.isEmpty() || name.startsWith("android.") || name.startsWith("motioncam."))
                throw new JSONException("此配置项不是相机厂商参数：" + name);
            boolean session = json.optBoolean("isSessionKey");
            String type = json.getString("valueType").trim().toLowerCase(Locale.ROOT);
            String value = json.getString("value").trim();
            String[] items = value.split(",", -1);
            try {
                switch (type) {
                    case "i32": return new Tag(name, session, Integer.class, Integer.decode(value));
                    case "i64": return new Tag(name, session, Long.class, Long.decode(value));
                    case "float": return new Tag(name, session, Float.class, finite(value));
                    case "u8": return new Tag(name, session, Byte.class, byteValue(value));
                    case "i32[]":
                        int[] ints = new int[items.length];
                        for (int i = 0; i < ints.length; i++) ints[i] = Integer.decode(items[i].trim());
                        return new Tag(name, session, int[].class, ints);
                    case "i64[]":
                        long[] longs = new long[items.length];
                        for (int i = 0; i < longs.length; i++) longs[i] = Long.decode(items[i].trim());
                        return new Tag(name, session, long[].class, longs);
                    case "float[]":
                        float[] floats = new float[items.length];
                        for (int i = 0; i < floats.length; i++) floats[i] = finite(items[i].trim());
                        return new Tag(name, session, float[].class, floats);
                    case "u8[]":
                        byte[] bytes = new byte[items.length];
                        for (int i = 0; i < bytes.length; i++) bytes[i] = byteValue(items[i].trim());
                        return new Tag(name, session, byte[].class, bytes);
                    default: throw new JSONException("未知参数类型：" + type);
                }
            } catch (NumberFormatException ex) {
                throw new JSONException("无效参数值：" + name);
            }
        }

        private static byte byteValue(String value) {
            int number = Integer.decode(value);
            if (number < -128 || number > 255) throw new NumberFormatException();
            return (byte)number;
        }

        private static float finite(String value) {
            float number = Float.parseFloat(value);
            if (!Float.isFinite(number)) throw new NumberFormatException();
            return number;
        }

        @SuppressWarnings({"rawtypes", "unchecked"})
        void apply(CaptureRequest.Builder builder) {
            builder.set(new CaptureRequest.Key(name, type), value);
        }

        @SuppressWarnings({"rawtypes", "unchecked"})
        void applyPhysical(CaptureRequest.Builder builder, String id) {
            builder.setPhysicalCameraKey(new CaptureRequest.Key(name, type), value, id);
        }
    }
}
