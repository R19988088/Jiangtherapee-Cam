package com.prismraw.camera;

/** PD2547MA multi-exposure AEC mode selection and exposure reduction. */
strictfp final class VivoMaae {
    private static final float EPSILON = 1e-6f;
    private static final double LOG2_10 = 3.321928024291992;


    // ARM64 libm reduces exp2f to intervals of 1/32 and uses fused polynomial evaluation.
    private static final long[] EXP2_SCALE = {
            0x3ff0000000000000L, 0x3fefd9b0d3158574L, 0x3fefb5586cf9890fL, 0x3fef9301d0125b51L,
            0x3fef72b83c7d517bL, 0x3fef54873168b9aaL, 0x3fef387a6e756238L, 0x3fef1e9df51fdee1L,
            0x3fef06fe0a31b715L, 0x3feef1a7373aa9cbL, 0x3feedea64c123422L, 0x3feece086061892dL,
            0x3feebfdad5362a27L, 0x3feeb42b569d4f82L, 0x3feeab07dd485429L, 0x3feea47eb03a5585L,
            0x3feea09e667f3bcdL, 0x3fee9f75e8ec5f74L, 0x3feea11473eb0187L, 0x3feea589994cce13L,
            0x3feeace5422aa0dbL, 0x3feeb737b0cdc5e5L, 0x3feec49182a3f090L, 0x3feed503b23e255dL,
            0x3feee89f995ad3adL, 0x3feeff76f2fb5e47L, 0x3fef199bdd85529cL, 0x3fef3720dcef9069L,
            0x3fef5818dcfba487L, 0x3fef7c97337b9b5fL, 0x3fefa4afa2a490daL, 0x3fefd0765b6e4540L
    };

    private VivoMaae() {}

    static int sceneRunMode(long scene, int previewFlag) {
        if (scene < 0 || scene > 0x1200000L) return 14;
        switch ((int) scene) {
            case 0x010000: case 0x180000: case 0x700000: return 3;
            case 0x080000: case 0x100000: case 0x380000: case 0x1100000: return 0;
            case 0x200000: return 1;
            case 0x280000: return 4;
            case 0x300000: return 5;
            case 0x400000: return 6;
            case 0x680000: return 2;
            case 0x780000: return 7;
            case 0x800000: return 8;
            case 0xc00000: return 11;
            case 0xd00000: return 12;
            case 0xd80000: return 10;
            case 0x1180000: return 13;
            case 0xc80000: case 0x1200000: return previewFlag == 1 ? 10 : 9;
            default: return 14;
        }
    }

    static final class Context {
        // Unnamed firmware state fields retain their object offsets.
        int sensorMode, selector654, state674 = 1, state678, state67c, state680, state684, state688;
        int control108, control10c = 2, control468, control480;
        float cachedMotion, debugDecreaseEv, debugSafeEv;
        boolean motionOverrideAllowed, debug;
    }

    static final class TableSelection {
        final int flags, kind, index;
        TableSelection(int flags, int kind, int index) {
            this.flags = flags;
            this.kind = kind;
            this.index = index;
        }
    }

    static TableSelection exposureTable(int mode, Context context) {
        int kind = 9;
        if (mode >= 11 && mode <= 13) {
            kind = (context.state684 | 2) == 3 ? 5 : context.state674 == 1 && context.selector654 != 0 ? 1 : 0;
            return new TableSelection(0x10000, kind, kind == 5 ? 3 : 0);
        }
        if (mode == 9 || mode == 10) {
            if (context.state678 == 1) kind = context.state674 == 1 ? 3 : 2;
            else if (context.state674 == 0) kind = 4;
            else if ((context.state684 | 2) == 3) kind = 5;
            else if (context.state67c >= 0 && context.state67c < 3) kind = 6 + context.state67c;
            int[] tables = {4, 0, 3, 0, 1, 2};
            return new TableSelection(0x10000, kind, kind >= 3 && kind <= 8 ? tables[kind - 3] : 0);
        }
        switch (mode) {
            case 1: return new TableSelection(0x1000, kind, 2);
            case 2: return new TableSelection(0x4000, kind, 2);
            case 3: return new TableSelection(0x400, kind, 4);
            case 4: return new TableSelection(8, kind, 0);
            case 5: return new TableSelection(16, kind, 1);
            case 6: return new TableSelection(0x88, kind, 0);
            case 7: return new TableSelection(0x48, kind, 3);
            case 8: return new TableSelection(0x108, kind, 3);
            default: return new TableSelection(2, kind, 3);
        }
    }

    static final class Scene {
        int mode;
        float baselineSensitivity, hdrSensitivity, safeEv, motion, overexposed;
        float histogramThreshold, previousSensitivity, safeMultiplier = 1f;
        boolean useHistogramThreshold, limitMotion;
    }

    static final class ReductionTuning {
        final float motionOnset, reuseTorchPreview;
        final float[][] settings, sensitivity;

        ReductionTuning(float motionOnset, float[][] settings, float[][] sensitivity, float reuseTorchPreview) {
            this.motionOnset = motionOnset;
            this.settings = settings;
            this.sensitivity = sensitivity;
            this.reuseTorchPreview = reuseTorchPreview;
        }
    }

    static final class Reduction {
        final float ev, multiplier, storedMotion;
        final int sensitivityRatio, reductionMilliEv;

        Reduction(float ev, float multiplier, int sensitivityRatio, int reductionMilliEv, float storedMotion) {
            this.ev = ev;
            this.multiplier = multiplier;
            this.sensitivityRatio = sensitivityRatio;
            this.reductionMilliEv = reductionMilliEv;
            this.storedMotion = storedMotion;
        }
    }

    static Reduction decreaseEv(Scene scene, Context context, ReductionTuning tuning) {
        int mode = scene.mode;
        boolean debugGroup = mode >= 6 && mode <= 8 || mode >= 10 && mode <= 13;
        boolean specialNice = mode == 9 && (context.state674 == 0 || context.state688 == 1);
        boolean shortTorch = context.control108 >= 0x100 && Math.abs(tuning.reuseTorchPreview - 1f) < EPSILON;
        float storedMotion = context.cachedMotion;
        float decrease = 0f;
        if (!(debugGroup || specialNice || shortTorch || mode == 14 || context.control468 != 0 || context.control480 != 0)) {
            float threshold = tuning.settings[0][0];
            float maximumEv = tuning.settings[0][1];
            float sensitivity = scene.hdrSensitivity * scene.safeMultiplier;
            if (mode <= 3) {
                threshold = tuning.settings[2][0];
                maximumEv = sensitivity > 60000002048f ? 0f : tuning.settings[2][1];
            } else if (mode == 5) {
                threshold = tuning.settings[1][0];
                maximumEv = tuning.settings[1][1];
            } else if (mode == 9) {
                threshold = maximumEv = 0f;
                for (int i = 0; i < tuning.settings.length; ++i) {
                    if (sensitivity <= tuning.sensitivity[i][0] * tuning.sensitivity[i][1]) {
                        threshold = tuning.settings[i][0];
                        maximumEv = tuning.settings[i][1];
                        break;
                    }
                }
            }
            if (scene.limitMotion) maximumEv = Math.max(maximumEv, -2f);
            if (context.state680 >= 1) {
                float adjustment = (float) (Math.log10(scene.hdrSensitivity / scene.baselineSensitivity) * LOG2_10);
                maximumEv = Math.min(maximumEv + adjustment, 0f);
            }
            float motion = scene.motion;
            if ((context.control108 >> 8) == 1) {
                if (context.control10c == 2) storedMotion = motion;
                else motion = storedMotion;
            }
            float motionEv;
            if (motion <= tuning.motionOnset) motionEv = -0f;
            else if (motion >= threshold) motionEv = maximumEv;
            else motionEv = ((maximumEv + 0f) * (motion - tuning.motionOnset)) / (threshold - tuning.motionOnset);
            float overLimit = scene.useHistogramThreshold && scene.overexposed > scene.histogramThreshold ? .1f : .15f;
            float overEv = scene.overexposed <= 0f ? -0f : scene.overexposed >= overLimit ? -1f : scene.overexposed / -overLimit;
            float stronger = overEv < motionEv ? overEv : motionEv;
            decrease = maximumEv > stronger ? maximumEv : stronger;
        }
        if (context.debug && Math.abs(context.debugDecreaseEv) >= EPSILON) decrease = 0f - context.debugDecreaseEv;
        int reductionMilliEv = (int) (1000f * decrease);
        boolean forceSafeEv = debugGroup || specialNice || shortTorch
                || context.control468 != 0 && context.sensorMode == 1007
                || (context.control468 != 0 || context.control480 != 0) && context.motionOverrideAllowed;
        if (forceSafeEv) reductionMilliEv = (int) (-1000f * scene.safeEv);
        int ratio = scene.previousSensitivity > .0001f
                ? (int) (((scene.hdrSensitivity * scene.safeMultiplier) / scene.previousSensitivity) * 1000f) : 1000;
        return new Reduction(decrease, expExposure(decrease), ratio, reductionMilliEv, storedMotion);
    }


    static final class BaseAdjustment {
        float periodNs, pixelsPerMs, vaeMinimumGain;
        boolean limitBlur, antiBanding;
    }

    static final class BaseExposure {
        final float timeNs, gain, multiplier;
        BaseExposure(float timeNs, float gain, float multiplier) {
            this.timeNs = timeNs;
            this.gain = gain;
            this.multiplier = multiplier;
        }
    }

    static BaseExposure adjustBase(float timeNs, float gain, float multiplier,
                                  VivoHdrTuning.ExposureTable table, VivoHdrTuning.BlurKnot[] blur,
                                  BaseAdjustment adjustment, boolean forceDebanding) {
        float previousSensitivity = gain * timeNs;
        gain *= multiplier;
        if (gain < table.minimumGain()) {
            gain = table.minimumGain();
            timeNs = Math.max((previousSensitivity * multiplier) / gain, table.minimumTimeNs());
        }
        float sensitivity = gain * timeNs;
        if (adjustment.limitBlur && blur.length != 0) {
            int upper = 0;
            while (upper < blur.length && blur[upper].sensitivity < sensitivity) ++upper;
            VivoHdrTuning.BlurKnot left = blur[Math.max(0, upper - 1)];
            VivoHdrTuning.BlurKnot right = blur[Math.min(upper, blur.length - 1)];
            float blurPixels = right.pixels;
            float maxGain = right.maxGain;
            if (left.sensitivity < sensitivity && sensitivity < right.sensitivity) {
                float distance = sensitivity - left.sensitivity;
                float range = right.sensitivity - left.sensitivity;
                blurPixels = left.pixels + (distance * (right.pixels - left.pixels)) / range;
                maxGain = left.maxGain + (distance * (right.maxGain - left.maxGain)) / range;
            }
            if (Math.abs(adjustment.pixelsPerMs) >= EPSILON) {
                float cap = (blurPixels / adjustment.pixelsPerMs) * 1_000_000f;
                if (timeNs > cap) {
                    timeNs = cap;
                    gain = sensitivity / cap;
                }
            }
            if (gain > maxGain) {
                timeNs = sensitivity / maxGain;
                gain = maxGain;
            }
        }
        float period = adjustment.periodNs;
        if (adjustment.antiBanding && period > 0f) {
            int multiple = (int) (timeNs / period);
            float before = Math.abs(Math.fma(-period, (float) multiple, timeNs));
            float after = Math.abs(Math.fma(-period, (float) (multiple + 1), timeNs));
            int nearest = before <= after ? multiple : multiple + 1;
            float error = Math.min(before, after);
            float candidate = period * nearest;
            if (error > period * (1f - table.tail) && Math.abs(candidate) >= EPSILON) {
                while (candidate < table.minimumTimeNs() || sensitivity / candidate > table.maximumGain()) {
                    float next = period + candidate;
                    if (next == candidate) break;
                    candidate = next;
                }
                float candidateGain = sensitivity / candidate;
                while (table.maximumTimeNs() < candidate || candidateGain < table.minimumGain()) {
                    float next = candidate - period;
                    if (next == candidate || next <= 0f) break;
                    candidate = next;
                    candidateGain = sensitivity / candidate;
                }
                if (table.minimumTimeNs() <= candidate && candidate <= table.maximumTimeNs()
                        && table.minimumGain() <= candidateGain && candidateGain <= table.maximumGain()) {
                    timeNs = candidate;
                    gain = candidateGain;
                }
            }
        }
        if (forceDebanding && timeNs < period) {
            float gainFloor = Math.abs(table.minimumGain()) < EPSILON
                    ? adjustment.vaeMinimumGain : table.minimumGain();
            gain = Math.max(gainFloor, (timeNs * gain) / period);
            timeNs = period;
        }
        return new BaseExposure(timeNs, gain, Math.min((gain * timeNs) / previousSensitivity, 1f));
    }

    static BaseExposure arbitrateBase(float sensitivity, float multiplier, VivoHdrTuning.ExposureTable table,
                                     VivoHdrTuning.BlurKnot[] blur, BaseAdjustment adjustment, boolean forceDebanding) {
        VivoHdrTuning.Exposure exposure = table.lookup(sensitivity);
        return adjustBase(exposure.timeNs, exposure.gain, multiplier, table, blur, adjustment, forceDebanding);
    }


    static final class BaseInput {
        long previewTimeNs, alternateTimeNs, defaultRangeTimeNs;
        float previewGain, alternateGain, dcgDrcGain, minimumDcgRatio = 1f, maximumDcgRatio = 1f;
        float reflectanceRatio = 1f, motionMetric, thresholdRaw, thresholdNice;
        int cachedReflectanceMilliEv;
        boolean useDefaultRangeTime, forceDebandingEnabled;
        boolean preserveReflectanceEv, useSafeEvForMetadata, baseSensorArbitration;
        boolean forceDebandingTuning;
    }

    static final class BaseResult {
        final BaseExposure exposure;
        final float reductionEv, drcGain;
        final int reductionMilliEv, reflectanceMilliEv;

        BaseResult(BaseExposure exposure, float reductionEv, float drcGain, int reductionMilliEv,
                   int reflectanceMilliEv) {
            this.exposure = exposure;
            this.reductionEv = reductionEv;
            this.drcGain = drcGain;
            this.reductionMilliEv = reductionMilliEv;
            this.reflectanceMilliEv = reflectanceMilliEv;
        }
    }

    static BaseResult calculateBase(Scene scene, Context context, ReductionTuning tuning, Reduction reduction,
                                    BaseInput input, VivoHdrTuning.ExposureTable[] rawTables,
                                    VivoHdrTuning.ExposureTable[] niceTables, VivoHdrTuning.BlurKnot[] blur,
                                    BaseAdjustment adjustment) {
        int mode = scene.mode;
        boolean nice = mode >= 9 && mode <= 13;
        int index = exposureTable(mode, context).index;
        VivoHdrTuning.ExposureTable table = (nice ? niceTables : rawTables)[index];
        boolean dcg = context.control468 != 0;
        boolean alternate = context.control480 != 0;
        float time = alternate ? input.alternateTimeNs : input.previewTimeNs;
        float gain = alternate ? input.alternateGain : input.previewGain;
        float reductionEv = reduction.ev;
        float multiplier = reduction.multiplier;
        int reductionMilliEv = reduction.reductionMilliEv;
        float drcGain = scene.hdrSensitivity / scene.baselineSensitivity;
        float initialDrcGain = drcGain;

        boolean fixedMode = mode >= 6 && mode <= 8 || mode >= 11 && mode <= 13
                || mode == 9 && context.state674 == 0;
        boolean lockedPreview = Integer.compareUnsigned(context.control108, 0xff) > 0
                && Math.abs(tuning.reuseTorchPreview - 1f) < EPSILON;
        if (!fixedMode && !lockedPreview && (!(dcg || alternate) || !context.motionOverrideAllowed)) {
            float period = adjustment.periodNs;
            boolean force = (float) input.previewTimeNs >= period / 1.1f && reductionEv < -.01f
                    && input.forceDebandingTuning && period > 0f && input.forceDebandingEnabled
                    && (nice ? input.thresholdNice : input.thresholdRaw) <= input.motionMetric;
            boolean baselineOnly = mode == 10 || mode == 9 && context.state688 == 1
                    || context.sensorMode == 1007 && dcg;
            boolean defaultRange = !input.baseSensorArbitration && !baselineOnly
                    && context.state680 >= 1 && context.state678 == 1;
            BaseExposure adjusted;
            if (defaultRange) {
                if (input.useDefaultRangeTime && input.defaultRangeTimeNs != 0) {
                    float requestedTime = input.defaultRangeTimeNs;
                    gain *= time / requestedTime;
                    time = requestedTime;
                }
                adjusted = adjustBase(time, gain, multiplier, table, blur, adjustment, force);
            } else {
                float target = scene.baselineSensitivity;
                if (!input.baseSensorArbitration && !baselineOnly) {
                    if (context.state680 < 1) {
                        target = scene.hdrSensitivity;
                        drcGain = 1f;
                    }
                    target *= scene.safeMultiplier;
                }
                adjusted = arbitrateBase(target, multiplier, table, blur, adjustment, force);
            }
            time = adjusted.timeNs;
            gain = adjusted.gain;
            multiplier = adjusted.multiplier;
            reductionEv = (float) (Math.log10(multiplier) * LOG2_10);
            if (defaultRange || input.baseSensorArbitration) {
                float safeEv = (float) (Math.log10(scene.safeMultiplier) * LOG2_10);
                reductionMilliEv = (int) ((reductionEv - safeEv) * 1000f);
            } else if (!baselineOnly) {
                reductionMilliEv = (int) (reductionEv * 1000f);
            }
        }
        if (input.useSafeEvForMetadata || !input.preserveReflectanceEv) {
            drcGain = initialDrcGain;
            reductionMilliEv = (int) (-1000f * scene.safeEv);
        }
        if (alternate && context.motionOverrideAllowed) drcGain = input.dcgDrcGain;
        if (dcg) {
            float minimumGain = Math.abs(table.minimumGain()) < EPSILON
                    ? adjustment.vaeMinimumGain : table.minimumGain();
            float dcgGain = minimumGain * Math.max(1f, input.minimumDcgRatio);
            if (gain < dcgGain) {
                time = Math.max(table.minimumTimeNs(), time / (dcgGain / gain));
                gain = dcgGain;
            }
        }
        int reflectance = input.preserveReflectanceEv ? input.cachedReflectanceMilliEv
                : (int) ((float) (Math.log10(input.reflectanceRatio) * LOG2_10) * 1000f);
        if (reflectance > 0) reductionMilliEv -= reflectance;
        return new BaseResult(new BaseExposure(time, gain, multiplier), reductionEv, drcGain,
                reductionMilliEv, reflectance);
    }

    static final class HighResolutionExposure {
        final float timeNs, gain;
        HighResolutionExposure(float timeNs, float gain) {
            this.timeNs = timeNs;
            this.gain = gain;
        }
    }

    static HighResolutionExposure rewriteHighResolution(float gain, float timeNs, float period,
                                                        float highGain, float baseGain) {
        highGain = highGain > 0f ? highGain : 16f;
        baseGain = baseGain > 0f ? baseGain : 64f;
        if (highGain > baseGain) {
            float temporary = highGain;
            highGain = baseGain;
            baseGain = temporary;
        }
        if (gain <= highGain) return new HighResolutionExposure(timeNs + timeNs, gain);
        float newGain = gain <= baseGain ? highGain : gain / (baseGain / highGain);
        float newTime = (gain / newGain) * timeNs;
        if (period > 0f && period < newTime) {
            newTime = (float) Math.ceil(newTime / period) * period;
            newGain = (gain * timeNs) / newTime;
        }
        return new HighResolutionExposure(newTime, newGain);
    }

    static float[] evGaps(int mode, float[] regular, float[] niceQuad) {
        float[] limits = mode == 10 ? niceQuad : regular;
        float near = Math.abs(limits[0]) >= EPSILON ? limits[0] : -4f;
        float far = Math.abs(limits[1]) >= EPSILON ? limits[1] : -8f;
        float longer = Math.abs(limits[2]) >= EPSILON ? limits[2] : 4f;
        near = Math.min(near, -2f);
        return new float[]{near, Math.min(near - 2f, far), Math.max(longer, 2f)};
    }

    static final class Exposure {
        final float timeNs, gain, ev;
        final boolean valid;

        Exposure(float timeNs, float gain, float ev, boolean valid) {
            this.timeNs = timeNs;
            this.gain = gain;
            this.ev = ev;
            this.valid = valid;
        }
    }

    static Exposure negativeExposure(Exposure exposure, float factor, float minimumTime,
                                     float minimumGain, float period, int mode,
                                     float vaeMinimumGain, int entries) {
        float time = exposure.timeNs;
        float gain = exposure.gain;
        if (entries < 2 || minimumTime * minimumGain <= 0f) {
            return new Exposure(time, gain, exposure.ev, false);
        }
        if (exposure.ev <= 0f) {
            float scaledGain = gain / factor;
            if (scaledGain < minimumGain) {
                time = Math.max(minimumTime, ((gain / minimumGain) * time) / factor);
                gain = minimumGain;
            } else {
                gain = scaledGain;
            }
        }
        if (period > 0f && period < time) {
            // The original quantizer compares each rounded float32 product against time.
            int multiple = 1;
            while (period * (multiple + 1) <= time) ++multiple;
            float quantized = period * multiple;
            gain = (time * gain) / quantized;
            time = quantized;
        }
        float forcedTime = time;
        if (mode == 2 && time > 0f && time < period || mode == 4 && time < period) {
            forcedTime = period;
        } else if (mode == 3 && time < period * .25f) {
            forcedTime = period * .25f;
        }
        if (forcedTime != time) {
            float floor = Math.abs(minimumGain) < EPSILON ? vaeMinimumGain : minimumGain;
            gain = Math.max(floor, (time * gain) / forcedTime);
        }
        return new Exposure(forcedTime, gain, exposure.ev, true);
    }


    static final class ShortTuning {
        int antiBanding;
        float clippingThreshold, bandingRaw, bandingNice, bandRatioFloor, bandingFarNice;
        float videoGap, singleShortGap, bandingScreen;
    }

    static final class ShortInput {
        boolean separateFarExposure, screenScene;
        int forceScene, superMoonState, sensorModeIndex, touchEv;
        float requestedEv, hdrRatio, motionMetric, minimumDcgRatio, maximumDcgRatio;
        long videoTimeNs;
        float videoGain;
    }

    static final class ShortResult {
        final Exposure near, far, highConversionGain;
        final int nearFlags;

        ShortResult(Exposure near, Exposure far, Exposure highConversionGain, int nearFlags) {
            this.near = near;
            this.far = far;
            this.highConversionGain = highConversionGain;
            this.nearFlags = nearFlags;
        }
    }

    private static float logExposure(float ratio) {
        return (float) (Math.log10(ratio) * LOG2_10);
    }


    static float expExposure(float ev) {
        if (Float.isNaN(ev)) return ev + ev;
        if (ev >= 128f) return Float.POSITIVE_INFINITY;
        if (ev <= -150f) return 0f;
        double shift = 0x1.8p47;
        double shifted = (double) ev + shift;
        long interval = Double.doubleToRawLongBits(shifted);
        double remainder = (double) ev - (shifted - shift);
        long scaleBits = EXP2_SCALE[(int) (interval & 31)] + (interval << 47);
        double quadratic = Math.fma(0x1.c6af84b912394p-5, remainder, 0x1.ebfce50fac4f3p-3);
        double linear = Math.fma(remainder, 0x1.62e42ff0c52d6p-1, 1.0);
        return (float) (Math.fma(remainder * remainder, quadratic, linear) * Double.longBitsToDouble(scaleBits));
    }

    static ShortResult calculateShort(Scene scene, Context context, ReductionTuning reductionTuning,
                                      BaseResult base, BaseInput baseInput, BaseAdjustment adjustment,
                                      ShortTuning tuning, ShortInput input,
                                      VivoHdrTuning.ExposureTable table, float[] gaps) {
        if (scene.overexposed < tuning.clippingThreshold) return new ShortResult(null, null, null, 0);

        boolean nice = scene.mode >= 9 && scene.mode <= 13;
        float time = base.exposure.timeNs;
        float gain = base.exposure.gain;
        float sensitivity = time * gain;
        float period = adjustment.periodNs;
        float minimumGain = table.minimumGain();
        float minimumTime = table.minimumTimeNs();
        float sensorGainFloor = Math.abs(minimumGain) < EPSILON ? adjustment.vaeMinimumGain : minimumGain;
        float screenThreshold = tuning.bandingScreen > .001f ? tuning.bandingScreen : .01f;
        float bandThreshold = input.screenScene ? screenThreshold : nice ? tuning.bandingNice : tuning.bandingRaw;
        boolean bandingEligible = tuning.antiBanding != 0 && input.motionMetric >= bandThreshold
                && period > 0f && baseInput.forceDebandingEnabled;
        float bandingMinTime = period / 1.1f;
        float nearMinimumSensitivity = (period * sensorGainFloor) * (!nice && !input.screenScene ? 1.3f : 1f);
        int nearBanding = bandingEligible && time >= bandingMinTime && sensitivity >= nearMinimumSensitivity ? 2 : 0;

        float safeEvAdjustment = scene.safeEv > 0f ? (float) Math.max(-(double) base.reductionEv - scene.safeEv, -4.0) : 0f;
        float offset = .5f * safeEvAdjustment;
        float nearEv = offset + input.requestedEv;
        float nearGap = gaps[0];
        float hdrEv = logExposure(1f / input.hdrRatio);
        if (!input.separateFarExposure) {
            nearEv = Math.min(nearEv, hdrEv);
            nearGap = Math.abs(tuning.singleShortGap) < EPSILON ? -4f : tuning.singleShortGap;
        }
        nearEv = Math.max(nearGap, Math.min(nearEv, -2f));
        float dcgMinimum = Math.max(1f, input.minimumDcgRatio);

        boolean superMoon = input.superMoonState == 2;
        boolean videoDcg = input.forceScene == 6;
        boolean reusePreview = Integer.compareUnsigned(context.control108, 0xff) > 0
                && Math.abs(reductionTuning.reuseTorchPreview - 1f) < EPSILON;
        Exposure near;
        if (videoDcg && !superMoon && (context.motionOverrideAllowed || reusePreview)) {
            near = new Exposure(input.videoTimeNs, input.videoGain, nearEv, true);
        } else if (scene.mode == 9 && context.control468 != 0 && context.state674 == 1 && !superMoon) {
            nearEv = Math.min(Math.max(nearEv, -logExposure(input.maximumDcgRatio)), -logExposure(dcgMinimum));
            near = new Exposure(time, gain / expExposure(Math.abs(nearEv)), nearEv, true);
        } else {
            float factor = superMoon ? 64f : expExposure(Math.abs(nearEv));
            near = negativeExposure(new Exposure(time, gain, nearEv, true), factor, minimumTime,
                    minimumGain, period, nearBanding, adjustment.vaeMinimumGain, table.size());
        }

        float nearSensitivity = near.timeNs * near.gain;
        float nearActualEv = logExposure(nearSensitivity / sensitivity);
        near = new Exposure(near.timeNs, near.gain, Math.min(nearActualEv, 0f), near.valid);

        int farBanding = 0;
        if (nice && bandingEligible && near.timeNs >= bandingMinTime) {
            float bandRatio = Math.max(scene.hdrSensitivity / scene.baselineSensitivity, Math.max(2f, tuning.bandRatioFloor));
            float farBandThreshold = input.screenScene ? screenThreshold
                    : tuning.bandingFarNice > .001f ? tuning.bandingFarNice : 9.9f;
            boolean mayUseQuarterPeriod = nearSensitivity > scene.baselineSensitivity
                    || expExposure(Math.abs(near.ev)) < bandRatio;
            farBanding = mayUseQuarterPeriod && input.motionMetric <= farBandThreshold ? 3 : 4;
        }

        boolean videoNice = videoDcg && context.state674 == 0 && scene.mode == 9;
        float farEv;
        if (superMoon) {
            farEv = -12f;
        } else if (videoNice && (input.sensorModeIndex == 0x1f || input.sensorModeIndex == 1) && input.touchEv != 0) {
            farEv = Math.max(gaps[1], hdrEv);
        } else {
            farEv = Math.max(gaps[1], Math.min((offset + near.ev) + input.requestedEv, nearActualEv - 2f));
            if (videoNice) {
                float maxGap = tuning.videoGap > .001f ? tuning.videoGap : 5f;
                farEv = Math.max(farEv, hdrEv - maxGap);
            }
        }
        Exposure far = negativeExposure(new Exposure(time, gain, farEv, true), expExposure(Math.abs(farEv)),
                minimumTime, minimumGain, period, farBanding, adjustment.vaeMinimumGain, table.size());
        float farSensitivity = far.timeNs * far.gain;
        far = new Exposure(far.timeNs, far.gain, Math.min(logExposure(farSensitivity / sensitivity), 0f), far.valid);

        Exposure hcg = null;
        if (context.control468 != 0) {
            float gainRatio = Math.min(Math.max(sensitivity / farSensitivity, dcgMinimum), input.maximumDcgRatio);
            float hcgGain = far.gain * gainRatio;
            float hcgEv = (float) (Math.log10(sensitivity / (far.timeNs * hcgGain)) * -LOG2_10);
            hcg = new Exposure(far.timeNs, hcgGain, hcgEv, true);
        }
        int nearFlags = 1;
        if (Math.abs(far.timeNs - minimumTime) < EPSILON && input.separateFarExposure) {
            float halfEv = far.ev * .5f;
            near = new Exposure(far.timeNs * expExposure(Math.abs(halfEv)), far.gain, halfEv, far.valid);
            nearFlags = 0;
        }
        return new ShortResult(near, far, hcg, nearFlags);
    }


    static final class LongResult {
        final Exposure standard, lowConversionGain, highResolution;

        LongResult(Exposure standard, Exposure lowConversionGain, Exposure highResolution) {
            this.standard = standard;
            this.lowConversionGain = lowConversionGain;
            this.highResolution = highResolution;
        }
    }

    static LongResult calculateLong(Scene scene, Context context, BaseResult base, BaseInput preview,
                                    BaseAdjustment adjustment, VivoHdrTuning.ExposureTable table,
                                    float dcgMaxLcgGain, float maximumTime, float requestedEv, float maxEvGap,
                                    float highResolutionGainCap, float baseResolutionGainCap) {
        float time = base.exposure.timeNs;
        float gain = base.exposure.gain;
        float sensitivity = time * gain;
        float desiredEv = 0f;
        if (scene.mode == 10 || scene.mode == 9 && (context.state674 == 1 || context.state688 == 1)) {
            desiredEv = Math.min(requestedEv - scene.safeEv, maxEvGap);
        } else if (scene.mode == 9 && context.state674 == 0) {
            time = preview.previewTimeNs;
            gain = preview.previewGain;
            sensitivity = time * gain;
            desiredEv = logExposure((scene.hdrSensitivity / scene.baselineSensitivity) * scene.safeMultiplier);
        }
        float targetEv = Math.min(Math.max(desiredEv, 1f), maxEvGap);
        Exposure ev0 = new Exposure(base.exposure.timeNs, base.exposure.gain, 0f, true);
        Exposure exposure = positiveExposure(new Exposure(time, gain, targetEv, true),
                expExposure(Math.abs(targetEv)), table.minimumTimeNs(), table.minimumGain(),
                maximumTime, ev0, table.size());
        float longSensitivity = exposure.timeNs * exposure.gain;
        Exposure standard = new Exposure(exposure.timeNs, exposure.gain,
                logExposure(longSensitivity / sensitivity), exposure.valid);
        Exposure lcg = null;
        if (context.control468 != 0) {
            float minGain = Math.abs(table.minimumGain()) < EPSILON ? adjustment.vaeMinimumGain : table.minimumGain();
            float ratio = Math.min(Math.max(longSensitivity / sensitivity, Math.max(1f, preview.minimumDcgRatio)),
                    Math.max(1f, preview.maximumDcgRatio));
            float lcgGain = Math.min(Math.max(standard.gain / ratio, minGain), dcgMaxLcgGain);
            float lcgEv = (float) (Math.log10(sensitivity / (standard.timeNs * lcgGain)) * -LOG2_10);
            lcg = new Exposure(standard.timeNs, lcgGain, lcgEv, true);
        }
        HighResolutionExposure highRes = rewriteHighResolution(ev0.gain, ev0.timeNs, adjustment.periodNs,
                highResolutionGainCap, baseResolutionGainCap);
        Exposure highResolution = new Exposure(highRes.timeNs, highRes.gain,
                logExposure((highRes.timeNs * highRes.gain) / (ev0.timeNs * ev0.gain)), true);
        return new LongResult(standard, lcg, highResolution);
    }


    static final class Bracket {
        final BaseResult base;
        final ShortResult shorter;
        final LongResult longer;
        final int flags, tableKind, tableIndex, sensitivityRatio;
        final float storedMotion;

        Bracket(BaseResult base, ShortResult shorter, LongResult longer, TableSelection selection, Reduction reduction) {
            this.base = base;
            this.shorter = shorter;
            this.longer = longer;
            this.flags = (selection.flags & 0x5400) != 0 ? selection.flags | 2 : selection.flags;
            this.tableKind = selection.kind;
            this.tableIndex = selection.index;
            this.sensitivityRatio = reduction.sensitivityRatio;
            this.storedMotion = reduction.storedMotion;
        }

        VivoHdrSchedule.Slot[] slots() {
            return new VivoHdrSchedule.Slot[]{
                    VivoHdrSchedule.Slot.fromNanos(0f, base.exposure.gain, base.exposure.timeNs),
                    slot(shorter.near), slot(shorter.far), null,
                    slot(longer.standard), slot(shorter.highConversionGain), slot(longer.lowConversionGain),
                    slot(longer.highResolution)
            };
        }

        private static VivoHdrSchedule.Slot slot(Exposure exposure) {
            return exposure == null || !exposure.valid ? null
                    : VivoHdrSchedule.Slot.fromNanos(exposure.ev, exposure.gain, exposure.timeNs);
        }
    }

    static Bracket calculate(Scene metrics, Context context, BaseInput preview, BaseAdjustment adjustment,
                             ReductionTuning reductionTuning, ShortTuning shortTuning, ShortInput shortInput,
                             VivoHdrTuning.ExposureTable[] raw, VivoHdrTuning.ExposureTable[] nice,
                             VivoHdrTuning.BlurKnot[] blur, float[] gaps, float dcgMaxLcgGain, float maximumTime,
                             float requestedEv, float highResolutionGainCap, float baseResolutionGainCap) {
        Scene scene = new Scene();
        scene.mode = metrics.mode;
        scene.baselineSensitivity = metrics.baselineSensitivity;
        scene.hdrSensitivity = metrics.hdrSensitivity;
        scene.safeEv = context.debug && Math.abs(context.debugSafeEv) >= EPSILON ? context.debugSafeEv : metrics.safeEv;
        scene.safeMultiplier = expExposure(scene.safeEv);
        scene.motion = metrics.motion;
        scene.overexposed = metrics.overexposed;
        scene.histogramThreshold = metrics.histogramThreshold;
        scene.previousSensitivity = metrics.previousSensitivity;
        scene.useHistogramThreshold = metrics.useHistogramThreshold;
        scene.limitMotion = metrics.limitMotion;
        TableSelection selection = exposureTable(scene.mode, context);
        VivoHdrTuning.ExposureTable table = (scene.mode >= 9 && scene.mode <= 13 ? nice : raw)[selection.index];
        Reduction reduction = decreaseEv(scene, context, reductionTuning);
        BaseResult base = calculateBase(scene, context, reductionTuning, reduction, preview, raw, nice, blur, adjustment);
        ShortResult shorter = calculateShort(scene, context, reductionTuning, base, preview, adjustment, shortTuning,
                shortInput, table, gaps);
        LongResult longer = calculateLong(scene, context, base, preview, adjustment, table, dcgMaxLcgGain, maximumTime,
                requestedEv, gaps[2], highResolutionGainCap, baseResolutionGainCap);
        return new Bracket(base, shorter, longer, selection, reduction);
    }

    static Exposure positiveExposure(Exposure exposure, float factor, float minimumTime,
                                     float minimumGain, float cap, Exposure base, int entries) {
        if (entries < 2 || minimumTime * minimumGain <= 0f) {
            return new Exposure(exposure.timeNs, exposure.gain, exposure.ev, false);
        }
        float time = base.timeNs >= cap || Math.abs(factor - 1f) < EPSILON
                ? (float) (base.timeNs * 1.1) : Math.min(exposure.timeNs * factor, cap);
        return new Exposure(time, base.gain, exposure.ev, true);
    }
}
