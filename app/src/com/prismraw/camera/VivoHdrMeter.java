package com.prismraw.camera;

import android.graphics.ImageFormat;
import android.graphics.Rect;
import android.hardware.camera2.CameraCharacteristics;
import android.hardware.camera2.CaptureResult;
import android.media.Image;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;

/** Supplies Bayer metering statistics to the PD2547MA exposure calculation. */
final class VivoHdrMeter {
    private static final int GRID_X = 64;
    private static final int GRID_Y = 48;
    private static final int BINS = 1024;
    private static final float BINS_PER_LUMA = BINS / 256f;
    private static final long RAW_HDR_SCENE = 0xe00000L;
    private static final VivoHdrTuning.Mode[] ROOT = {new VivoHdrTuning.Mode(0, 0)};
    private static final String[] CALIBRATIONS = {"imx09a", "wide_imx06c", "s5khpe", "imx09e"};

    private VivoHdrMeter() {}

    static final class Stats {
        final VivoRawHdrExposure.Histogram histogram;
        final float average, center;

        Stats(int[][] counts, float average, float center) {
            this.histogram = VivoRawHdrExposure.Histogram.fromCounts(counts, true);
            this.average = average;
            this.center = center;
        }
    }

    static String calibration(int lensRole) { return CALIBRATIONS[lensRole]; }

    static Stats sample(Image image, CameraCharacteristics characteristics, CaptureResult result) throws IOException {
        Image.Plane plane = image.getPlanes()[0];
        boolean packed = image.getFormat() == ImageFormat.RAW10;
        if (!packed && (image.getFormat() != ImageFormat.RAW_SENSOR || plane.getPixelStride() != 2))
            throw new IOException("不支持的测光 RAW 格式");
        return sample(plane.getBuffer(), packed, plane.getRowStride(), image.getWidth(), image.getHeight(),
                VivoHdrBurst.activeArea(characteristics, image.getWidth(), image.getHeight()),
                VivoHdrBurst.cfa(characteristics), VivoHdrBurst.black(characteristics, result),
                VivoHdrBurst.white(characteristics, result, image.getFormat()));
    }

    static Stats sample(ByteBuffer raw, boolean packed, int stride, int width, int height,
                        Rect area, String cfa, float[] black, int white) throws IOException {
        ByteBuffer data = raw.slice().order(ByteOrder.LITTLE_ENDIAN);
        int rowBytes = packed ? width / 4 * 5 : width * 2;
        if (stride < rowBytes || (long) (height - 1) * stride + rowBytes > data.remaining())
            throw new IOException("测光 RAW 行格式不完整");
        float[] scales = new float[4];
        for (int i = 0; i < 4; i++) {
            if (!(white > black[i]) || !Float.isFinite(black[i])) throw new IOException("测光 RAW 黑白位无效");
            scales[i] = BINS / (white - black[i]);
        }
        int[][] counts = new int[3][BINS];
        int greenSum = 0, centerSum = 0;
        for (int v = 0; v < GRID_Y; v++) {
            int y = area.top + 2 * ((2 * v + 1) * (area.height() / 2) / (2 * GRID_Y));
            for (int u = 0; u < GRID_X; u++) {
                int x = area.left + 2 * ((2 * u + 1) * (area.width() / 2) / (2 * GRID_X));
                boolean center = u >= GRID_X / 4 && u < GRID_X * 3 / 4
                        && v >= GRID_Y / 4 && v < GRID_Y * 3 / 4;
                for (int dy = 0; dy < 2; dy++) for (int dx = 0; dx < 2; dx++) {
                    int column = x + dx, row = y + dy;
                    int phase = (row & 1) * 2 + (column & 1);
                    char color = cfa.charAt(phase);
                    int channel = color == 'G' ? 1 : color == 'R' ? 0 : 2;
                    int at = row * stride;
                    int value;
                    if (packed) {
                        int group = at + (column / 4) * 5;
                        int lane = column & 3;
                        value = (Byte.toUnsignedInt(data.get(group + lane)) << 2)
                                | ((Byte.toUnsignedInt(data.get(group + 4)) >> (2 * lane)) & 3);
                    } else {
                        value = Short.toUnsignedInt(data.getShort(at + column * 2));
                    }
                    int bin = Math.min(BINS - 1, Math.max(0, (int) ((value - black[phase]) * scales[phase])));
                    counts[channel][bin]++;
                    if (channel == 1) {
                        greenSum += bin;
                        if (center) centerSum += bin;
                    }
                }
            }
        }
        return new Stats(counts, (greenSum / (2f * GRID_X * GRID_Y) + .5f) / BINS_PER_LUMA,
                (centerSum / (.5f * GRID_X * GRID_Y) + .5f) / BINS_PER_LUMA);
    }

