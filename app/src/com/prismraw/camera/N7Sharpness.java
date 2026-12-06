package com.prismraw.camera;

import android.graphics.ImageFormat;
import android.hardware.camera2.CameraCharacteristics;
import android.hardware.camera2.CaptureResult;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.util.Arrays;

final class N7Sharpness {
    private static final int COLS = 4, ROWS = 3, REGIONS = COLS * ROWS;

    static Selection select(JsrSfBurst burst) throws IOException {
        Integer cfa = burst.characteristics.get(CameraCharacteristics.SENSOR_INFO_COLOR_FILTER_ARRANGEMENT);
        Integer staticWhite = burst.characteristics.get(CameraCharacteristics.SENSOR_INFO_WHITE_LEVEL);
        int count = burst.frames.length;
        double[][] detail = new double[count][REGIONS];
        for (int i = 0; i < count; i++) {
            Integer white = burst.results[i].get(CaptureResult.SENSOR_DYNAMIC_WHITE_LEVEL);
            score(burst.frames[i], cfa, white != null ? white : staticWhite, detail[i]);
        }
        return rank(detail);
    }

    static Selection rank(double[][] detail) {
        double[] peers = new double[detail.length];
        double[][] ratios = new double[detail.length][REGIONS];
        int informative = 0;
        for (int r = 0; r < REGIONS; r++) {
            int n = 0;
            for (double[] frame : detail) if (Double.isFinite(frame[r])) peers[n++] = frame[r];
            if (n * 2 < detail.length) continue;
            Arrays.sort(peers, 0, n);
            double typical = peers[(3 * n) / 4];
            if (!(typical > 0)) continue;
            for (int i = 0; i < detail.length; i++) ratios[i][informative] = detail[i][r] / typical;
            informative++;
        }
        int middle = (detail.length - 1) / 2;
        int reference = middle;
        double[] scores = new double[detail.length];
        Arrays.fill(scores, Double.NaN);
        double cutoff = 0;
        if (informative >= 4) {
            double best = 0;
            int measured = 0;
            for (int i = 0; i < detail.length; i++) {
                Arrays.sort(ratios[i], 0, informative);
                double score = ratios[i][informative / 2];
                if (Double.isFinite(score)) {
                    scores[i] = score;
                    peers[measured++] = score;
                    best = Math.max(best, score);
                }
            }
            if (measured >= 4 && measured * 2 >= detail.length) {
                Arrays.sort(peers, 0, measured);
                // Use the sharper middle frame for even bursts. Blur is inverse sharpness,
                // so twice the reference blur corresponds to half its sharpness score.
                cutoff = .5 * peers[measured / 2];
            }
            double preferred = .90 * best;
            for (int i = 0; i < detail.length; i++) {
                if (scores[i] >= preferred
                        && (!(scores[reference] >= preferred)
                            || Math.abs(i-middle) < Math.abs(reference-middle))) reference = i;
            }
        }
        int[] accepted = new int[detail.length];
        int n = 1;
        accepted[0] = reference;
        for (int i = 0; i < detail.length; i++) {
            if (i != reference && !(scores[i] < cutoff)) accepted[n++] = i;
        }
        return new Selection(Arrays.copyOf(accepted, n), scores, informative, cutoff);
    }

    private static void score(JsrSfBurst.Frame frame, Integer cfa, Integer white, double[] values)
            throws IOException {
        Arrays.fill(values, Double.NaN);
        if (cfa == null || cfa < 0 || cfa > 3 || white == null || white <= 0) return;
        ByteBuffer raw = frame.packed();
        boolean packed = frame.format == ImageFormat.RAW10;
        int stride = packed ? frame.width / 4 * 5 : 2 * frame.width;
        int greenX = (cfa == CameraCharacteristics.SENSOR_INFO_COLOR_FILTER_ARRANGEMENT_RGGB
                   || cfa == CameraCharacteristics.SENSOR_INFO_COLOR_FILTER_ARRANGEMENT_BGGR) ? 1 : 0;
        for (int ry = 0; ry < ROWS; ry++) for (int rx = 0; rx < COLS; rx++) {
            int x0 = (frame.width * rx / COLS + 8) & ~1;
            int y0 = (frame.height * ry / ROWS + 8) & ~1;
            int x1 = frame.width * (rx+1) / COLS - 8;
            int y1 = frame.height * (ry+1) / ROWS - 8;
            double fine = 0, coarse = 0;
            int count = 0;
            for (int y = y0; y < y1; y += 12) for (int x = x0+greenX; x < x1; x += 12) {
                for (int axis = 0; axis < 2; axis++) {
                    int dx = 1-axis, dy = axis;
                    int a = sample(raw, packed, stride, x-6*dx, y-6*dy);
                    int b = sample(raw, packed, stride, x+6*dx, y+6*dy);
                    int c = sample(raw, packed, stride, x-6*dx+2*dy, y-6*dy+2*dx);
                    int d = sample(raw, packed, stride, x+6*dx+2*dy, y+6*dy+2*dx);
                    if (Math.max(Math.max(a,b),Math.max(c,d)) >= white * .98) continue;
                    double coarseGradient = (double)(b-a)*(d-c);
                    a = sample(raw, packed, stride, x-2*dx, y-2*dy);
                    b = sample(raw, packed, stride, x+2*dx, y+2*dy);
                    c = sample(raw, packed, stride, x-2*dx+2*dy, y-2*dy+2*dx);
                    d = sample(raw, packed, stride, x+2*dx+2*dy, y+2*dy+2*dx);
                    if (Math.max(Math.max(a,b),Math.max(c,d)) >= white * .98) continue;
                    coarse += coarseGradient;
                    fine += (double)(b-a)*(d-c);
                    count++;
                }
            }
            // Independent same-CFA gradients suppress the contribution of uncorrelated sensor noise.
            if (count >= 32 && coarse > count * Math.pow(.003 * white, 2))
                values[ry*COLS+rx] = Math.max(0, fine) / coarse;
        }
    }

    private static int sample(ByteBuffer raw, boolean packed, int stride, int x, int y) {
        if (!packed) {
            int i = y*stride+2*x;
            return (raw.get(i)&255) | ((raw.get(i+1)&255)<<8);
        }
        int group = y*stride+(x/4)*5, lane = x&3;
        return ((raw.get(group+lane)&255)<<2) | (((raw.get(group+4)&255)>>(2*lane))&3);
    }

    static final class Selection {
        final int[] indices;
        final double[] scores;
        final int regions;
        final double cutoff;
        Selection(int[] indices, double[] scores, int regions, double cutoff) {
            this.indices = indices;
            this.scores = scores;
            this.regions = regions;
            this.cutoff = cutoff;
        }
    }
}
