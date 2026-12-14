package com.prismraw.camera;

import android.content.SharedPreferences;
import android.graphics.Bitmap;

/** Capture-time JPEG tone applied after the native renderer and before JPEG encoding. */
final class JpegTone {
    static final int DEFAULT_CONTRAST = -10;
    static final int DEFAULT_HIGHLIGHTS = -15;
    static final int DEFAULT_SHADOWS = 10;

    private JpegTone() {}

    static int clamp(int value) {
        return Math.max(-100, Math.min(100, value));
    }

    static int[] read(SharedPreferences preferences) {
        return new int[]{
            clamp(preferences.getInt("jpegContrast", DEFAULT_CONTRAST)),
            clamp(preferences.getInt("jpegHighlights", DEFAULT_HIGHLIGHTS)),
            clamp(preferences.getInt("jpegShadows", DEFAULT_SHADOWS))
        };
    }

    static void save(SharedPreferences preferences, int contrast, int highlights, int shadows) {
        preferences.edit().putInt("jpegContrast", clamp(contrast))
            .putInt("jpegHighlights", clamp(highlights))
            .putInt("jpegShadows", clamp(shadows)).apply();
    }

    /** Gamma-space tone shift, one row at a time so no second full-size bitmap is allocated. */
    static void apply(Bitmap bitmap, int contrast, int highlights, int shadows) {
        if (contrast == 0 && highlights == 0 && shadows == 0) return;
        int[] delta = new int[256];
        for (int i = 0; i < 256; i++) {
            double v = i / 255.0, t = v;
            if (contrast != 0) t = 0.5 + (t - 0.5) * (1.0 + contrast / 100.0 * 0.70);
            t = Math.max(0, Math.min(1, t));
            if (shadows != 0) {
                double w = 1.0 - t;
                t += shadows / 100.0 * 0.32 * w * w * w;
            }
            if (highlights != 0) {
                double w = t;
                t += highlights / 100.0 * 0.32 * w * w * w;
            }
            t = Math.max(0, Math.min(1, t));
            delta[i] = (int) Math.round((t - v) * 255);
        }
        final int width = bitmap.getWidth();
        RowBands.runBands(bitmap, (from, to, previous, next) -> {
            int[] row = new int[width];
            for (int y = from; y < to; y++) {
                bitmap.getPixels(row, 0, width, 0, y, width, 1);
                for (int x = 0; x < width; x++) {
                    int p = row[x], r = (p >> 16) & 255, g = (p >> 8) & 255, b = p & 255;
                    int luma = (r * 54 + g * 183 + b * 19) >> 8;
                    int d = delta[luma];
                    r = clamp8(r + d); g = clamp8(g + d); b = clamp8(b + d);
                    row[x] = 0xff000000 | (r << 16) | (g << 8) | b;
                }
                bitmap.setPixels(row, 0, width, 0, y, width, 1);
            }
        });
    }

    private static int clamp8(int value) {
        return value < 0 ? 0 : value > 255 ? 255 : value;
    }
}
