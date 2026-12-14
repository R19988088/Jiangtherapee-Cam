package com.prismraw.camera;

import android.content.SharedPreferences;
import android.graphics.Bitmap;

/** Fast capture-time chroma/luma denoise on the final 8-bit bitmap. */
final class JpegDenoise {
    private JpegDenoise() {}

    static int clamp(int value) {
        return Math.max(0, Math.min(100, value));
    }

    static int[] read(SharedPreferences preferences) {
        return new int[]{
            clamp(preferences.getInt("jpegColorNr", 0)),
            clamp(preferences.getInt("jpegLumaNr", 0))
        };
    }

    static void save(SharedPreferences preferences, int color, int luma) {
        preferences.edit().putInt("jpegColorNr", clamp(color))
            .putInt("jpegLumaNr", clamp(luma)).apply();
    }

    static void apply(Bitmap bitmap, int color, int luma) {
        color = clamp(color); luma = clamp(luma);
        if (color == 0 && luma == 0) return;
        final int width = bitmap.getWidth(), height = bitmap.getHeight();
        if (width < 3 || height < 3) return;
        final double colorWeight = color / 100.0 * 0.90;
        final double lumaWeight = luma / 100.0 * 0.85;
        RowBands.runBands(bitmap, (from, to, previous, next) -> {
            int[] rawPrev = new int[width], rawCur = new int[width], rawNext = new int[width];
            int[] gPrev = new int[width], gCur = new int[width], gNext = new int[width];
            int[] rPrev = new int[width], rCur = new int[width], rNext = new int[width];
            int[] bPrev = new int[width], bCur = new int[width], bNext = new int[width];
            int[] out = new int[width];
            if (previous == null) read(bitmap, rawPrev, from, width);
            else System.arraycopy(previous, 0, rawPrev, 0, width);
            read(bitmap, rawCur, from, width);
            if (from + 1 < to) read(bitmap, rawNext, from + 1, width);
            else if (next != null) System.arraycopy(next, 0, rawNext, 0, width);
            else read(bitmap, rawNext, to - 1, width);
            horizontal(rawPrev, gPrev, rPrev, bPrev, width);
            horizontal(rawCur, gCur, rCur, bCur, width);
            horizontal(rawNext, gNext, rNext, bNext, width);
            for (int y = from; y < to; y++) {
                for (int x = 0; x < width; x++) {
                    int p = rawCur[x];
                    int r = (p >> 16) & 255, g = (p >> 8) & 255, b = p & 255;
                    int blurG = (gPrev[x] + gCur[x] + gNext[x]) / 3;
                    int diff = Math.abs(g - blurG);
                    double edge = Math.max(0.0, 1.0 - diff / 22.0);
                    double wl = lumaWeight * edge;
                    int outG = (int) Math.round(g * (1.0 - wl) + blurG * wl);
                    int dr = r - g, db = b - g;
                    int blurR = (rPrev[x] + rCur[x] + rNext[x]) / 3;
                    int blurB = (bPrev[x] + bCur[x] + bNext[x]) / 3;
                    int outR = outG + (int) Math.round(dr * (1.0 - colorWeight) + blurR * colorWeight);
                    int outB = outG + (int) Math.round(db * (1.0 - colorWeight) + blurB * colorWeight);
                    out[x] = 0xff000000 | (clamp8(outR) << 16) | (clamp8(outG) << 8) | clamp8(outB);
                }
                bitmap.setPixels(out, 0, width, 0, y, width, 1);
                int[] swapRaw = rawPrev; rawPrev = rawCur; rawCur = rawNext; rawNext = swapRaw;
                int source = y + 2;
                if (source < to) read(bitmap, rawNext, source, width);
                else if (source == to && next != null) System.arraycopy(next, 0, rawNext, 0, width);
                else read(bitmap, rawNext, to - 1, width);
                int[] swap = gPrev; gPrev = gCur; gCur = gNext; gNext = swap;
                swap = rPrev; rPrev = rCur; rCur = rNext; rNext = swap;
                swap = bPrev; bPrev = bCur; bCur = bNext; bNext = swap;
                horizontal(rawNext, gNext, rNext, bNext, width);
            }
        });
    }

    private static void read(Bitmap bitmap, int[] row, int y, int width) {
        bitmap.getPixels(row, 0, width, 0, y, width, 1);
    }

    /** Horizontal 3-tap blur: G as luma, R-G and B-G as chroma. */
    private static void horizontal(int[] row, int[] g, int[] dr, int[] db, int width) {
        for (int x = 0; x < width; x++) {
            int x0 = x == 0 ? 0 : x - 1, x2 = x == width - 1 ? width - 1 : x + 1;
            int p0 = row[x0], p1 = row[x], p2 = row[x2];
            int g0 = (p0 >> 8) & 255, g1 = (p1 >> 8) & 255, g2 = (p2 >> 8) & 255;
            g[x] = (g0 + g1 + g2) / 3;
            dr[x] = (((p0 >> 16) & 255) - g0 + ((p1 >> 16) & 255) - g1 + ((p2 >> 16) & 255) - g2) / 3;
            db[x] = ((p0 & 255) - g0 + (p1 & 255) - g1 + (p2 & 255) - g2) / 3;
        }
    }

    private static int clamp8(int value) {
        return value < 0 ? 0 : value > 255 ? 255 : value;
    }
}
