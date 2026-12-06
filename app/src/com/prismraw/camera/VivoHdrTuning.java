package com.prismraw.camera;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.HashMap;
import java.util.Map;

/** Select the appropriate PD2547MA Chromatix module from a sensor's complete tuning table. */
final class VivoHdrTuning {
    static final String RAW_V2 = "vivoRawHdr_V2";
    static final String SUPER_NS_V2 = "vivoSuperNsRawHdr_V2";
    static final String COMMON = "vivoRawHDRCommon";
    static final String RAW_TABLE = "vivoRawHDRExpTable";
    static final String NICE_TABLE = "vivoNICEExpTable";
    private static final int NO_LINK = -1;

    static final class Mode {
        final int kind, submode;
        Mode(int kind, int submode) {
            if (kind < 0 || kind > 65535 || submode < 0 || submode > 65535)
                throw new IllegalArgumentException("Invalid TuningMode");
            this.kind = kind;
            this.submode = submode;
        }
        int key() { return (kind << 16) | submode; }
    }

    static final class Module {
        final int id, canonicalId;
        private final ByteBuffer binary;
        private final int offset, length;

        Module(int id, int canonicalId, ByteBuffer binary, int offset, int length) {
            this.id = id;
            this.canonicalId = canonicalId;
            this.binary = binary;
            this.offset = offset;
            this.length = length;
        }

        byte[] payload() {
            byte[] bytes = new byte[length];
            ByteBuffer source = binary.duplicate();
            source.position(offset);
            source.get(bytes);
            return bytes;
        }

        void applyCommon(VivoRawHdrExposure.State state) {
            state.commonEnable = commonFloat(0xa4);
            state.commonOverCap = commonFloat(0xa8);
            state.commonHighEv = commonFloat(0xac);
            state.commonLowEv = commonFloat(0xb8);
        }

        VivoMaae.ReductionTuning reductionTuning() {
            float[][] settings = new float[3][2];
            float[][] sensitivities = new float[3][2];
            for (int i = 0; i < settings.length; ++i) {
                for (int j = 0; j < settings[i].length; ++j) {
                    int delta = i * 8 + j * 4;
                    settings[i][j] = commonFloat(0x34 + delta);
                    sensitivities[i][j] = commonFloat(0x54 + delta);
                }
            }
            return new VivoMaae.ReductionTuning(commonFloat(0x74), settings, sensitivities, commonFloat(0xb0));
        }


        VivoMaae.ShortTuning shortTuning() {
            VivoMaae.ShortTuning tuning = new VivoMaae.ShortTuning();
            tuning.antiBanding = Byte.toUnsignedInt(binary.get(offset + 20));
            tuning.clippingThreshold = commonFloat(0x2c);
            tuning.bandingRaw = commonFloat(0x78);
            tuning.bandingNice = commonFloat(0x7c);
            tuning.bandRatioFloor = commonFloat(0x98);
            tuning.bandingFarNice = commonFloat(0x9c);
            tuning.videoGap = commonFloat(0xa0);
            tuning.singleShortGap = commonFloat(0xac);
            tuning.bandingScreen = commonFloat(0xb4);
            return tuning;
        }

        float maximumLongExposureTimeNs() { return commonFloat(0x50); }

        float[] evGaps(int sensorMode) {
            float[] regular = {commonFloat(0x80), commonFloat(0x84), commonFloat(0x88)};
            float[] niceQuad = {commonFloat(0x8c), commonFloat(0x90), commonFloat(0x94)};
            return VivoMaae.evGaps(sensorMode, regular, niceQuad);
        }

        private float commonFloat(int nativeOffset) {
            if (length != 210) throw new IllegalArgumentException("Invalid RAW HDR Common module");
            // The native body begins at +0x28 and inserts two bytes after the first field.
            return binary.getFloat(offset + 20 + nativeOffset - 0x28 - 2);
        }
    }

