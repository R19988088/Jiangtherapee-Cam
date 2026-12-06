package com.prismraw.camera;

/** PD2547MA RAW HDR exposure arbitration for the frame markers produced by camera policy. */
final class VivoHdrSchedule {
    private static final float NS_PER_MS = 1_000_000f;
    private static final float ISO_PER_GAIN = 50f;
    private static final float MARKER_PREVIEW = 101f;
    private static final float MARKER_TRANSITION = 102f;

    private VivoHdrSchedule() {}

    static final class Sensor {
        final long minNs, maxNs, frameNs;
        final float minGain;
        final int maxIso, timeNumerator, timeDenominator;

        Sensor(long minNs, long maxNs, float minGain, int maxIso, long frameNs,
               int timeNumerator, int timeDenominator) {
            this.minNs = minNs;
            this.maxNs = maxNs;
            this.minGain = minGain;
            this.maxIso = maxIso;
            this.frameNs = frameNs;
            this.timeNumerator = timeNumerator;
            this.timeDenominator = timeDenominator;
        }

        float clampTime(float timeNs) {
            return Math.max((float) minNs, Math.min(timeNs, (float) maxNs));
        }
    }

    static final class Frame {
        final long timeNs;
        final float gain, sensitivity;

        Frame(long timeNs, float gain, float sensitivity) {
            this.timeNs = timeNs;
            this.gain = gain;
            this.sensitivity = sensitivity;
        }
    }

    static final class Base {
        final float timeNs, iso;

        Base(float timeNs, float iso) {
            this.timeNs = timeNs;
            this.iso = iso;
        }
    }

    static final class Slot {
        final float ev, gain, timeMs;

        Slot(float ev, float gain, float timeMs) {
            this.ev = ev;
            this.gain = gain;
            this.timeMs = timeMs;
        }

        static Slot fromNanos(float ev, float gain, float timeNs) {
            return new Slot(ev, gain, timeNs / NS_PER_MS);
        }

        long timeNs() { return (long) (timeMs * NS_PER_MS); }
    }

    static final class Plan {
        final Slot[] longSlots, shortSlots;
        final float countdownMs, extremeEv;

        Plan(Slot[] longSlots, Slot[] shortSlots, float countdownMs, float extremeEv) {
            this.longSlots = longSlots;
            this.shortSlots = shortSlots;
            this.countdownMs = countdownMs;
            this.extremeEv = extremeEv;
        }
    }

    /** Frame counts and ordering emitted by the original scene detector. */
    static final class FrameMarkers {
        final int forward, ev0, evm, evmm, echoCount, echoIndex, transitionCount, transitionStart;
        final int[] backward, groupCounts;

        FrameMarkers(int forward, int ev0, int evm, int evmm, int echoCount, int echoIndex,
                     int transitionCount, int transitionStart, int[] backward, int[] groupCounts) {
            this.forward = forward;
            this.ev0 = ev0;
            this.evm = evm;
            this.evmm = evmm;
            this.echoCount = echoCount;
            this.echoIndex = echoIndex;
            this.transitionCount = transitionCount;
            this.transitionStart = transitionStart;
            this.backward = backward;
            this.groupCounts = groupCounts;
        }
    }

