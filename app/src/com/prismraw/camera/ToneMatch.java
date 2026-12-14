package com.prismraw.camera;

import android.content.Context;
import android.graphics.Bitmap;

/**
 * Puts a film render back onto the same tonal footing as the camera look.
 *
 * <p>Spektrafilm develops at the sensor's absolute exposure and its print curve lands mid tones
 * lower than the camera look's neutral curve, so one and the same frame reads "开滤镜就发黑" even
 * though the preview looks right. The camera look for this exact frame is already available:
 * {@code renderCapture} draws it into the target buffer before the film render overwrites it.
 * We take the median luma of both and stretch the film with a single display-space power curve
 * that stacks those two medians on top of each other. A power curve is monotone and keeps the
 * film's own shoulder, so highlights are shaped rather than clipped, and the correction follows
 * the scene instead of assuming a fixed offset.
 */
final class ToneMatch {
    private static final int STEP = 8;
    private static final double MIN_GAMMA = 0.55, MAX_GAMMA = 1.0, DEADBAND = 0.02;

    private ToneMatch() {}

    static boolean enabled(Context context) {
        return context.getSharedPreferences("preferences", 0).getBoolean("filmAutoEv", true);
    }

    /** Median luma (0..255) of a bitmap, sampled on a coarse grid so it costs almost nothing. */
    static double mid(Bitmap bitmap) {
        int width = bitmap.getWidth(), height = bitmap.getHeight();
        if (width < 2 || height < 2) return Double.NaN;
        int sw = Math.max(8, width / STEP), sh = Math.max(8, height / STEP);
        Bitmap small = Bitmap.createScaledBitmap(bitmap, sw, sh, true);
        int[] pixels = new int[sw * sh];
        small.getPixels(pixels, 0, sw, 0, 0, sw, sh);
        if (small != bitmap) small.recycle();
        int[] histogram = new int[256];
        for (int p : pixels) {
            int r = (p >> 16) & 255, g = (p >> 8) & 255, b = p & 255;
            histogram[(r * 54 + g * 183 + b * 19) >> 8]++;
        }
        int half = pixels.length / 2, seen = 0;
        for (int i = 0; i < 256; i++) {
            seen += histogram[i];
            if (seen >= half) return i;
        }
        return 128;
    }

    /** Stretch {@code filmMid} onto {@code refMid}, then trim by {@code trimStops} stops. */
    static void apply(Bitmap bitmap, double refMid, double filmMid, double trimStops) {
        if (!Double.isFinite(refMid) || !Double.isFinite(filmMid)) return;
        if (refMid < 4 || filmMid < 4) return;
        double gamma = Math.log(refMid / 255.0) / Math.log(filmMid / 255.0);
        if (!Double.isFinite(gamma)) return;
        gamma = Math.max(MIN_GAMMA, Math.min(MAX_GAMMA, gamma));
        double gain = Math.pow(2, trimStops);
        if (Math.abs(gamma - 1) < DEADBAND && Math.abs(trimStops) < 0.01) return;
        int[] lut = new int[256];
        for (int i = 0; i < 256; i++) {
            double v = Math.pow(i / 255.0, gamma) * gain;
            lut[i] = (int) Math.round(Math.max(0, Math.min(1, v)) * 255);
        }
        final int width = bitmap.getWidth();
        RowBands.runBands(bitmap, (from, to, previous, next) -> {
            int[] row = new int[width];
            for (int y = from; y < to; y++) {
                bitmap.getPixels(row, 0, width, 0, y, width, 1);
                for (int x = 0; x < width; x++) {
                    int p = row[x];
                    row[x] = (p & 0xFF000000)
                        | (lut[(p >> 16) & 255] << 16)
                        | (lut[(p >> 8) & 255] << 8)
                        | lut[p & 255];
                }
                bitmap.setPixels(row, 0, width, 0, y, width, 1);
            }
        });
    }

    static String report(double refMid, double filmMid) {
        return "{\"refMid\":" + round(refMid) + ",\"filmMid\":" + round(filmMid) + "}";
    }

    private static String round(double v) {
        return Double.isFinite(v) ? String.valueOf(Math.round(v * 100) / 100.0) : "null";
    }
}