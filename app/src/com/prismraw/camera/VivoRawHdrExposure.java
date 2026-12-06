package com.prismraw.camera;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Arrays;

/** PD2547MA RAW HDR V2 scene exposure calculation, in sensor EV coordinates. */
strictfp final class VivoRawHdrExposure {
    private static final float EPSILON = 1e-6f;
    private static final double LOG2_10 = 3.321928024291992;

    private VivoRawHdrExposure() {}

    static final class Tuning {
        final boolean enabled, faceProtection, realDrcShort;
        final float[][] zones;

        /** The 3636-byte Chromatix module, as serialized in the sensor tuning file. */
        Tuning(byte[] module) {
            if (module.length != 3636) throw new IllegalArgumentException("Invalid RAW HDR V2 module");
            ByteBuffer data = ByteBuffer.wrap(module).order(ByteOrder.LITTLE_ENDIAN);
            data.position(20);
            enabled = Math.abs(data.getFloat() - 1f) < EPSILON;
            faceProtection = Math.abs(data.getFloat() - 1f) < EPSILON;
            float count = data.getFloat();
            if (count != (int) count || count < 1 || count > 10) throw new IllegalArgumentException("Invalid lux zones");
            realDrcShort = Math.abs(data.getFloat() - 1f) < EPSILON;
            zones = new float[(int) count][90];
            for (float[] zone : zones) for (int i = 0; i < zone.length; ++i) zone[i] = data.getFloat();
        }

        float[] atLux(float lux) {
            int i = 0;
            while (i + 1 < zones.length && zones[i][1] < lux) ++i;
            float[] current = zones[i];
            float[] values = Arrays.copyOfRange(current, 2, 90);
            if (i > 0 && current[0] > lux) {
                float[] previous = zones[i - 1];
                float fraction = (lux - previous[1]) / (current[0] - previous[1]);
                if (fraction != 1f) {
                    for (int j = 0; j < values.length; ++j)
                        values[j] = Math.fma(values[j] - previous[j + 2], fraction, previous[j + 2]);
                }
            }
            return values;
        }
    }

    static final class Histogram {
        final float[][] cdf, moment;
        final float scaler;

        Histogram(float[][] cdf, float[][] moment, float scaler) {
            if (cdf.length == 0 || cdf.length != moment.length || !(scaler > 0))
                throw new IllegalArgumentException("Invalid Bayer histogram");
            this.cdf = cdf;
            this.moment = moment;
            this.scaler = scaler;
        }

        /** Convert Qualcomm Bayer histogram counts into the firmware's CDF and moments. */
        static Histogram fromCounts(int[][] counts, boolean uniform) {
            int size = counts.length == 0 ? 0 : counts[0].length;
            if (size != 256 && size != 1024)
                throw new IllegalArgumentException("Invalid histogram bin count");
            boolean wide = size == 1024 && !uniform;
            float scaler = wide ? 16f : size / 256f;
            float[][] cdf = new float[counts.length][], moment = new float[counts.length][];
            for (int c = 0; c < counts.length; ++c) {
                int[] bins = counts[c];
                if (bins.length != size) throw new IllegalArgumentException("Inconsistent histogram bin count");
                long total = 0;
                for (int count : bins) {
                    if (count < 0) throw new IllegalArgumentException("Negative bin count");
                    total += count;
                }
                if (total == 0) throw new IllegalArgumentException("Empty Bayer histogram");
                float normalize = 1f / (float) total;
                cdf[c] = new float[bins.length];
                moment[c] = new float[bins.length];
                long mass = 0;
                float cumulative = 0;
                for (int i = 0; i < bins.length; ++i) {
                    mass += bins[i];
                    cumulative = Math.fma((float) bins[i], binCenter(i, wide), cumulative);
                    cdf[c][i] = (float) mass * normalize;
                    moment[c][i] = cumulative * normalize;
                }
            }
            return new Histogram(cdf, moment, scaler);
        }

        private static float binCenter(int index, boolean wide) {
            if (!wide) return index + .5f;
            if (index < 512) return index + 1f;
            if (index < 640) return 4f * index - 1532f;
            return 8f * index - 4088f;
        }

        private static float cumulativeMoment(float[] cdf, float[] moment, float p) {
            int index;
            float fraction;
            if (cdf[0] > p) {
                index = 0;
                fraction = cdf[0] > 0 ? Math.max(0f, p) / cdf[0] : 0f;
            } else if (p > 1f) {
                index = cdf.length - 1;
                fraction = 1f;
            } else {
                int lo = 0, hi = cdf.length - 1;
                while (hi - lo > 1) {
                    int mid = (lo + hi) / 2;
                    if (cdf[mid] < p) lo = mid;
                    else hi = mid;
                }
                index = hi;
                float span = cdf[hi] - cdf[lo];
                fraction = span > 0 ? (p - cdf[lo]) / span : 0f;
            }
            float previous = index == 0 ? 0f : moment[index - 1];
            return Math.fma(moment[index] - previous, fraction, previous);
        }

        float mean(float start, float end) {
            float lo = Math.min(start, end), hi = Math.max(start, end);
            if (lo < 0 || hi > 1 || lo >= hi) return 0f;
            float value = 0f;
            for (int c = 0; c < cdf.length; ++c) {
                float a = cumulativeMoment(cdf[c], moment[c], lo);
                float b = cumulativeMoment(cdf[c], moment[c], hi);
                value = Math.max(value, ((b - a) / (hi - lo)) / scaler);
            }
            return value;
        }

        float percentage(float start, float end) {
            float lo = Math.min(start, end), hi = Math.max(start, end);
            int last = cdf[0].length - 1, factor = ((last + 1) >> 8) & 255;
            int low = (int) Math.min(Math.fma(lo + 1f, (float) factor, -1f), last);
            int high = (int) Math.min(Math.fma(hi + 1f, (float) factor, -1f), last);
            float maximum = 0;
            for (float[] channel : cdf)
                maximum = Math.max(maximum, (channel[high] - channel[low]) / channel[last]);
            return maximum;
        }
    }

    static final class State {
        float lux, faceState, average, center, faceLuma, target;
        float shortDrc, baseDrc, darkboost, realGain, boost, previousSafeDelta, alternateDrc;
        float gainA, gainB;
        float[] crop;
        float[][] faces;
        float commonEnable, commonOverCap, commonHighEv, commonLowEv;
        int distance, mode, submode, minus;
        long scene;
        boolean stagger, useShortGrid, motion, validFaces, override;
    }

    static final class Result {
        final float shortEv, longEv, safeEv, faceCorrection, positiveOffset, negativeOffset;
        final float overexposed, underexposed, normalOverexposed, thirdOffset, nearEv, farEv;
        final boolean hasFace;

        Result(float shortEv, float longEv, float safeEv, float faceCorrection, float positiveOffset,
               float negativeOffset, float overexposed, float underexposed, float normalOverexposed,
               boolean hasFace, float thirdOffset, float nearEv, float farEv) {
            this.shortEv = shortEv;
            this.longEv = longEv;
            this.safeEv = safeEv;
            this.faceCorrection = faceCorrection;
            this.positiveOffset = positiveOffset;
            this.negativeOffset = negativeOffset;
            this.overexposed = overexposed;
            this.underexposed = underexposed;
            this.normalOverexposed = normalOverexposed;
            this.hasFace = hasFace;
            this.thirdOffset = thirdOffset;
            this.nearEv = nearEv;
            this.farEv = farEv;
        }
    }

    private static float logEv(float value) {
        return (float) (Math.log10(value) * LOG2_10);
    }

    private static float interpolate(float query, float start, float end, float startEv, float endEv) {
        float span = end - start;
        if (Math.abs(span) < EPSILON) return 0;
        if (query < start) return startEv;
        if (query > end) return endEv;
        float slope = (endEv - startEv) / span;
        return Math.fma(query - start, slope, startEv);
    }

    private static float shortLong(float[] p, boolean face, boolean isLong, float drc,
                                   State s, Histogram histogram) {
        float mean = histogram.mean(p[0], p[2]);
        boolean flat = Math.abs(mean - histogram.mean(p[0], p[1])) < p[11];
        float lowEv = p[face ? 9 : 7], highEv = p[face ? 10 : 8], ev;
        if (isLong) {
            mean = histogram.mean(0, .15f);
            float lowRatio = 8f / mean, highRatio = 8.5f / mean;
            float low = lowRatio > 1f ? logEv(lowRatio) : 0;
            float high = highRatio > 1f ? logEv(highRatio) : 0;
            ev = interpolate(mean, 8f, 8.5f, low, high);
            ev -= logEv(s.darkboost / s.shortDrc * drc);
            ev = Math.min(highEv, Math.max(lowEv, ev));
        } else {
            ev = interpolate(mean, p[5], p[6], lowEv, highEv);
        }
        return flat && !face ? ev + p[12] : ev;
    }

    private static float safe(float[] p, boolean face, float drc, State s, Histogram histogram) {
        float mean = histogram.mean(p[0], p[2]);
        boolean flat = Math.abs(mean - histogram.mean(p[0], p[1])) < p[16];
        float start, end, startEv, endEv, facePlus = 0;
        if (face) {
            float targetRatio = Math.max(1f, (float) (p[15] / (s.faceLuma + .0001)));
            facePlus = Math.min(p[13], Math.max(0f, logEv(targetRatio) - logEv(drc)));
            mean = histogram.percentage((float) (p[9] / Math.pow(2, facePlus)), p[10]);
            if (p[11] <= p[12]) {
                start = p[11]; end = p[12]; startEv = 0; endEv = p[14];
            } else {
                start = p[12]; end = p[11]; startEv = p[14]; endEv = 0;
            }
        } else if (mean <= (p[4] + p[5]) * .5f) {
            start = p[3]; end = p[4]; startEv = p[8]; endEv = 0;
        } else {
            start = p[5]; end = p[6]; startEv = 0; endEv = p[7];
        }
        float ev = interpolate(mean, start, end, startEv, endEv);
        if (ev > 0) ev = Math.max(0f, ev - logEv(s.shortDrc / s.baseDrc));
        if (face) return (p[19] + facePlus) + ev;
        ev += p[18];
        return flat ? ev + p[17] : ev;
    }

    private static float noFace(float[] p, State s, Histogram histogram) {
        float centerEv = Math.min(p[20], Math.max(0f, logEv(s.center / (s.average + .0001f))));
        float boostEv = Math.max(0f, logEv(Math.min(Math.max(p[21], 1f), s.boost)));
        float bright = histogram.mean(1f - p[22], 1f);
        float dark = Math.max(1f, histogram.mean(0f, p[23]));
        float adjustment = interpolate(logEv(bright / dark), p[24], p[25], p[26], p[27]);
        float confidence = Math.abs(p[28] - p[29]) < EPSILON ? 1f
                : interpolate(bright - dark, p[28], p[29], 0f, 1f);
        float delta = Math.min(s.previousSafeDelta, p[32]);
        adjustment = Math.max(0f, adjustment * confidence - boostEv);
        float combined = adjustment + (boostEv + (centerEv + delta));
        float af = s.distance == 0 || Math.abs(p[30] - p[31]) < EPSILON ? 1f
                : interpolate(s.distance, p[30], p[31], 0f, 1f);
        return combined * af;
    }

    private static float faceArea(State s) {
        float left = s.crop[0], top = s.crop[1], width = s.crop[2], height = s.crop[3];
        float maximum = 0;
        for (float[] r : s.faces) {
            float x = Math.min(width, Math.max(0f, r[0] - left));
            float y = Math.min(height, Math.max(0f, r[1] - top));
            float right = Math.max(0f, (r[0] + r[2]) - left);
            float bottom = Math.max(0f, (r[1] + r[3]) - top);
            float w = Math.min(right - x, width - x);
            float h = Math.min(bottom - y, height - y);
            maximum = Math.max(maximum, (w / width) * (h / height));
        }
        return maximum;
    }

    private static float fallback(float value, float defaultValue) {
        return Math.abs(value) < EPSILON ? defaultValue : value;
    }

    static Result calculate(Tuning tuning, State s, Histogram normal, Histogram active) {
        if (!tuning.enabled) throw new IllegalArgumentException("RAW HDR V2 module disabled");
        float[] params = tuning.atLux(s.lux);
        float[] safeParams = Arrays.copyOfRange(params, 26, 79);
        float drc = s.shortDrc / (s.stagger && s.useShortGrid ? s.alternateDrc : s.baseDrc);
        boolean faceProtected = tuning.faceProtection && s.faceState > 0;
        float shortEv = tuning.realDrcShort ? Math.min(0f, logEv(s.shortDrc / s.baseDrc) - logEv(s.realGain))
                : shortLong(Arrays.copyOfRange(params, 0, 13), faceProtected, false, drc, s, active);
        float longEv = shortLong(Arrays.copyOfRange(params, 13, 26), faceProtected, true, drc, s, active);
        float safeEv = safe(safeParams, faceProtected, drc, s, active);
        float faceCorrection = s.faceState > 0 ? logEv(s.target / (drc * s.center)) : 0f;
        if (!faceProtected) safeEv += noFace(safeParams, s, active);
        if (s.motion) safeEv = faceCorrection = 0f;

        float gain = Math.min(2f, Math.max(1f, Math.max(s.gainA, s.gainB)));
        float threshold = Math.fma((1f - 1f / gain) * -255f, .25f, 247.35f);
        float over = active.percentage(threshold, 255f);
        float under = active.percentage(0f, .357f);
        float normalOver = normal.percentage(threshold, 255f);
        float area = faceArea(s);
        boolean hasFace = s.faces.length > 0 && s.validFaces;
        boolean special = s.scene == 0x780000 || s.scene == 0x800000 ||
                (s.scene == 0xc80000 && (s.submode & 15) == 0);
        float high = fallback(s.commonHighEv, -4f), low = fallback(s.commonLowEv, -3f);
        float overCap = s.mode == 10 ? .15f : fallback(s.commonOverCap, .05f);
        float cap = hasFace ? .025f : overCap, value = hasFace ? area : over;
        float base = s.minus != 0 && special ? -2.5f : -3f;
        float end = s.minus != 0 ? base - 1f : high;
        float negative;
        if (value <= 0) negative = base;
        else if (value >= cap) negative = end;
        else if (s.minus != 0) negative = base - value / cap;
        else negative = base + ((high - base) * value) / cap;
        boolean hdrScene = s.scene == 0xe00000 || (s.scene & 0xffffffffffefffffL) == 0xc80000;
        if (Math.abs(s.commonEnable - 1f) < EPSILON && hdrScene)
            negative = over <= 0 ? -3f : (over >= .02f ? -6f : -3f + (over * -3f) / .02f);
        if (s.override && hdrScene)
            negative = over <= 0 ? low : (over >= overCap ? high : low + ((high - low) * over) / overCap);
        float positive = area <= 0 ? 2f : (area >= .004f ? .5f : 2f + (area * -1.5f) / .004f);
        float third = over <= 0 ? -2f : (over >= .05f ? -3f : Math.min(-2f, Math.max(-3f, -2f + over / -.05f)));
        float near = safeEv + third;
        float far = Math.max(safeEv - 6f, Math.min(near - 2f, near + third));
        longEv = Math.max(longEv, safeEv + logEv(s.darkboost / s.shortDrc));
        return new Result(shortEv, longEv, safeEv, faceCorrection, positive, negative,
                over, under, normalOver, hasFace, third, near, far);
    }
}
