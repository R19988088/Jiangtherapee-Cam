package com.prismraw.camera;

import android.content.Context;
import android.graphics.Bitmap;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.ShortBuffer;
import java.util.Arrays;

/** Scene-light probe for Spektrafilm.
 *
 * The spectral engine renders the film at the sensor's absolute exposure: it never meters the
 * frame. The camera look does meter (darktable AE inside renderCapture), so a dim scene saved
 * through a film recipe comes out several stops darker than what the viewfinder showed. This
 * probe reads the same box-averaged camera preview the engine starts from, takes the scene's
 * highlight percentile, and returns the lift that puts it back on the target.
 *
 * Lift only: a well exposed frame already sits near the target and reports 0 EV, so bright
 * scenes keep the untouched behaviour. */
final class FilmMeter {
    static final double DEFAULT_TARGET = 0.90;
    static final double DEFAULT_CEILING = 4.0;
    private static final double TARGET_MIN = 0.50, TARGET_MAX = 1.20;

    static boolean enabled(Context context) {
        return context.getSharedPreferences("preferences", 0).getBoolean("filmAutoEv", true);
    }

    static double target(Context context) {
        String raw = context.getSharedPreferences("preferences", 0).getString("filmEvTarget", null);
        if (raw == null) return DEFAULT_TARGET;
        try {
            double v = Double.parseDouble(raw);
            if (v >= TARGET_MIN && v <= TARGET_MAX) return v;
        } catch (NumberFormatException ignored) {}
        return DEFAULT_TARGET;
    }

    static double ceiling(Context context) {
        String raw = context.getSharedPreferences("preferences", 0).getString("filmEvCeiling", null);
        if (raw == null) return DEFAULT_CEILING;
        try {
            double v = Double.parseDouble(raw);
            if (v >= 0 && v <= 5) return v;
        } catch (NumberFormatException ignored) {}
        return DEFAULT_CEILING;
    }

    static final class Report {
        final double ev, p99, target;
        Report(double ev, double p99, double target) { this.ev = ev; this.p99 = p99; this.target = target; }
        String json() {
            return "{\"liftEv\":" + round(ev) + ",\"sceneP99\":" + round(p99) + ",\"target\":" + round(target) + "}";
        }
        private static String round(double v) { return String.valueOf(Math.round(v * 1000) / 1000.0); }
    }

    /** @return lift in stops, >= 0, never above the ceiling. */
    static Report measure(long raw, int width, int height, int flip, double target, double ceiling) {
        double[] probe = percentile(raw, width, height, flip);
        if (probe == null || !(probe[0] > 1e-5) || !(target > 0)) return new Report(0, probe == null ? 0 : probe[0], target);
        double ev = Math.log(target / probe[0]) / Math.log(2);
        if (!Double.isFinite(ev)) ev = 0;
        return new Report(Math.max(0, Math.min(ceiling, ev)), probe[0], target);
    }

    /** p99 of the camera preview luminance, plus the sample count sanity. */
    private static double[] percentile(long raw, int width, int height, int flip) {
        int step = Math.max(1, (Math.max(width, height) + 1023) / 1024);
        int pw = (width + step - 1) / step, ph = (height + step - 1) / step;
        boolean swap = flip == 5 || flip == 6;
        int bitmapWidth = swap ? ph : pw, bitmapHeight = swap ? pw : ph;
        if (bitmapWidth < 2 || bitmapHeight < 2) return null;
        Bitmap buffer = null;
        try {
            buffer = Bitmap.createBitmap(bitmapWidth, bitmapHeight, Bitmap.Config.RGBA_F16);
            NativeRaw.linearPreview(raw, buffer);
            ByteBuffer pixels = ByteBuffer.allocateDirect(buffer.getByteCount()).order(ByteOrder.nativeOrder());
            buffer.copyPixelsToBuffer(pixels);
            ShortBuffer half = pixels.order(ByteOrder.nativeOrder()).asShortBuffer();
            int stride = Math.max(1, Math.min(bitmapWidth, bitmapHeight) / 96);
            float[] luma = new float[(bitmapWidth / stride + 1) * (bitmapHeight / stride + 1)];
            int count = 0;
            for (int y = 0; y < bitmapHeight; y += stride) {
                int row = y * bitmapWidth;
                for (int x = 0; x < bitmapWidth; x += stride) {
                    int index = (row + x) * 4;
                    float r = half(half, index), g = half(half, index + 1), b = half(half, index + 2);
                    float sum = r + g + b;
                    if (Float.isFinite(sum)) luma[count++] = sum / 3f;
                }
            }
            if (count < 256) return null;
            Arrays.sort(luma, 0, count);
            int at = Math.min(count - 1, (int) Math.floor(count * 0.99));
            return new double[]{luma[at], count};
        } catch (Exception | LinkageError unavailable) {
            return null;
        } finally {
            if (buffer != null) buffer.recycle();
        }
    }

    private static float half(ShortBuffer samples, int index) {
        if (index < 0 || index >= samples.limit()) return 0f;
        return halfToFloat(samples.get(index));
    }

    private static float halfToFloat(short value) {
        int bits = value & 0xffff, sign = (bits & 0x8000) << 16, exponent = (bits >>> 10) & 0x1f, mantissa = bits & 0x3ff;
        if (exponent == 0) {
            float sub = mantissa * 5.9604645e-8f;
            return sign != 0 ? -sub : sub;
        }
        if (exponent == 31) return mantissa == 0 ? (sign != 0 ? Float.NEGATIVE_INFINITY : Float.POSITIVE_INFINITY) : Float.NaN;
        return Float.intBitsToFloat(sign | ((exponent - 15 + 127) << 23) | (mantissa << 13));
    }
}