    private static final class Node {
        final Mode mode;
        final int link;
        final Map<Integer, Node> children = new HashMap<>();
        final Map<String, Module> modules = new HashMap<>();

        Node(Mode mode, int link) {
            this.mode = mode;
            this.link = link;
        }
    }

    /** Sensor exposure table entry after applying the selected sensitivity correction. */
    static final class Exposure {
        final float gain, sensitivity;
        final long timeNs;

        Exposure(float gain, long timeNs, float sensitivity) {
            this.gain = gain;
            this.timeNs = timeNs;
            this.sensitivity = sensitivity;
        }
    }


    static final class BlurKnot {
        final float sensitivity, pixels, maxGain;
        BlurKnot(float sensitivity, float pixels, float maxGain) {
            this.sensitivity = sensitivity;
            this.pixels = pixels;
            this.maxGain = maxGain;
        }
    }

    static final class ExposureTable {
        final float correction, tail;
        private final float[] gains;
        private final long[] times;
        private final boolean[] timeFirst;

        ExposureTable(float correction, float tail, ByteBuffer entries, int count) {
            if (count <= 0 || entries.remaining() != 16L * count || !(correction > 0))
                throw new IllegalArgumentException("Invalid exposure table");
            this.correction = correction;
            this.tail = tail;
            gains = new float[count];
            times = new long[count];
            timeFirst = new boolean[count];
            for (int i = 0; i < count; ++i) {
                gains[i] = entries.getFloat();
                times[i] = entries.getLong();
                timeFirst[i] = entries.getInt() != 0;
            }
        }


        int size() { return gains.length; }
        float minimumGain() { return gains[0]; }
        float maximumGain() { return gains[gains.length - 1]; }
        long minimumTimeNs() { return times[0]; }
        long maximumTimeNs() { return times[times.length - 1]; }

        Exposure lookup(float sensitivity) {
            int last = gains.length - 1;
            float target = Math.min(Math.max(sensitivity / correction, (float) times[0] * gains[0]),
                    (float) times[last] * gains[last]);
            int upper = 1;
            while (upper <= last && target >= (float) times[upper] * gains[upper]) ++upper;
            int lower = upper - 1;
            long time = times[lower];
            float gain = gains[lower];
            float ratio = target / ((float) time * gain);
            if (ratio <= 1f || upper > last) return new Exposure(gain, time, target);
            float timeRatio, gainRatio;
            if (timeFirst[lower]) {
                float cap = (float) times[upper] / (float) time;
                timeRatio = Math.min(ratio, cap);
                gainRatio = ratio < cap ? 1f : ratio / cap;
            } else {
                float cap = gains[upper] / gain;
                gainRatio = Math.min(ratio, cap);
                timeRatio = ratio < cap ? 1f : ratio / cap;
            }
            time += (long) ((timeRatio - 1f) * (float) time);
            return new Exposure(gain * gainRatio, time, target);
        }
    }

    private final Node[] nodes;
    private final Map<Integer, ByteBuffer> pointers = new HashMap<>();