    static FrameMarkers frameMarkers(int mode, int sceneFlags, int forward, int ev0, int evm, int evmm,
                                     boolean livePhoto, boolean dummyFrames, int dummyCount) {
        if (forward < 0 || ev0 < 0 || evm < 0 || evmm < 0 || dummyCount < 0)
            throw new IllegalArgumentException("Negative RAW HDR frame count");
        if (sceneFlags == 1 || livePhoto) evmm = 0;
        if (forward >= 7) forward = 1;
        if (ev0 > 0 && (ev0 < 4 || ev0 > 9)) ev0 = 4;
        if (evm >= 3) evm = 1;
        if (evmm >= 3) evmm = 1;
        int echoCount = forward == 0 && !dummyFrames ? 1 : 0;
        int echoIndex = echoCount == 0 ? -1 : (ev0 + evm + evmm + 1) / 2;
        int transitionCount = dummyFrames ? dummyCount : 0;
        int transitionStart = dummyFrames ? 3 : -1;
        int total = ev0 + evm + evmm + echoCount + transitionCount;
        if (total > 16) throw new IllegalArgumentException("RAW HDR marker table exceeds 16 slots");
        int[] markers = new int[total];
        int exposureIndex = 0;
        for (int i = 0; i < total; ++i) {
            if (mode == 2 && transitionStart > 0 && i >= transitionStart && i < transitionStart + transitionCount) {
                markers[i] = 102;
            } else if (mode != 2 && i == echoIndex) {
                markers[i] = 101;
            } else {
                if (mode == 1) {
                    markers[i] = exposureIndex < ev0 ? 0 : exposureIndex < ev0 + evm ? -100 : -200;
                } else {
                    markers[i] = exposureIndex < evm ? -100 : exposureIndex < evm + evmm ? -200 : 0;
                }
                ++exposureIndex;
            }
        }
        int[] order = mode == 1 || mode == 2 ? new int[]{forward, ev0, evm, evmm} : new int[]{forward, evm, evmm, ev0};
        int size = 0;
        for (int count : order) if (count > 0) ++size;
        int[] groups = new int[size];
        int next = 0;
        for (int count : order) if (count > 0) groups[next++] = count;
        return new FrameMarkers(forward, ev0, evm, evmm, echoCount, echoIndex, transitionCount,
                transitionStart, markers, groups);
    }

    static Base selectBase(long shutterNs, int iso, Frame source, Sensor sensor) {
        if (shutterNs != 0 && iso != 0) return new Base(shutterNs, iso);
        if (shutterNs != 0) {
            float gain = source.sensitivity / (float) shutterNs;
            float chosenIso = Math.max(sensor.minGain * ISO_PER_GAIN,
                    Math.min(gain * ISO_PER_GAIN, sensor.maxIso));
            return new Base(shutterNs, chosenIso);
        }
        if (iso != 0) {
            float sensitivity = source.sensitivity * ISO_PER_GAIN;
            long limit = Math.min(sensor.maxNs, sensor.frameNs * sensor.timeNumerator / sensor.timeDenominator);
            return new Base(sensor.clampTime(Math.min(sensitivity / iso, (float) limit)), iso);
        }
        return new Base(sensor.clampTime(source.timeNs), source.gain * ISO_PER_GAIN);
    }

    private static float log2(float value) {
        return (float) (Math.log(value) / Math.log(2.0));
    }

    static Slot manualSlot(int marker, Base base, Frame preview, Sensor sensor) {
        if (marker == 101) return Slot.fromNanos(MARKER_PREVIEW, preview.gain, preview.timeNs);
        float baseMs = base.timeNs / NS_PER_MS;
        if (marker == 0) return new Slot(0f, base.iso / ISO_PER_GAIN, baseMs);
        if (marker == 100) {
            float gain = base.iso / ISO_PER_GAIN;
            return baseMs > 300f ? new Slot(1f, gain + gain, baseMs) : new Slot(1f, gain, baseMs + baseMs);
        }
        int stops;
        switch (marker) {
            case -100: stops = 3; break;
            case -200: stops = 6; break;
            default: throw new IllegalArgumentException("Unsupported manual RAW HDR marker " + marker);
        }
        float gain = base.iso / (ISO_PER_GAIN * (1 << stops));
        if (gain >= sensor.minGain) return new Slot(-stops, gain, baseMs);
        float targetMs = baseMs * gain / sensor.minGain;
        float timeNs = targetMs * NS_PER_MS;
        float cappedNs = sensor.clampTime(timeNs);
        if (timeNs == cappedNs) return new Slot(-stops, sensor.minGain, targetMs);
        float cappedMs = cappedNs / NS_PER_MS;
        float baseSensitivity = base.timeNs * base.iso / (NS_PER_MS * ISO_PER_GAIN);
        float ev = Math.min(0f, log2(sensor.minGain * cappedMs / baseSensitivity));
        return new Slot(ev, sensor.minGain, cappedMs);
    }

