package com.prismraw.camera;

import android.hardware.camera2.CameraCharacteristics;
import android.hardware.camera2.CaptureRequest;
import android.hardware.camera2.CaptureResult;
import java.util.Arrays;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/** Sensor HDR session requests with a single Camera2 RAW output. */
final class VendorDcg {
    private static final String CAPABILITIES = "org.codeaurora.qcamera3.supportedHDRmodes.HDRDCGModes";
    private static final String MODE = "org.codeaurora.qcamera3.sessionParameters.EnableHDRDCGMode";
    private static final String EXPOSURES = "org.codeaurora.qcamera3.sessionParameters.numHDRexposure";
    private static final String LOFIC = "com.xiaomi.sessionparams.enableLofic";
    private static final CaptureRequest.Key<int[]> MODE_KEY = new CaptureRequest.Key<>(MODE, int[].class);
    private static final CaptureRequest.Key<int[]> EXPOSURES_KEY = new CaptureRequest.Key<>(EXPOSURES, int[].class);
    private static final CaptureRequest.Key<int[]> LOFIC_KEY = new CaptureRequest.Key<>(LOFIC, int[].class);
    final int word;
    final boolean lofic;

    private VendorDcg(int word) { this.word = word; this.lofic = false; }
    private VendorDcg(boolean lofic) { this.word = 0; this.lofic = lofic; }
    String id() { return lofic ? "lofic" : "dcg:" + Integer.toHexString(word); }
    int bits() { return word >>> 8; }

    static List<VendorDcg> discover(CameraCharacteristics sensor, CameraCharacteristics owner) {
        List<VendorDcg> modes = new ArrayList<>();
        try {
            List<CaptureRequest.Key<?>> session = owner.getAvailableSessionKeys();
            if (session == null) return Collections.emptyList();
            Set<String> sessionNames = names(session);
            Set<String> requestNames = names(owner.getAvailableCaptureRequestKeys());
            if (sessionNames.contains(LOFIC) && requestNames.contains(LOFIC)) modes.add(new VendorDcg(true));
            if (!sessionNames.contains(MODE) || !sessionNames.contains(EXPOSURES)
                    || !requestNames.contains(MODE) || !requestNames.contains(EXPOSURES)) {
                return modes;
            }
            modes.addAll(singleOutputModes(reportedModes(sensor)));
        } catch (RuntimeException unavailable) {
            android.util.Log.d("JCam", "DCG session capabilities unavailable", unavailable);
        }
        return modes;
    }

    static int[] reportedModes(CameraCharacteristics sensor) {
        try {
            for (CameraCharacteristics.Key<?> key : sensor.getKeys()) {
                if (!CAPABILITIES.equals(key.getName())) continue;
                Object value = sensor.get(key);
                if (value instanceof int[]) return ((int[]) value).clone();
            }
        } catch (RuntimeException unavailable) {
            android.util.Log.d("JCam", "HDR capability table unavailable", unavailable);
        }
        return new int[0];
    }

    static org.json.JSONObject observed(CaptureResult result) throws org.json.JSONException {
        org.json.JSONObject observed = new org.json.JSONObject();
        for (CaptureResult.Key<?> key : result.getKeys()) {
            if (!MODE.equals(key.getName()) && !EXPOSURES.equals(key.getName()) && !LOFIC.equals(key.getName())) continue;
            try {
                Object value = result.get(key);
                if (value instanceof int[]) observed.put(key.getName(), Arrays.toString((int[]) value));
                else if (value != null) observed.put(key.getName(), String.valueOf(value));
            } catch (IllegalArgumentException unavailable) {
                android.util.Log.d("JCam", "HDR result unavailable: " + key.getName(), unavailable);
            }
        }
        return observed;
    }

    static List<VendorDcg> singleOutputModes(int[] words) {
        List<VendorDcg> modes = new ArrayList<>();
        Set<Integer> seen = new HashSet<>();
        for (int word : words) {
            if ((word == 0x0c04 || word == 0x0e04) && seen.add(word)) modes.add(new VendorDcg(word));
        }
        return modes;
    }

    static Set<String> names(List<CaptureRequest.Key<?>> keys) {
        Set<String> result = new HashSet<>();
        if (keys != null) for (CaptureRequest.Key<?> key : keys) result.add(key.getName());
        return result;
    }

    boolean hasPhysicalSettings(Set<String> physicalKeys) {
        if (lofic) return physicalKeys.contains(LOFIC);
        return physicalKeys.contains(MODE) || physicalKeys.contains(EXPOSURES) || physicalKeys.contains(LOFIC);
    }

    void apply(CaptureRequest.Builder request, boolean disableLofic) {
        if (lofic) {
            request.set(LOFIC_KEY, new int[]{1});
            return;
        }
        request.set(MODE_KEY, new int[]{word});
        request.set(EXPOSURES_KEY, new int[]{1});
        if (disableLofic) request.set(LOFIC_KEY, new int[]{0});
    }

    static boolean canDisableLofic(CameraCharacteristics owner) {
        return names(owner.getAvailableSessionKeys()).contains(LOFIC)
                && names(owner.getAvailableCaptureRequestKeys()).contains(LOFIC);
    }

    void applyPhysical(CaptureRequest.Builder request, String id, Set<String> physicalKeys, boolean disableLofic) {
        if (lofic) {
            if (physicalKeys.contains(LOFIC)) request.setPhysicalCameraKey(LOFIC_KEY, new int[]{1}, id);
            return;
        }
        if (physicalKeys.contains(MODE)) request.setPhysicalCameraKey(MODE_KEY, new int[]{word}, id);
        if (physicalKeys.contains(EXPOSURES)) request.setPhysicalCameraKey(EXPOSURES_KEY, new int[]{1}, id);
        if (disableLofic && physicalKeys.contains(LOFIC)) request.setPhysicalCameraKey(LOFIC_KEY, new int[]{0}, id);
    }
}