    VivoHdrTuning(byte[] bytes) {
        ByteBuffer data = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN);
        if (data.capacity() < 0xa8 || !ascii(data, 0, 20).equals("QTI Chromatix Header")
                || data.getInt(0x1c) != data.capacity() - 4 || data.getShort(0x20) != 5)
            throw new IllegalArgumentException("Invalid V5 Chromatix header");
        int[] sectionOffsets = new int[4], sectionSizes = new int[4];
        int sections = data.getInt(0xa4);
        if (sections < 4 || sections > (data.capacity() - 0xa8) / 12)
            throw new IllegalArgumentException("Invalid Chromatix section table");
        for (int i = 0; i < sections; ++i) {
            int offset = 0xa8 + 12 * i;
            int type = data.getInt(offset), start = data.getInt(offset + 4), size = data.getInt(offset + 8);
            if (start < 0 || size < 0 || start > data.capacity() - size)
                throw new IllegalArgumentException("Chromatix section lies outside input");
            if (type >= 0 && type < 4) {
                sectionOffsets[type] = start;
                sectionSizes[type] = size;
            }
        }
        int modeSize = sectionSizes[2] - 32;
        if (sectionSizes[0] == 0 || sectionSizes[0] % 60 != 0 || sectionSizes[1] == 0
                || modeSize <= 0 || modeSize % 24 != 0)
            throw new IllegalArgumentException("Invalid Chromatix data or mode section");
        nodes = new Node[modeSize / 24];
        for (int i = 0; i < nodes.length; ++i) {
            int offset = sectionOffsets[2] + 32 + i * 24;
            int id = data.getInt(offset);
            Mode mode = new Mode(Short.toUnsignedInt(data.getShort(offset + 4)),
                    Short.toUnsignedInt(data.getShort(offset + 6)));
            int parentId = data.getInt(offset + 12), link = data.getInt(offset + 16);
            if (id != i || parentId < 0 || parentId > i || (i != 0 && parentId == i)
                    || (link != NO_LINK && (link < 0 || link >= nodes.length)))
                throw new IllegalArgumentException("Invalid Chromatix mode tree");
            Node parent = i == 0 ? null : nodes[parentId];
            if (parent != null && parent.mode.key() == mode.key()) nodes[i] = parent;
            else {
                nodes[i] = new Node(mode, link);
                if (parent != null && parent.children.put(mode.key(), nodes[i]) != null)
                    throw new IllegalArgumentException("Duplicate Chromatix mode");
            }
        }
        if (sectionSizes[3] == 0 || sectionSizes[3] % 16 != 0)
            throw new IllegalArgumentException("Invalid Chromatix pointer section");
        for (int i = 0; i < sectionSizes[3] / 16; ++i) {
            int offset = sectionOffsets[3] + 16 * i;
            int id = data.getInt(offset), body = data.getInt(offset + 4), length = data.getInt(offset + 8);
            if (body < 0 || length < 0 || body > sectionSizes[1] - length)
                throw new IllegalArgumentException("Invalid Chromatix pointer");
            ByteBuffer pointer = data.duplicate();
            pointer.position(sectionOffsets[1] + body);
            pointer.limit(pointer.position() + length);
            if (pointers.put(id, pointer.slice().order(ByteOrder.LITTLE_ENDIAN)) != null)
                throw new IllegalArgumentException("Duplicate Chromatix pointer");
        }
        for (int i = 0; i < sectionSizes[0] / 60; ++i) {
            int offset = sectionOffsets[0] + i * 60;
            String name = ascii(data, offset + 4, 32);
            if (!name.equals(RAW_V2) && !name.equals(SUPER_NS_V2) && !name.equals(COMMON)
                    && !name.equals(RAW_TABLE) && !name.equals(NICE_TABLE)) continue;
            int id = data.getInt(offset), mode = data.getInt(offset + 44);
            int body = data.getInt(offset + 48), length = data.getInt(offset + 52);
            int canonical = data.getInt(offset + 56);
            if (mode < 0 || mode >= nodes.length || body < 0 || length < 0 || body > sectionSizes[1] - length)
                throw new IllegalArgumentException("Invalid Chromatix module");
            Module module = new Module(id, canonical, data, sectionOffsets[1] + body, length);
            if (nodes[mode].modules.put(name, module) != null)
                throw new IllegalArgumentException("Duplicate Chromatix module");
        }
    }

    private static String ascii(ByteBuffer data, int offset, int length) {
        StringBuilder text = new StringBuilder(length);
        for (int i = 0; i < length; ++i) {
            int value = Byte.toUnsignedInt(data.get(offset + i));
            if (value == 0) break;
            text.append((char) value);
        }
        return text.toString();
    }

    private Node effective(Node node) {
        int visited = 0;
        while (node.link != NO_LINK) {
            if (++visited > nodes.length) throw new IllegalArgumentException("Cyclic Chromatix mode link");
            node = nodes[node.link];
        }
        return node;
    }

    private Node find(Node node, Mode[] modes, int start, int end, int level) {
        Node resolved = effective(node);
        for (int i = start; i < end; ++i) {
            Node matched = resolved.children.get(modes[i].key());
            if (matched == null) continue;
            if (level + 1 < end - start) matched = find(matched, modes, start, end, level + 1);
            if (matched != null) return matched;
        }
        return null;
    }

    Module select(String name, Mode[] modes) {
        if (modes.length == 0 || modes[0].kind != 0 || modes[0].submode != 0 || modes.length > 32)
            throw new IllegalArgumentException("TuningMode array must begin at root");
        Node node = nodes[0];
        Module selected = effective(node).modules.get(name);
        for (int start = 1; start < modes.length;) {
            int end = start + 1;
            while (end < modes.length && modes[end].kind == modes[start].kind) ++end;
            node = find(node, modes, start, end, 0);
            if (node == null) break;
            Module candidate = effective(node).modules.get(name);
            if (candidate != null) selected = candidate;
            start = end;
        }
        return selected;
    }

    private ByteBuffer pointer(int id) {
        ByteBuffer data = pointers.get(id);
        if (data == null) throw new IllegalArgumentException("Missing Chromatix pointer " + id);
        return data.duplicate().order(ByteOrder.LITTLE_ENDIAN);
    }

    ExposureTable[] exposureTables(String name, Mode[] modes) {
        if (!RAW_TABLE.equals(name) && !NICE_TABLE.equals(name))
            throw new IllegalArgumentException("Invalid exposure table name");
        Module module = select(name, modes);
        if (module == null) throw new IllegalArgumentException("Missing exposure module " + name);
        ByteBuffer body = ByteBuffer.wrap(module.payload()).order(ByteOrder.LITTLE_ENDIAN);
        int count = body.getInt(20);
        ByteBuffer records = pointer(body.getInt(24));
        if (count != 5 || records.remaining() != 16 * count)
            throw new IllegalArgumentException("Invalid exposure module record count");
        ExposureTable[] tables = new ExposureTable[count];
        for (int i = 0; i < count; ++i) {
            float correction = records.getFloat();
            int knots = records.getInt(), id = records.getInt();
            float tail = records.getFloat();
            tables[i] = new ExposureTable(correction, tail, pointer(id), knots);
        }
        return tables;
    }


    BlurKnot[] blurKnots(Mode[] modes) {
        Module module = select(RAW_TABLE, modes);
        if (module == null) throw new IllegalArgumentException("Missing RAW HDR exposure module");
        ByteBuffer body = ByteBuffer.wrap(module.payload()).order(ByteOrder.LITTLE_ENDIAN);
        int count = body.getInt(28);
        ByteBuffer entries = pointer(body.getInt(32));
        if (count < 0 || entries.remaining() != 12L * count)
            throw new IllegalArgumentException("Invalid blur knot count");
        BlurKnot[] knots = new BlurKnot[count];
        for (int i = 0; i < count; ++i)
            knots[i] = new BlurKnot(entries.getFloat(), entries.getFloat(), entries.getFloat());
        return knots;
    }

    VivoRawHdrExposure.Result calculate(Mode[] modes, boolean superNight, VivoRawHdrExposure.State state,
                                        VivoRawHdrExposure.Histogram normal, VivoRawHdrExposure.Histogram active) {
        Module v2 = select(superNight ? SUPER_NS_V2 : RAW_V2, modes);
        Module common = select(COMMON, modes);
        if (v2 == null || common == null) throw new IllegalArgumentException("Missing RAW HDR tuning for mode");
        common.applyCommon(state);
        return VivoRawHdrExposure.calculate(new VivoRawHdrExposure.Tuning(v2.payload()), state, normal, active);
    }
}
