package com.prismraw.camera;

import android.content.Context;
import android.content.SharedPreferences;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Canvas;
import android.graphics.Matrix;
import android.graphics.Paint;
import android.media.ExifInterface;

import java.io.BufferedOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;

/**
 * 低配一瞬：不做分割/风格/Colorfix 三段推理，只把取景器那张 17^3 LUT 按三线性插值
 * 铺到全分辨率，一次性出图。输出仍是 4096x3072，和完整版同尺寸。
 */
final class LutInstant {
    static final int WIDTH = 4096, HEIGHT = 3072;
    private static final int GRID = 17, STEP = 15;

    static File render(Context context, File input, File out, String preset) throws Exception {
        Bitmap source = decode(input);
        Bitmap target = null;
        try {
            target = fit(source);
            source.recycle();
            source = null;
            apply(target, table(context, preset));
            SharedPreferences prefs = context.getSharedPreferences("preferences", 0);
            int[] noise = JpegDenoise.read(prefs);
            JpegDenoise.apply(target, noise[0], noise[1]);
            int[] tone = JpegTone.read(prefs);
            JpegTone.apply(target, tone[0], tone[1], tone[2]);
            JpegVignette.apply(target, JpegVignette.read(prefs)[0]);
            File jpeg = new File(out, "result.jpg");
            try (OutputStream stream = new BufferedOutputStream(new FileOutputStream(jpeg), 1 << 20)) {
                if (!target.compress(Bitmap.CompressFormat.JPEG, 95, stream)) throw new IOException("JPEG 编码失败");
            }
            return jpeg;
        } finally {
            if (source != null) source.recycle();
            if (target != null) target.recycle();
        }
    }

