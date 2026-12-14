package com.prismraw.camera;

import android.content.Context;
import android.graphics.Bitmap;

/** Film exposure settings.
 *
 * Two rounds of feeding an EV into the spectral engine proved that exposure alone cannot fix the
 * "开滤镜就发黑" report: at equal exposure the film print curve still lands about a third darker
 * than the camera look, and engine-side auto exposure cancels the trim anyway. What survives here
 * is therefore only the settings surface: {@link #enabled} (now "胶片亮度对齐") and
 * {@link #offset} (the manual trim on top of the alignment). The actual correction lives in
 * {@link ToneMatch}; {@link #metered} is kept for the audit path and as a fallback probe.
 */
final class FilmMeter {
    /** Trim on top of the metered value, in stops. */
    static double offset(Context context) {
        String raw = context.getSharedPreferences("preferences", 0).getString("filmEvOffset", null);
        if (raw == null) return 0;
        try {
            double v = Double.parseDouble(raw);
            if (v >= -1.5 && v <= 1.5) return v;
        } catch (NumberFormatException ignored) {}
        return 0;
    }

    static boolean enabled(Context context) {
        return context.getSharedPreferences("preferences", 0).getBoolean("filmAutoEv", true);
    }

    /** Meter the frame exactly as the camera look does and return the stops to apply.
     *
     * @param target a full-resolution RGBA_8888 buffer the size of the RAW; renderCapture writes
     *               into it and the film render overwrites it afterwards, so nothing is allocated.
     * @return NaN when metering is unavailable, so the caller keeps the previous behaviour.
     */
    static double metered(long raw, Bitmap target, double[] cameraToSrgb, double exposureCompensation, Context context) {
        if (!enabled(context)) return 0;
        try {
            double ev = NativeRaw.renderCapture(raw, target, cameraToSrgb,
                Double.isFinite(exposureCompensation) ? exposureCompensation : 0.0);
            if (!Double.isFinite(ev)) return Double.NaN;
            return ev + offset(context);
        } catch (Exception | LinkageError unavailable) {
            return Double.NaN;
        }
    }

    static String report(double ev, double compensation, double offset) {
        return "{\"meteredEv\":" + round(ev) + ",\"exposureCompensation\":" + round(compensation)
            + ",\"offset\":" + round(offset) + "}";
    }

    private static String round(double v) {
        return Double.isFinite(v) ? String.valueOf(Math.round(v * 1000) / 1000.0) : "null";
    }
}
