package com.prismraw.camera;

import android.content.SharedPreferences;
import android.graphics.Bitmap;

/** Capture-time radial vignette applied to the final 8-bit bitmap. */
final class JpegVignette {
    static final int DEFAULT_AMOUNT = 0;

    private JpegVignette() {}

    static int clamp(int value) {
        return Math.max(0, Math.min(100, value));
    }

    static int[] read(SharedPreferences preferences) {
        return new int[]{clamp(preferences.getInt("jpegVignette", DEFAULT_AMOUNT))};
    }

    static void save(SharedPreferences preferences, int amount) {
        preferences.edit().putInt("jpegVignette", clamp(amount)).apply();
    }

    /**
     * Darkens the frame toward the corners. The gain table is indexed by squared
     * normalized radius, so no sqrt or full-size gain map is needed per pixel.
     */
    static void apply(Bitmap bitmap, int amount) {
        amount = clamp(amount);
        if (amount == 0) return;
        int width = bitmap.getWidth(), height = bitmap.getHeight();
        if (width < 3 || height < 3) return;

        final int lutSize = 1024;
        int[] lut = new int[lutSize];
        double strength = amount / 100.0 * 0.55;
        double inner = 0.42 * 0.42;
        double outer = 1.42 * 1.42;
        for (int i = 0; i < lutSize; i++) {
            double d2 = i * 2.0 / (lutSize - 1);
            double t = (d2 - inner) / (outer - inner);
            t = t < 0 ? 0 : t > 1 ? 1 : t;
            double smooth = t * t * (3 - 2 * t);
            lut[i] = (int) Math.round(256.0 * (1.0 - strength * smooth));
        }

        double cx = (width - 1) * 0.5, cy = (height - 1) * 0.5;
        double rx = Math.max(1.0, cx), ry = Math.max(1.0, cy);
        double[] ux2 = new double[width];
        for (int x = 0; x < width; x++) {
            double ux = (x - cx) / rx;
            ux2[x] = ux * ux;
        }
        RowBands.runBands(bitmap, (from, to, previous, next) -> {
            int[] row = new int[width];
            for (int y = from; y < to; y++) {
                double vy = (y - cy) / ry;
                double vy2 = vy * vy;
                bitmap.getPixels(row, 0, width, 0, y, width, 1);
                for (int x = 0; x < width; x++) {
                    double d2 = ux2[x] + vy2;
                    int index = (int) (d2 * 0.5 * (lutSize - 1));
                    if (index >= lutSize) index = lutSize - 1;
                    int gain = lut[index];
                    int p = row[x];
                    int r = (p >> 16) & 255, g = (p >> 8) & 255, b = p & 255;
                    row[x] = 0xff000000 | (((r * gain) >> 8) << 16)
                        | (((g * gain) >> 8) << 8) | ((b * gain) >> 8);
                }
                bitmap.setPixels(row, 0, width, 0, y, width, 1);
            }
        });
    }
}