    private static Bitmap decode(File file) throws IOException {
        BitmapFactory.Options bounds = new BitmapFactory.Options();
        bounds.inJustDecodeBounds = true;
        BitmapFactory.decodeFile(file.getPath(), bounds);
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) throw new IOException("这张原图不支持低配模式，请用 JPG / PNG");
        int sample = 1;
        while (bounds.outWidth / (sample * 2) >= WIDTH && bounds.outHeight / (sample * 2) >= HEIGHT) sample *= 2;
        BitmapFactory.Options options = new BitmapFactory.Options();
        options.inSampleSize = sample;
        options.inPreferredConfig = Bitmap.Config.ARGB_8888;
        Bitmap bitmap = BitmapFactory.decodeFile(file.getPath(), options);
        if (bitmap == null) throw new IOException("无法解码这张原图");
        int degrees = 0;
        try {
            int orientation = new ExifInterface(file.getPath())
                .getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL);
            if (orientation == ExifInterface.ORIENTATION_ROTATE_90) degrees = 90;
            else if (orientation == ExifInterface.ORIENTATION_ROTATE_180) degrees = 180;
            else if (orientation == ExifInterface.ORIENTATION_ROTATE_270) degrees = 270;
        } catch (Exception ignored) {}
        if (degrees == 0) return bitmap;
        Matrix matrix = new Matrix();
        matrix.postRotate(degrees);
        Bitmap upright = Bitmap.createBitmap(bitmap, 0, 0, bitmap.getWidth(), bitmap.getHeight(), matrix, true);
        if (upright != bitmap) bitmap.recycle();
        return upright;
    }

    private static Bitmap fit(Bitmap source) {
        Bitmap target = Bitmap.createBitmap(WIDTH, HEIGHT, Bitmap.Config.ARGB_8888);
        float scale = Math.max((float) WIDTH / source.getWidth(), (float) HEIGHT / source.getHeight());
        Matrix matrix = new Matrix();
        matrix.setScale(scale, scale);
        matrix.postTranslate((WIDTH - source.getWidth() * scale) / 2f, (HEIGHT - source.getHeight() * scale) / 2f);
        new Canvas(target).drawBitmap(source, matrix, new Paint(Paint.FILTER_BITMAP_FLAG | Paint.DITHER_FLAG));
        return target;
    }

    private static int[] table(Context context, String preset) throws IOException {
        Bitmap map;
        try (InputStream stream = context.getAssets().open("instant-preview/" + (preset.equals("low") ? "low" : "high") + ".png")) {
            BitmapFactory.Options options = new BitmapFactory.Options();
            options.inScaled = false;
            map = BitmapFactory.decodeStream(stream, null, options);
        }
        if (map == null || map.getWidth() != GRID * GRID || map.getHeight() != GRID) throw new IOException("预览 LUT 尺寸异常");
        int[] pixels = new int[GRID * GRID * GRID];
        map.getPixels(pixels, 0, map.getWidth(), 0, 0, map.getWidth(), map.getHeight());
        map.recycle();
        int[] table = new int[pixels.length];
        for (int green = 0; green < GRID; green++) {
            for (int blue = 0; blue < GRID; blue++) {
                for (int red = 0; red < GRID; red++) {
                    table[(green * GRID + blue) * GRID + red] = pixels[green * GRID * GRID + blue * GRID + red];
                }
            }
        }
        return table;
    }

    private static void apply(Bitmap bitmap, int[] table) throws InterruptedException {
        int width = bitmap.getWidth(), height = bitmap.getHeight();
        int threads = Math.max(1, Math.min(8, Runtime.getRuntime().availableProcessors()));
        Thread[] workers = new Thread[threads];
        for (int i = 0; i < threads; i++) {
            final int from = height * i / threads, to = height * (i + 1) / threads;
            workers[i] = new Thread(() -> {
                int[] row = new int[width];
                for (int y = from; y < to; y++) {
                    bitmap.getPixels(row, 0, width, 0, y, width, 1);
                    for (int x = 0; x < width; x++) row[x] = sample(row[x], table);
                    bitmap.setPixels(row, 0, width, 0, y, width, 1);
                }
            });
            workers[i].start();
        }
        for (Thread worker : workers) worker.join();
    }

    private static int sample(int color, int[] table) {
        int red = (color >> 16) & 255, green = (color >> 8) & 255, blue = color & 255;
        float rf = red * (STEP / 255f), gf = green * (STEP / 255f), bf = blue * (STEP / 255f);
        int r0 = (int) rf, g0 = (int) gf, b0 = (int) bf;
        int r1 = r0 < STEP ? r0 + 1 : STEP, g1 = g0 < STEP ? g0 + 1 : STEP, b1 = b0 < STEP ? b0 + 1 : STEP;
        float dr = rf - r0, dg = gf - g0, db = bf - b0;
        int a00 = g0 * GRID * GRID + b0 * GRID, a10 = g0 * GRID * GRID + b1 * GRID;
        int a01 = g1 * GRID * GRID + b0 * GRID, a11 = g1 * GRID * GRID + b1 * GRID;
        int c000 = table[a00 + r0], c001 = table[a00 + r1];
        int c010 = table[a10 + r0], c011 = table[a10 + r1];
        int c100 = table[a01 + r0], c101 = table[a01 + r1];
        int c110 = table[a11 + r0], c111 = table[a11 + r1];
        int packed = 0xff000000;
        for (int shift = 16; shift >= 0; shift -= 8) {
            float v000 = (c000 >> shift) & 255, v001 = (c001 >> shift) & 255;
            float v010 = (c010 >> shift) & 255, v011 = (c011 >> shift) & 255;
            float v100 = (c100 >> shift) & 255, v101 = (c101 >> shift) & 255;
            float v110 = (c110 >> shift) & 255, v111 = (c111 >> shift) & 255;
            float low = v000 + (v001 - v000) * dr, high = v010 + (v011 - v010) * dr;
            float near = low + (high - low) * db;
            low = v100 + (v101 - v100) * dr;
            high = v110 + (v111 - v110) * dr;
            float far = low + (high - low) * db;
            int value = Math.round(near + (far - near) * dg);
            packed |= (value < 0 ? 0 : Math.min(value, 255)) << shift;
        }
        return packed;
    }
}