    static Slot aecSlot(int marker, Frame preview, Slot[] exposureTable) {
        if (marker == 101) return Slot.fromNanos(MARKER_PREVIEW, preview.gain, preview.timeNs);
        if (marker == 102) return new Slot(MARKER_TRANSITION, preview.gain, 20f);
        int index;
        switch (marker) {
            case 0: index = 0; break;
            case -100: index = 1; break;
            case -200: index = 2; break;
            case 100: index = 4; break;
            case -190: index = 5; break;
            case 90: index = 6; break;
            default: throw new IllegalArgumentException("Unsupported automatic RAW HDR marker " + marker);
        }
        return exposureTable[index];
    }

    static final class CameraExposure {
        final long timeNs;
        final int iso;

        CameraExposure(long timeNs, int iso) {
            this.timeNs = timeNs;
            this.iso = iso;
        }
    }

    static CameraExposure[] projectBracket(int[] markers, Frame preview, Slot[] table, Sensor sensor, int minIso) {
        Slot[] requested = longPlan(sensor, preview, 0, 0, false, markers, table).longSlots;
        int[] firstByGroup = {-1, -1, -1};
        for (int i = 0; i < markers.length; ++i) {
            int group = mergeGroup(markers[i]);
            if (group >= 0 && firstByGroup[group] == -1) firstByGroup[group] = i;
        }
        CameraExposure[] groups = new CameraExposure[firstByGroup.length];
        double previous = Double.POSITIVE_INFINITY;
        for (int g = 0; g < groups.length; g++) {
            int index = firstByGroup[g];
            if (index == -1) continue;
            Slot slot = requested[index];
            if (slot == null || !Float.isFinite(slot.gain) || !(slot.gain > 0f) || slot.timeNs() <= 0) {
                if (g == 0) throw new IllegalArgumentException("自动曝光缺少基准档");
                continue;
            }
            double desired = (double) slot.timeNs() * slot.gain * ISO_PER_GAIN;
            long time = boundedTime(slot.timeNs(), sensor);
            long roundedIso = Math.round(desired / time);
            int iso = (int) Math.max(minIso, Math.min(sensor.maxIso, roundedIso));
            if (roundedIso != iso) time = boundedTime(Math.round(desired / iso), sensor);
            double actual = (double) time * iso;
            if (actual >= previous * .99) continue;
            previous = actual;
            groups[g] = new CameraExposure(time, iso);
        }
        if (groups[0] == null) throw new IllegalArgumentException("拍摄计划缺少基准档");

        // Evaluate distinct exposures by role, then restore the firmware's requested shot order.
        CameraExposure[] output = new CameraExposure[markers.length];
        for (int i = 0; i < markers.length; i++) {
            int group = mergeGroup(markers[i]);
            if (group >= 0) {
                output[i] = groups[group];
            } else {
                output[i] = projectSlot(requested[i], sensor, minIso);
            }
        }
        return output;
    }

    static CameraExposure[] projectProRaw(int[] markers, Frame preview, long shutterNs, int iso,
                                          Sensor sensor, int minIso) {
        Slot[] requested = longPlan(sensor, preview, shutterNs, iso, true, markers, null).longSlots;
        CameraExposure[] output = new CameraExposure[markers.length];
        for (int i = 0; i < output.length; ++i) output[i] = projectSlot(requested[i], sensor, minIso);
        return output;
    }

    static CameraExposure[] projectProRawCapture(int[] markers, Frame preview, long shutterNs, int iso,
                                                 Sensor sensor, int minIso) {
        CameraExposure[] output = projectProRaw(markers, preview, shutterNs, iso, sensor, minIso);
        // Camera2 can project two firmware brackets onto the same physical exposure.
        // Compare in exposure order even when the firmware requests the short frames first.
        double previous = Double.POSITIVE_INFINITY;
        for (int group = 0; group < 3; ++group) {
            int first = -1;
            for (int i = 0; i < markers.length; ++i) {
                if (mergeGroup(markers[i]) == group && output[i] != null) {
                    first = i;
                    break;
                }
            }
            if (first < 0) continue;
            CameraExposure shot = output[first];
            double sensitivity = (double) shot.timeNs * shot.iso;
            if (sensitivity < .99 * previous) {
                previous = sensitivity;
            } else {
                for (int i = first; i < markers.length; ++i) {
                    if (mergeGroup(markers[i]) == group) output[i] = null;
                }
            }
        }
        return output;
    }

