package com.prismraw.camera;

/** PD2547MA tuning tables and capture-frame decision. */
final class VivoHdrFramePolicy {
    private VivoHdrFramePolicy() {}

    static final int SCENE_HDR = 22;

    static final class Decision {
        final int order, runMode, forward, ev0, evm, evmm;
        Decision(int order, int runMode, int forward, int ev0, int evm, int evmm) {
            this.order = order;
            this.runMode = runMode;
            this.forward = forward;
            this.ev0 = ev0;
            this.evm = evm;
            this.evmm = evmm;
        }
        VivoHdrSchedule.FrameMarkers markers(int sceneFlags, boolean livePhoto, boolean dummyFrames, int dummyCount) {
            return VivoHdrSchedule.frameMarkers(order, sceneFlags, forward, ev0, evm, evmm,
                    livePhoto, dummyFrames, dummyCount);
        }
    }

    // Original sensor keys in table order: 0 main, 1 wide, 2 tele, 3 p, 11 m_f, 14 m_f_A.
    // Each row contains the inclusive ISO ceiling, forward, EV0, EVM, and EVMM frame counts.
    // Source: frameInfo_baseCfg_tunning.json (SHA-256 ada87590bff072236d3ad7df837ffc87bfce1ab5058966c2d9af8e6ec9d95b2c).
    private static final int[][] DEFAULT = {{1500, 0, 5, 1, 1}, {3000, 0, 5, 1, 1}, {4500, 0, 5, 1, 1}, {6000, 0, 6, 1, 1}, {7500, 0, 6, 1, 1}, {9000, 0, 6, 1, 1}, {100000, 0, 6, 1, 1}};
    private static final int[][][] HDRLITE = {
        {{800, 4, 0, 1, 1}, {3200, 5, 0, 1, 1}, {100000, 6, 0, 1, 1}},
        {{100000, 5, 0, 1, 1}},
        {{100000, 6, 0, 1, 1}},
        {{100000, 6, 0, 1, 1}},
        {{100000, 6, 0, 1, 1}},
        {{100000, 6, 0, 1, 1}},
    };
    private static final int[][][] FASTNS = {
        {{100000, 0, 5, 1, 1}},
        {{100000, 0, 6, 1, 1}},
        {{100000, 0, 6, 1, 1}},
        {{100000, 0, 6, 1, 1}},
        {{100000, 0, 6, 1, 1}},
        {{100000, 0, 6, 1, 1}},
    };
    private static final int[][][] SUPERNS = {
        {{1000, 0, 7, 1, 1}, {100000, 0, 8, 1, 1}},
        {{5000, 0, 7, 1, 1}, {100000, 0, 8, 1, 1}},
        {{5000, 0, 7, 1, 1}, {100000, 0, 8, 1, 1}},
        {{5000, 0, 7, 1, 1}, {100000, 0, 8, 1, 1}},
        {{100000, 0, 5, 1, 1}},
        {{100000, 0, 5, 1, 1}},
    };
    private static final int[][][] TRIPOD = {
        {{100000, 0, 6, 1, 1}},
        {{100000, 0, 6, 1, 1}},
        {{100000, 0, 6, 1, 1}},
        {{100000, 0, 6, 1, 1}},
        {{100000, 0, 6, 1, 1}},
    };
    private static final int[][][] HDR = {
        {{100000, 0, 4, 1, 1}},
        {{100000, 0, 5, 1, 1}},
        {{100000, 0, 4, 1, 1}},
        {{100000, 0, 5, 1, 1}},
        {{100000, 0, 6, 1, 1}},
        {{100000, 0, 6, 1, 1}},
    };
    private static final int[][][] LLHDR = {
        {{100000, 0, 5, 1, 1}},
        {{100000, 0, 5, 1, 1}},
        {{100000, 0, 5, 1, 1}},
        {{100000, 0, 5, 1, 1}},
        {{100000, 0, 6, 1, 1}},
    };
    private static final int[][][] HDRSPORT = {
        {{1500, 0, 5, 1, 1}},
        {{1500, 0, 5, 1, 1}},
        {{1500, 0, 5, 1, 1}},
        {{1500, 0, 5, 1, 1}},
        {{1500, 0, 5, 1, 1}},
    };
    private static final int[][][] HDROFF = {
        {{90, 4, 0, 0, 0}, {200, 4, 0, 0, 0}, {400, 6, 0, 0, 0}, {100000, 6, 0, 0, 0}},
        {{90, 4, 0, 0, 0}, {200, 4, 0, 0, 0}, {400, 6, 0, 0, 0}, {100000, 6, 0, 0, 0}},
        {{90, 4, 0, 0, 0}, {200, 4, 0, 0, 0}, {400, 6, 0, 0, 0}, {100000, 6, 0, 0, 0}},
        {{90, 4, 0, 0, 0}, {200, 4, 0, 0, 0}, {400, 6, 0, 0, 0}, {100000, 6, 0, 0, 0}},
        {{90, 5, 0, 0, 0}, {200, 6, 0, 0, 0}, {400, 6, 0, 0, 0}, {100000, 6, 0, 0, 0}},
    };
    private static int[][] table(int sensor, int scene) {
        int[][][] group;
        switch (scene) {
            case 31: group = HDRLITE; break;
            case 20: group = FASTNS; break;
            case 17: case 18: case 25: case 51: group = SUPERNS; break;
            case 15: case 16: case 19: group = TRIPOD; break;
            case 22: group = HDR; break;
            case 23: group = LLHDR; break;
            case 32: group = HDRSPORT; break;
            case 24: group = HDROFF; break;
            default: return DEFAULT;
        }
        int position;
        switch (sensor) {
            case 1: case 2: case 3: position = sensor; break;
            case 11: position = 4; break;
            case 14: position = 5; break;
            default: position = 0; break;
        }
        return group[position < group.length ? position : 0];
    }

    private static int runMode(int scene) {
        switch (scene) {
            case 15: return 0x208000;
            case 16: return 0x402;
            case 17: return 2;
            case 18: return 0x100002;
            case 19: return 0x100402;
            case 20: return 0x1002;
            case 21: return 0x4000;
            case 23: return 16;
            case 24: return 136;
            case 25: case 51: return 0x8000;
            case 31: return 72;
            case 32: return 264;
            default: return 8;
        }
    }

    static Decision select(int sensor, int scene, float analogGain, float digitalGain, int flags,
                           int starVersion, int shortTorchFlashMode, int previousOrder) {
        int iso = (int) (analogGain * digitalGain * 50f);
        int[][] rows = table(sensor, scene);
        int[] row = rows[rows.length - 1];
        for (int[] candidate : rows) {
            if (iso <= candidate[0]) {
                row = candidate;
                break;
            }
        }
        int forward = row[1], ev0 = row[2], order;
        if (scene == 24) {
            if (shortTorchFlashMode != 0) {
                ev0 = forward > 1 ? forward - 1 : forward;
                forward = 0;
                order = previousOrder;
            } else {
                order = 1;
            }
        } else if (scene == 31) {
            forward = forward == 0 ? 4 : forward;
            ev0 = 0;
            order = 0;
        } else if (scene == 32 && (flags & 0x10000) == 0) {
            forward = 5;
            ev0 = 0;
            order = 1;
        } else {
            forward = 0;
            ev0 = scene == 32 ? 5 : ev0 == 0 ? 4 : ev0;
            order = starVersion == 1 ? 2 : scene == 32 ? 1 : 0;
        }
        return new Decision(order, runMode(scene), forward, ev0, row[3], row[4]);
    }
}
