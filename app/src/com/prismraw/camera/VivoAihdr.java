package com.prismraw.camera;

import android.content.Context;
import android.content.res.AssetManager;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.util.Arrays;

/** Runs the PD2547MA-derived AIHDR processor on a prepared sensor-native Bayer bracket. */
final class VivoAihdr {
    static final int WHITE_LEVEL = 16383;
    private static final String[] ASSETS = {
        "hdr_156210_exact_blur.cl", "libvivo_rawbrpx_align-24dcc8.cl", "mobile.cl",
        "model.cl", "sf.brpx", "mf.brpx"
    };

    private VivoAihdr() {}

    static boolean available(Context context) {
        try (InputStream ignored = context.getAssets().open("vivo-aihdr/sf.brpx")) {
            return new File(context.getApplicationInfo().nativeLibraryDir, "libJCamVivoAihdr.so").isFile();
        } catch (IOException unavailable) {
            return false;
        }
    }

    static VivoHdrTuning loadCalibration(Context context, String sensor) throws IOException {
        if (!sensor.equals("imx09a") && !sensor.equals("imx09e") && !sensor.equals("s5khpe")
                && !sensor.equals("wide_imx06c")) {
            throw new IllegalArgumentException("Unknown PD2547MA calibration sensor");
        }
        String name = "vivo-aihdr/calibration/com.vivo.aec.pd2547_" + sensor + ".bin";
        try (InputStream input = context.getAssets().open(name);
             ByteArrayOutputStream bytes = new ByteArrayOutputStream(2 * 1024 * 1024)) {
            byte[] buffer = new byte[8192];
            int count;
            while ((count = input.read(buffer)) != -1) bytes.write(buffer, 0, count);
            return new VivoHdrTuning(bytes.toByteArray());
        }
    }

    static final class Result {
        final File mosaic;
        final double linearWhite, wallSeconds, modelSeconds;
        final int tiles;
        final double assetSeconds, setupSeconds, rawReadSeconds, registrationSeconds, referenceRgbSeconds;
        final double packingSeconds, stitchingSeconds, exposureAlignmentSeconds, mergeSeconds, outputSeconds;

        private Result(File mosaic, double assetSeconds, double[] metrics) {
            this.mosaic = mosaic;
            this.assetSeconds = assetSeconds;
            linearWhite = metrics[0];
            wallSeconds = metrics[1];
            modelSeconds = metrics[2];
            tiles = (int) metrics[3];
            setupSeconds = metrics[4];
            rawReadSeconds = metrics[5];
            registrationSeconds = metrics[6];
            referenceRgbSeconds = metrics[7];
            packingSeconds = metrics[8];
            stitchingSeconds = metrics[9];
            exposureAlignmentSeconds = metrics[10];
            mergeSeconds = metrics[11];
            outputSeconds = metrics[12];
        }
    }

    /** Sources are little-endian U16, with black subtracted and white mapped to WHITE_LEVEL. */
    static Result merge(Context context, File job, int width, int height, String cfa, File[] sources,
                        int[] counts, float[] exposures, float shotNoise, float readVariance,
                        float[] whiteBalance) throws IOException {
        float[] shot = new float[counts.length], read = new float[counts.length];
        Arrays.fill(shot, shotNoise);
        Arrays.fill(read, readVariance);
        return merge(context, job, width, height, cfa, sources, counts, exposures, shot, read, whiteBalance);
    }

    static Result merge(Context context, File job, int width, int height, String cfa, File[] sources,
                        int[] counts, float[] exposures, float[] shotNoise, float[] readVariance,
                        float[] whiteBalance) throws IOException {
        return merge(context, job, width, height, cfa, sources, counts, exposures, null, shotNoise,
                readVariance, whiteBalance, false);
    }

    static Result merge(Context context, File job, int width, int height, String cfa, File[] sources,
                        int[] counts, float[] exposures, float[] exposureSeconds, float[] shotNoise,
                        float[] readVariance, float[] whiteBalance, boolean superRaw) throws IOException {
        return merge(context, job, width, height, cfa, sources, counts, exposures, exposureSeconds,
                shotNoise, readVariance, whiteBalance, superRaw, 1f);
    }

    static Result merge(Context context, File job, int width, int height, String cfa, File[] sources,
                        int[] counts, float[] exposures, float[] exposureSeconds, float[] shotNoise,
                        float[] readVariance, float[] whiteBalance, boolean superRaw, float referenceGain)
            throws IOException {
        if (whiteBalance == null || whiteBalance.length != 3 || sources == null) {
            throw new IllegalArgumentException("Invalid AIHDR input");
        }
        File output = new File(job, "merged.u16");
        File pending = File.createTempFile("aihdr-", ".u16", job);
        File resources = null;
        String[] selectedAssets = superRaw ? new String[]{"legacy-cubic-table.bin"} : ASSETS;
        try {
            long assetStart = System.nanoTime();
            resources = Files.createTempDirectory(job.toPath(), "aihdr-model-").toFile();
            AssetManager assets = context.getAssets();
            for (String name : selectedAssets) {
                try (InputStream stream = assets.open("vivo-aihdr/" + name)) {
                    Files.copy(stream, new File(resources, name).toPath());
                }
            }
            String[] inputs = new String[sources.length];
            for (int i = 0; i < sources.length; i++) inputs[i] = sources[i].getAbsolutePath();
            System.loadLibrary("JCamVivoAihdr");
            double assetSeconds = (System.nanoTime() - assetStart) * 1e-9;
            double[] metrics = superRaw
                    ? fuseSuperRawWithGain(resources.getAbsolutePath(), pending.getAbsolutePath(), width, height,
                            cfa, shotNoise, readVariance, whiteBalance[0], whiteBalance[1], whiteBalance[2],
                            inputs, counts, exposures, referenceGain)
                    : fuse(resources.getAbsolutePath(), pending.getAbsolutePath(), width, height,
                            cfa, shotNoise, readVariance, whiteBalance[0], whiteBalance[1], whiteBalance[2],
                            inputs, counts, exposures, exposureSeconds);
            if (pending.length() != 2L * width * height) throw new IOException("Incomplete AIHDR output");
            Files.move(pending.toPath(), output.toPath(), StandardCopyOption.ATOMIC_MOVE,
                    StandardCopyOption.REPLACE_EXISTING);
            return new Result(output, assetSeconds, metrics);
        } catch (LinkageError unavailable) {
            throw new IOException("AIHDR GPU runtime unavailable", unavailable);
        } finally {
            pending.delete();
            if (resources != null) {
                for (String name : selectedAssets) new File(resources, name).delete();
                resources.delete();
            }
        }
    }

    private static native double[] fuseSuperRawWithGain(String resources, String output, int width, int height,
            String cfa, float[] shotNoise, float[] readVariance, float red, float green, float blue,
            String[] frames, int[] counts, float[] exposures, float referenceGain) throws IOException;

    private static native double[] fuse(String resources, String output, int width, int height,
            String cfa, float[] shotNoise, float[] readVariance, float red, float green, float blue,
            String[] frames, int[] counts, float[] exposures, float[] exposureSeconds) throws IOException;
}