    static void applyCamera2PreviewEcho(int[] markers, CameraExposure[] exposures, Frame preview,
                                        Sensor sensor, int minIso, int antiBandingHz) {
        int echoIndex = -1;
        CameraExposure baseline = null;
        for (int i = 0; i < markers.length; ++i) {
            if (markers[i] == 101) echoIndex = i;
            if (markers[i] == 0 && baseline == null) baseline = exposures[i];
        }
        if (echoIndex < 0 || baseline == null || preview.sensitivity < 1e-6f) return;

        // Camera2 exposes one preview record with no auxiliary EV offset. Use the HAL's
        // neutral compensation case and project its shutter cap onto the actual bracket.
        long time = (long) Math.min((float) preview.timeNs, (float) baseline.timeNs);
        long period = antiBandingHz == 60 ? 8_333_333L : 10_000_000L;
        if (time > period) time -= time % period;
        time = boundedTime(time, sensor);
        int iso = Math.round((preview.sensitivity / (float) time) * ISO_PER_GAIN);
        exposures[echoIndex] = new CameraExposure(time, Math.max(minIso, Math.min(sensor.maxIso, iso)));
    }

    private static int mergeGroup(int marker) {
        return marker == 0 ? 0 : marker == -100 ? 1 : marker == -200 ? 2 : -1;
    }

    private static CameraExposure projectSlot(Slot slot, Sensor sensor, int minIso) {
        if (slot == null) return null;
        return new CameraExposure(boundedTime(slot.timeNs(), sensor),
                Math.max(minIso, Math.min(sensor.maxIso, Math.round(slot.gain * ISO_PER_GAIN))));
    }

    private static long boundedTime(long time, Sensor sensor) {
        return Math.max(sensor.minNs, Math.min(sensor.maxNs, time));
    }

    private static Plan longPlan(Sensor sensor, Frame preview, long shutterNs, int iso,
                                 boolean proRaw, int[] markers, Slot[] table) {
        return arbitrate(sensor, preview, preview, preview, shutterNs, iso, proRaw, true,
                0, 0, 0, markers, null, null, table);
    }

    static Plan arbitrate(Sensor sensor, Frame preview, Frame source, Frame extreme,
                          long shutterNs, int iso, boolean proRaw, boolean maae,
                          int dualType, int dualSelector, int rawMode, int[] longMarkers,
                          int[] shortMarkers, float[] longReferenceMs, Slot[] exposureTable) {
        int count = longMarkers.length;
        boolean writeShort = maae && dualType == 1 && dualSelector == 2;
        if (count > 16 || writeShort && (shortMarkers == null || shortMarkers.length != count
                || longReferenceMs == null || longReferenceMs.length != count))
            throw new IllegalArgumentException("Invalid RAW HDR slot count");
        Slot[] longs = new Slot[count], shorts = new Slot[count];
        Base base = proRaw ? selectBase(shutterNs, iso, source, sensor) : null;
        float countdown = 0f;
        float extremeEv = dualType == 1 ? Math.min(0f, log2(extreme.sensitivity / preview.sensitivity)) : 0f;
        for (int i = 0; i < count; ++i) {
            int marker = longMarkers[i];
            longs[i] = !maae ? new Slot(0f, 0f, 0f) : proRaw ? manualSlot(marker, base, preview, sensor)
                    : aecSlot(marker, preview, exposureTable);
            if (longs[i] != null && marker != 101 && marker != 102) countdown += longs[i].timeMs;
            if (writeShort) {
                Slot slot = proRaw ? new Slot(0f, 0f, 0f) : aecSlot(shortMarkers[i], extreme, exposureTable);
                if (!proRaw && rawMode == 5 && slot.timeMs >= longReferenceMs[i])
                    slot = new Slot(slot.ev, sensor.minGain, .1f);
                shorts[i] = slot;
            }
        }
        return new Plan(longs, shorts, countdown, extremeEv);
    }
}