    static final class Decision {
        final VivoMaae.Bracket bracket;
        final VivoRawHdrExposure.Result scene;

        Decision(VivoMaae.Bracket bracket, VivoRawHdrExposure.Result scene) {
            this.bracket = bracket;
            this.scene = scene;
        }
    }

    static Decision calculate(VivoHdrTuning tuning, Stats stats, float lux, VivoHdrSchedule.Frame preview,
                              VivoHdrSchedule.Sensor sensor, int antiBandingHz, boolean separateFarExposure) {
        // The Camera2 adapter selects the root module for the corresponding lens role.
        // One RAW stream supplies both histograms. Unavailable ISP gains are unity.
        VivoRawHdrExposure.State input = new VivoRawHdrExposure.State();
        input.lux = Float.isFinite(lux) ? Math.max(0f, lux) : 0f;
        input.average = stats.average;
        input.center = stats.center;
        input.shortDrc = input.baseDrc = input.darkboost = input.alternateDrc = 1f;
        input.boost = input.realGain = input.gainA = input.gainB = 1f;
        input.crop = new float[]{0f, 0f, 1f, 1f};
        input.faces = new float[0][];
        input.scene = RAW_HDR_SCENE;
        input.mode = VivoMaae.sceneRunMode(input.scene, 0);
        VivoRawHdrExposure.Result scene = tuning.calculate(ROOT, false, input, stats.histogram, stats.histogram);

        VivoMaae.Scene metrics = new VivoMaae.Scene();
        metrics.mode = input.mode;
        metrics.baselineSensitivity = metrics.hdrSensitivity = preview.sensitivity;
        metrics.safeEv = scene.safeEv;
        metrics.overexposed = scene.overexposed;
        metrics.previousSensitivity = (float) (preview.sensitivity * Math.pow(2.0, scene.faceCorrection));
        VivoMaae.BaseInput baseline = new VivoMaae.BaseInput();
        baseline.previewTimeNs = preview.timeNs;
        baseline.previewGain = preview.gain;
        VivoMaae.BaseAdjustment adjustment = new VivoMaae.BaseAdjustment();
        adjustment.vaeMinimumGain = sensor.minGain;
        adjustment.periodNs = antiBandingHz == 50 ? 10_000_000f : antiBandingHz == 60 ? 8_333_333f : 0f;
        adjustment.antiBanding = adjustment.periodNs > 0f;
        VivoMaae.ShortInput shorter = new VivoMaae.ShortInput();
        shorter.separateFarExposure = separateFarExposure;
        shorter.hdrRatio = 1f;
        shorter.requestedEv = scene.negativeOffset;
        VivoHdrTuning.Module common = tuning.select(VivoHdrTuning.COMMON, ROOT);
        float maxGain = sensor.maxIso / 50f;
        VivoMaae.Bracket bracket = VivoMaae.calculate(metrics, new VivoMaae.Context(), baseline, adjustment,
                common.reductionTuning(), common.shortTuning(), shorter, tuning.exposureTables(VivoHdrTuning.RAW_TABLE, ROOT),
                tuning.exposureTables(VivoHdrTuning.NICE_TABLE, ROOT), tuning.blurKnots(ROOT), common.evGaps(0),
                maxGain, Math.min(sensor.maxNs, common.maximumLongExposureTimeNs()), scene.longEv, maxGain, maxGain);
        return new Decision(bracket, scene);
    }
}
