package com.prismraw.camera;

import android.graphics.ImageFormat;
import android.hardware.camera2.CameraCharacteristics;
import android.hardware.camera2.CaptureResult;
import android.media.Image;
import android.util.LongSparseArray;

import java.io.IOException;
import java.nio.ByteBuffer;

/** Owns the bounded RAW copies for one equal-exposure Camera2 burst. */
final class JsrSfBurst {
    static final int FRAME_COUNT = 10;
    private static final long MAX_RAW_BYTES = 320L * 1024 * 1024;

    static final class Frame {
        final ByteBuffer pixels;
        final int width, height, format;

        Frame(Image image) throws IOException {
            width = image.getWidth();
            height = image.getHeight();
            format = image.getFormat();
            Image.Plane plane = image.getPlanes()[0];
            int rowBytes = format == ImageFormat.RAW10 ? width / 4 * 5 : width * 2;
            int stride = plane.getRowStride();
            ByteBuffer source = plane.getBuffer().slice();
            if (stride < rowBytes || (long)(height - 1) * stride + rowBytes > source.remaining()
                    || (format == ImageFormat.RAW_SENSOR && plane.getPixelStride() != 2)) {
                throw new IOException("RAW 行格式不完整");
            }
            pixels = ByteBuffer.allocateDirect(rowBytes * height);
            if (stride == rowBytes) {
                source.limit(rowBytes * height);
                pixels.put(source);
            } else {
                for (int y = 0; y < height; y++) {
                    source.limit(y * stride + rowBytes);
                    source.position(y * stride);
                    pixels.put(source);
                }
            }
            pixels.flip();
        }

        ByteBuffer unpacked() throws IOException {
            ByteBuffer source = pixels.asReadOnlyBuffer();
            return format == ImageFormat.RAW10 ? RawStore.unpackRaw10(source, width, height, width / 4 * 5) : source;
        }
    }

    final CameraCharacteristics characteristics;
    final int orientation;
    final long shutterAt;
    final boolean tca, artifact;
    final long[] timestamps = new long[FRAME_COUNT];
    final Frame[] frames = new Frame[FRAME_COUNT];
    final CaptureResult[] results = new CaptureResult[FRAME_COUNT];
    private final LongSparseArray<Frame> images = new LongSparseArray<>(FRAME_COUNT);
    private final long discardThrough;
    long submittedAt, firstStartedAt;
    int received;

    JsrSfBurst(CameraCharacteristics characteristics, int orientation, long shutterAt, long discardThrough,
               boolean tca, boolean artifact) {
        this.tca = tca;
        this.artifact = artifact;
        this.characteristics = characteristics;
        this.orientation = orientation;
        this.shutterAt = shutterAt;
        this.discardThrough = discardThrough;
    }

    static boolean supports(int format, int width, int height) {
        if (width < 256 || height < 256 || (width & 1) != 0 || (height & 1) != 0) return false;
        if (format != ImageFormat.RAW_SENSOR && (format != ImageFormat.RAW10 || width % 4 != 0)) return false;
        long rowBytes = format == ImageFormat.RAW10 ? width / 4L * 5 : width * 2L;
        return rowBytes * height * FRAME_COUNT <= Math.min(MAX_RAW_BYTES, Runtime.getRuntime().maxMemory() / 2);
    }

    void image(Image image) throws IOException {
        long timestamp = image.getTimestamp();
        if (timestamp <= discardThrough) return;
        for (int i = 0; i < FRAME_COUNT; i++) {
            if (timestamps[i] != timestamp || results[i] == null) continue;
            if (frames[i] == null) {
                frames[i] = new Frame(image);
                received++;
            }
            return;
        }
        if (images.get(timestamp) != null) return;
        if (images.size() + received == FRAME_COUNT) throw new IOException("收到额外的 RAW 帧");
        images.put(timestamp, new Frame(image));
    }

    void result(int index, CaptureResult result) throws IOException {
        Long timestamp = result.get(CaptureResult.SENSOR_TIMESTAMP);
        Long exposure = result.get(CaptureResult.SENSOR_EXPOSURE_TIME);
        Integer iso = result.get(CaptureResult.SENSOR_SENSITIVITY);
        if (timestamp == null || timestamp <= discardThrough || exposure == null || exposure <= 0
                || exposure > CameraEngine.MAX_SHUTTER_NS || iso == null || iso <= 0) {
            throw new IOException("缺少有效的 RAW 时间戳或实测曝光");
        }
        if (results[index] != null) throw new IOException("RAW 拍摄结果重复");
        timestamps[index] = timestamp;
        results[index] = result;
        Frame frame = images.get(timestamp);
        if (frame != null) {
            images.remove(timestamp);
            frames[index] = frame;
            received++;
        }
    }

    boolean equalExposure() {
        long exposure = results[0].get(CaptureResult.SENSOR_EXPOSURE_TIME);
        int iso = results[0].get(CaptureResult.SENSOR_SENSITIVITY);
        for (int i = 1; i < FRAME_COUNT; i++) {
            long next = results[i].get(CaptureResult.SENSOR_EXPOSURE_TIME);
            if (Math.abs(next - exposure) > Math.max(1000, exposure * .005)
                    || results[i].get(CaptureResult.SENSOR_SENSITIVITY) != iso) return false;
        }
        return true;
    }
}
