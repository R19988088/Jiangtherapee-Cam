package com.prismraw.camera;

import android.content.ContentResolver;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.BitmapRegionDecoder;
import android.graphics.Canvas;
import android.graphics.Matrix;
import android.graphics.Paint;
import android.graphics.Rect;
import android.graphics.RectF;
import android.media.ExifInterface;
import android.net.Uri;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.os.ParcelFileDescriptor;
import android.util.Log;
import android.view.View;

import java.io.IOException;
import java.io.InputStream;
import java.util.Locale;
import java.util.concurrent.Executor;

/** Refine the visible part of a JPEG while retaining the fitted image underneath. */
final class GalleryJpegDetail {
    private static final long MAX_PATCH_PIXELS = 6_291_456;
    private final View view;
    private final ContentResolver resolver;
    private final Uri uri;
    private final Executor worker;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final Runnable load = this::load;
    private Request wanted;
    private Patch patch;
    private boolean busy, closed, failed;
    // Only the worker opens, uses and closes the region decoder.
    private Source source;

    GalleryJpegDetail(View view, GalleryStore.Item item, Executor worker) {
        this.view = view;
        resolver = view.getContext().getContentResolver();
        uri = item.uri;
        this.worker = worker;
    }

    static boolean supports(GalleryStore.Item item) {
        if (item.video || item.raw) return false;
        String name = item.name.toLowerCase(Locale.ROOT);
        return item.mime.equals("image/jpeg") || name.endsWith(".jpg") || name.endsWith(".jpeg");
    }

    void update(RectF image, Bitmap base, int viewWidth, int viewHeight) {
        if (closed || failed) return;
        if (image.width() <= base.getWidth() * 1.05f
                && image.height() <= base.getHeight() * 1.05f) {
            wanted = null;
            patch = null;
            main.removeCallbacks(load);
            return;
        }
        RectF visible = new RectF(
            Math.max(0, -image.left / image.width()),
            Math.max(0, -image.top / image.height()),
            Math.min(1, (viewWidth - image.left) / image.width()),
            Math.min(1, (viewHeight - image.top) / image.height()));
        if (visible.isEmpty()) return;
        wanted = new Request(visible, image.width());
        schedule();
    }

    private void schedule() {
        if (wanted != null && !busy && !failed && !closed
                && (patch == null || !patch.covers(wanted))) {
            if (!main.hasCallbacks(load)) main.postDelayed(load, 40);
        } else {
            main.removeCallbacks(load);
        }
    }

    private void load() {
        Request request = wanted;
        if (request == null || closed || busy) return;
        busy = true;
        worker.execute(() -> {
            Patch decoded = null;
            try {
                if (source == null) source = new Source(resolver, uri);
                decoded = source.decode(request);
            } catch (IOException | RuntimeException e) {
                Log.w("JCamGalleryDetail", "Could not decode the JPEG region", e);
            }
            Patch result = decoded;
            main.post(() -> {
                busy = false;
                if (closed) return;
                if (result == null) {
                    failed = true;
                    return;
                }
                if (wanted != null && RectF.intersects(result.viewport, wanted.visible)
                        && (patch == null || !patch.covers(wanted) || result.sample < patch.sample)) {
                    patch = result;
                    view.invalidate();
                }
                schedule();
            });
        });
    }

    void draw(Canvas canvas, RectF image, Paint paint) {
        if (patch == null) return;
        canvas.save();
        canvas.translate(image.left, image.top);
        canvas.scale(image.width(), image.height());
        canvas.concat(patch.rawToUnit);
        canvas.drawBitmap(patch.bitmap, null, patch.rawBounds, paint);
        canvas.restore();
    }

    void close() {
        if (closed) return;
        closed = true;
        main.removeCallbacks(load);
        wanted = null;
        patch = null;
        worker.execute(() -> {
            if (source != null) {
                source.close();
                source = null;
            }
        });
    }

    private static final class Request {
        final RectF visible;
        final float displayWidth;

        Request(RectF visible, float displayWidth) {
            this.visible = visible;
            this.displayWidth = displayWidth;
        }
    }

    private static final class Patch {
        final Bitmap bitmap;
        final RectF rawBounds, viewport;
        final Matrix rawToUnit;
        final int sample;
        final float requestedWidth;

        Patch(Bitmap bitmap, RectF rawBounds, Matrix rawToUnit, int sample, Request request) {
            this.bitmap = bitmap;
            this.rawBounds = rawBounds;
            this.rawToUnit = rawToUnit;
            this.sample = sample;
            requestedWidth = request.displayWidth;
            viewport = new RectF(rawBounds);
            rawToUnit.mapRect(viewport);
            viewport.intersect(0f, 0f, 1f, 1f);
            viewport.left = Math.max(0f, viewport.left - 1e-6f);
            viewport.top = Math.max(0f, viewport.top - 1e-6f);
            viewport.right = Math.min(1f, viewport.right + 1e-6f);
            viewport.bottom = Math.min(1f, viewport.bottom + 1e-6f);
        }

