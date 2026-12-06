package com.prismraw.camera;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;

/** Calibrated, same-exposure high and low conversion gain Bayer fusion. */
final class DualGainFusion {
    static final int BLACK = 4096;
    static final int WHITE = 65535;

    static final class Calibration {
        final float[] blackHigh, blackLow, scaleHigh, scaleLow, transitionStart, transitionEnd;
        final int whiteHigh, whiteLow;
        final float radiancePerCode;

        Calibration(float[] blackHigh, float[] blackLow, float[] scaleHigh, float[] scaleLow,
                    float[] transitionStart, float[] transitionEnd, int whiteHigh, int whiteLow) {
            this.blackHigh = phaseValues(blackHigh);
            this.blackLow = phaseValues(blackLow);
            this.scaleHigh = phaseValues(scaleHigh);
            this.scaleLow = phaseValues(scaleLow);
            this.transitionStart = phaseValues(transitionStart);
            this.transitionEnd = phaseValues(transitionEnd);
            this.whiteHigh = whiteHigh;
            this.whiteLow = whiteLow;
            if (whiteHigh < 1 || whiteHigh > 65535 || whiteLow < 1 || whiteLow > 65535)
                throw new IllegalArgumentException("Invalid dual gain white level");
            double low = 0, high = 0;
            for (int phase = 0; phase < 4; phase++) {
                if (blackHigh[phase] < 0 || blackHigh[phase] >= whiteHigh ||
                    blackLow[phase] < 0 || blackLow[phase] >= whiteLow ||
                    scaleHigh[phase] <= 0 || scaleLow[phase] <= 0 ||
                    transitionStart[phase] < blackHigh[phase] || transitionStart[phase] >= transitionEnd[phase] ||
                    transitionEnd[phase] > whiteHigh)
                    throw new IllegalArgumentException("Invalid dual gain phase calibration");
                double highLimit = (whiteHigh - blackHigh[phase]) * (double)scaleHigh[phase];
                double lowLimit = (whiteLow - blackLow[phase]) * (double)scaleLow[phase];
                if (lowLimit <= highLimit) throw new IllegalArgumentException("Low gain does not extend dynamic range");
                low = Math.min(low, -blackHigh[phase] * (double)scaleHigh[phase]);
                low = Math.min(low, -blackLow[phase] * (double)scaleLow[phase]);
                high = Math.max(high, Math.max(highLimit, lowLimit));
            }
            radiancePerCode = Math.nextUp((float)Math.max(-low / BLACK, high / (WHITE - BLACK)));
            if (!(radiancePerCode > 0) || !Float.isFinite(radiancePerCode))
                throw new IllegalArgumentException("Invalid linear output scale");
        }

        private static float[] phaseValues(float[] values) {
            if (values == null || values.length != 4) throw new IllegalArgumentException("Four raster phases required");
            for (float value : values) if (!Float.isFinite(value)) throw new IllegalArgumentException("Non-finite calibration");
            return values.clone();
        }
    }

    private DualGainFusion() {}

    /** Input planes are unpacked, little-endian uint16. The output retains every Bayer sample. */
    static ByteBuffer fuse(ByteBuffer high, int highStride, ByteBuffer low, int lowStride,
                           int width, int height, Calibration calibration) throws IOException {
        if (width < 2 || height < 2 || (width & 1) != 0 || (height & 1) != 0 ||
                (long)width * height > Integer.MAX_VALUE / 2)
            throw new IOException("Invalid paired RAW geometry");
        int rowBytes = width * 2;
        if (highStride < rowBytes || lowStride < rowBytes ||
                (long)(height - 1) * highStride + rowBytes > high.remaining() ||
                (long)(height - 1) * lowStride + rowBytes > low.remaining())
            throw new IOException("Incomplete paired RAW plane");
        ByteBuffer a = high.slice().order(ByteOrder.LITTLE_ENDIAN);
        ByteBuffer b = low.slice().order(ByteOrder.LITTLE_ENDIAN);
        ByteBuffer out = ByteBuffer.allocateDirect(width * height * 2).order(ByteOrder.LITTLE_ENDIAN);
        int[] highCodes = new int[4], lowCodes = new int[4];
        for (int y = 0; y < height; y += 2) {
            for (int x = 0; x < width; x += 2) {
                float t = 0;
                for (int phase = 0; phase < 4; phase++) {
                    int row = y + phase / 2, column = x + phase % 2;
                    int highCode = Short.toUnsignedInt(a.getShort(row * highStride + column * 2));
                    int lowCode = Short.toUnsignedInt(b.getShort(row * lowStride + column * 2));
                    if (highCode > calibration.whiteHigh || lowCode > calibration.whiteLow)
                        throw new IOException("Paired RAW values exceed their calibrated white level");
                    highCodes[phase] = highCode;
                    lowCodes[phase] = lowCode;
                    float position = (highCode - calibration.transitionStart[phase]) /
                            (calibration.transitionEnd[phase] - calibration.transitionStart[phase]);
                    t = Math.max(t, Math.min(1, Math.max(0, position)));
                }
                float weight = t * t * (3 - 2 * t);
                for (int phase = 0; phase < 4; phase++) {
                    float first = (highCodes[phase] - calibration.blackHigh[phase]) * calibration.scaleHigh[phase];
                    float second = (lowCodes[phase] - calibration.blackLow[phase]) * calibration.scaleLow[phase];
                    float radiance = first + weight * (second - first);
                    int code = Math.min(WHITE, Math.max(0, Math.round(radiance / calibration.radiancePerCode + BLACK)));
                    int offset = ((y + phase / 2) * width + x + phase % 2) * 2;
                    out.putShort(offset, (short)code);
                }
            }
        }
        return out;
    }
}
