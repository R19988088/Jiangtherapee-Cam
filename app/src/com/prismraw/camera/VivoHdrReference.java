package com.prismraw.camera;

import java.nio.ByteBuffer;

/** PD2547MA default-ROI RAW clarity and ordinary RAW HDR EV0 reference selection. */
final class VivoHdrReference {
    private static final int[] LIGHT = new int[4096];

    static {
        for (int i = 0; i < LIGHT.length; i++)
            LIGHT[i] = (int) Math.round(4095.0 * StrictMath.pow(i / 4095.0, 5.0 / 8.0));
    }

    private VivoHdrReference() {}

    static int greenPhase(String cfa) {
        // The clarity kernel samples even columns. Phase one starts on an even row.
        return cfa.charAt(0) == 'G' ? 1 : 0;
    }

    static int clarity(ByteBuffer raw, boolean packed, int stride, int width, int height, int bits, int phase) {
        if (width < 480 || width > 40320 || height < 360 || height > 30240) return -1;
        int x = (width / 16 + 4) & ~7;
        int y = (height / 16 + 1) & ~1;
        int roiWidth = Math.min(width - width / 8, width - 20 - x);
        int roiHeight = Math.min(height - height / 8, height - 20 - y);
        int shift = Math.max(bits - 10, 0);
        int[] grid = new int[9];
        int detail = 0, light = 0;
        for (int row = y + 1 - (phase & 1); row < y + roiHeight; row += 16) {
            for (int col = x; col < x + roiWidth; col += 16) {
                int next = 0;
                for (int dy = 0; dy <= 16; dy += 8) {
                    int top = (row + dy) * stride;
                    int bottom = top + 4 * stride;
                    for (int dx = 0; dx <= 16; dx += 8) {
                        int lane = col + dx;
                        int sum = sample(raw, packed, top, lane) + sample(raw, packed, top, lane + 4)
                                + sample(raw, packed, bottom, lane) + sample(raw, packed, bottom, lane + 4);
                        grid[next++] = LIGHT[packed ? sum * 4 : Math.min(4095, sum >> shift)];
                    }
                }
                light += (grid[1] + grid[3] + grid[5] + grid[7] + 4) >> 3;
                for (int i = 0; i < 3; i++) {
                    detail += Math.abs(grid[3 * i] - 2 * grid[3 * i + 1] + grid[3 * i + 2]);
                    detail += Math.abs(grid[i] - 2 * grid[i + 3] + grid[i + 6]);
                }
            }
        }
        int mean = light / (((roiWidth + 15) / 16) * ((roiHeight + 15) / 16));
        return mean == 0 ? 0 : detail / mean;
    }

    private static int sample(ByteBuffer raw, boolean packed, int row, int x) {
        if (packed) return raw.get(row + x + x / 4) & 255;
        int offset = row + 2 * x;
        return (raw.get(offset) & 255) | ((raw.get(offset + 1) & 255) << 8);
    }

    static int ordinaryEv0(int[] markers, int[] scores) {
        int selected = -1;
        int best = -1;
        for (int i = 0; i < markers.length; i++) {
            if (markers[i] == 0 && scores[i] > best) {
                best = scores[i];
                selected = i;
            }
        }
        return selected;
    }

}