        boolean covers(Request request) {
            return (sample == 1 || request.displayWidth <= requestedWidth * 1.15f)
                && viewport.contains(request.visible);
        }
    }

    private static final class Source {
        final ParcelFileDescriptor descriptor;
        final BitmapRegionDecoder decoder;
        final Matrix rawToUnit, unitToRaw;
        final int width, height, orientedWidth;

        Source(ContentResolver resolver, Uri uri) throws IOException {
            int orientation = ExifInterface.ORIENTATION_NORMAL;
            try (InputStream exifStream = resolver.openInputStream(uri)) {
                if (exifStream != null) {
                    orientation = new ExifInterface(exifStream).getAttributeInt(
                        ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL);
                }
            }
            descriptor = resolver.openFileDescriptor(uri, "r");
            if (descriptor == null) throw new IOException("Could not open JPEG");
            try {
                decoder = Build.VERSION.SDK_INT >= 31
                    ? BitmapRegionDecoder.newInstance(descriptor)
                    : BitmapRegionDecoder.newInstance(descriptor.getFileDescriptor(), false);
                if (decoder == null) throw new IOException("JPEG has no region decoder");
            } catch (IOException | RuntimeException e) {
                descriptor.close();
                throw e;
            }
            width = decoder.getWidth();
            height = decoder.getHeight();
            orientedWidth = orientation >= 5 && orientation <= 8 ? height : width;
            rawToUnit = orientationMatrix(width, height, orientation);
            unitToRaw = new Matrix();
            rawToUnit.invert(unitToRaw);
        }

        Patch decode(Request request) {
            float step = orientedWidth / request.displayWidth;
            int sample = Integer.highestOneBit(Math.max(1, (int)step));
            RectF bounds = new RectF(request.visible);
            bounds.inset(-bounds.width() * .12f, -bounds.height() * .12f);
            unitToRaw.mapRect(bounds);
            Rect crop = aligned(bounds, sample);
            if (patchPixels(crop, sample) > MAX_PATCH_PIXELS) {
                bounds.set(request.visible);
                unitToRaw.mapRect(bounds);
                crop = aligned(bounds, sample);
            }
            while (patchPixels(crop, sample) > MAX_PATCH_PIXELS) {
                sample *= 2;
                crop = aligned(bounds, sample);
            }
            BitmapFactory.Options options = new BitmapFactory.Options();
            options.inSampleSize = sample;
            options.inPreferredConfig = Bitmap.Config.ARGB_8888;
            long start = android.os.SystemClock.elapsedRealtime();
            Bitmap bitmap = decoder.decodeRegion(crop, options);
            if (bitmap == null) return null;
            Log.d("JCamGalleryDetail", width + "x" + height + " crop=" + crop.toShortString()
                + " sample=" + sample + " bitmap=" + bitmap.getWidth() + "x" + bitmap.getHeight()
                + " ms=" + (android.os.SystemClock.elapsedRealtime() - start));
            return new Patch(bitmap, new RectF(crop), rawToUnit, sample, request);
        }

        private Rect aligned(RectF bounds, int sample) {
            return new Rect(
                Math.max(0, (int)Math.floor(bounds.left / sample) * sample),
                Math.max(0, (int)Math.floor(bounds.top / sample) * sample),
                Math.min(width, (int)Math.ceil(bounds.right / sample) * sample),
                Math.min(height, (int)Math.ceil(bounds.bottom / sample) * sample));
        }

        private static long patchPixels(Rect crop, int sample) {
            return ((crop.width() + (long)sample - 1) / sample)
                * ((crop.height() + (long)sample - 1) / sample);
        }

        void close() {
            decoder.recycle();
            try {
                descriptor.close();
            } catch (IOException e) {
                Log.w("JCamGalleryDetail", "Could not close JPEG", e);
            }
        }
    }

    // Three original image corners mapped to the oriented image's normalized coordinates.
    static Matrix orientationMatrix(int width, int height, int orientation) {
        float[] dest;
        switch (orientation) {
            case ExifInterface.ORIENTATION_FLIP_HORIZONTAL: dest = new float[]{1,0, 0,0, 1,1}; break;
            case ExifInterface.ORIENTATION_ROTATE_180: dest = new float[]{1,1, 0,1, 1,0}; break;
            case ExifInterface.ORIENTATION_FLIP_VERTICAL: dest = new float[]{0,1, 1,1, 0,0}; break;
            case ExifInterface.ORIENTATION_TRANSPOSE: dest = new float[]{0,0, 0,1, 1,0}; break;
            case ExifInterface.ORIENTATION_ROTATE_90: dest = new float[]{1,0, 1,1, 0,0}; break;
            case ExifInterface.ORIENTATION_TRANSVERSE: dest = new float[]{1,1, 1,0, 0,1}; break;
            case ExifInterface.ORIENTATION_ROTATE_270: dest = new float[]{0,1, 0,0, 1,1}; break;
            default: dest = new float[]{0,0, 1,0, 0,1};
        }
        Matrix transform = new Matrix();
        transform.setPolyToPoly(new float[]{0,0, width,0, 0,height}, 0, dest, 0, 3);
        return transform;
    }
}
