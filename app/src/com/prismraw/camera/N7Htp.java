package com.prismraw.camera;

import android.content.Context;
import android.content.res.AssetFileDescriptor;
import android.os.SystemClock;
import android.util.Log;

import com.qualcomm.qti.QnnDelegate;
import org.tensorflow.lite.Interpreter;

import java.io.File;
import java.io.FileInputStream;
import java.nio.ByteBuffer;
import java.nio.MappedByteBuffer;
import java.nio.channels.FileChannel;
import java.security.MessageDigest;
import java.util.Collections;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;

final class N7Htp {
    private static final String TAG = "JCamN7";
    private static volatile N7Htp active;
    private static final AtomicBoolean warming = new AtomicBoolean();

    private final Context context;
    private Session prior;
    private Session frame;

    static void prewarm(Context context) {
        if (active != null || !warming.compareAndSet(false, true)) return;
        Context app = context.getApplicationContext();
        new Thread(() -> {
            long started = SystemClock.elapsedRealtime();
            try {
                N7Htp session = get(app);
                Log.i(TAG, "N7 preview warmup ready in "
                    + (SystemClock.elapsedRealtime() - started) + " ms: " + session.backend());
            } catch (Exception | LinkageError | OutOfMemoryError failure) {
                Log.w(TAG, "N7 preview warmup could not prepare inference", failure);
            } finally {
                warming.set(false);
            }
        }, "n7-preview-warmup").start();
    }

    static synchronized N7Htp get(Context context) throws Exception {
        if (active != null) return active;
        Session prior = null;
        Session frame = null;
        try {
            prior = new Session(context, "prior", true);
            frame = new Session(context, "frame", true);
            active = new N7Htp(context, prior, frame);
            return active;
        } catch (Exception | LinkageError failure) {
            if (prior != null) prior.close();
            if (frame != null) frame.close();
            Log.w(TAG, "HTP load failed, using optimized CPU inference", failure);
            N7Htp fallback = new N7Htp(context, null, null);
            fallback.useCpu();
            active = fallback;
            return active;
        }
    }

    private N7Htp(Context context, Session prior, Session frame) {
        this.context = context.getApplicationContext();
        this.prior = prior;
        this.frame = frame;
    }

    void prior(ByteBuffer stats, ByteBuffer aux, ByteBuffer result) throws Exception {
        run(true, new Object[]{stats, aux}, Collections.singletonMap(0, result));
    }

    void frame(ByteBuffer inputs, ByteBuffer trust, ByteBuffer shift) throws Exception {
        Map<Integer, Object> outputs = new HashMap<>();
        outputs.put(0, trust);
        outputs.put(1, shift);
        run(false, new Object[]{inputs}, outputs);
    }

    private void useCpu() throws Exception {
        Session cpuPrior = new Session(context, "prior", false);
        try {
            frame = new Session(context, "frame", false);
            prior = cpuPrior;
        } catch (Exception | LinkageError failure) {
            cpuPrior.close();
            throw failure;
        }
    }

    private void run(boolean isPrior, Object[] inputs, Map<Integer, Object> outputs) throws Exception {
        Session session = isPrior ? prior : frame;
        try {
            session.run(inputs, outputs);
        } catch (RuntimeException | LinkageError failure) {
            if (session.delegate == null) throw failure;
            Log.w(TAG, "HTP invocation failed, retrying with XNNPACK", failure);
            synchronized (N7Htp.class) {
                active = null;
                prior.close();
                frame.close();
                useCpu();
                active = this;
            }
            (isPrior ? prior : frame).run(inputs, outputs);
        }
    }

    String backend() { return prior.delegate == null ? "XNNPACK CPU" : "Qualcomm HTP requested"; }

    private static final class Session {
        private final QnnDelegate delegate;
        private final Interpreter interpreter;
        Session(Context context, String name, boolean htp) throws Exception {
            MappedByteBuffer model;
            try (AssetFileDescriptor asset = context.getAssets().openFd("n7v5/" + name + ".tflite");
                 FileInputStream file = new FileInputStream(asset.getFileDescriptor())) {
                model = file.getChannel().map(FileChannel.MapMode.READ_ONLY, asset.getStartOffset(), asset.getLength());
            }
            if (!htp) {
                delegate = null;
                interpreter = new Interpreter(model, new Interpreter.Options().setNumThreads(5).setUseXNNPACK(true));
                return;
            }
            QnnDelegate.Options options = new QnnDelegate.Options();
            File libs = new File(context.getApplicationInfo().nativeLibraryDir);
            options.setBackendType(QnnDelegate.Options.BackendType.HTP_BACKEND);
            options.setLibraryPath(new File(libs, "libQnnHtp.so").toString());
            options.setSkelLibraryDir(libs.toString());
            options.setHtpPrecision(QnnDelegate.Options.HtpPrecision.HTP_PRECISION_FP16);
            options.setHtpPerformanceMode(QnnDelegate.Options.HtpPerformanceMode.HTP_PERFORMANCE_BURST);
            options.setHtpUseConvHmx(QnnDelegate.Options.HtpUseConvHmx.HTP_CONV_HMX_ON);
            options.setLogLevel(QnnDelegate.Options.LogLevel.LOG_LEVEL_ERROR);
            File cache = new File(context.getCodeCacheDir(), "n7v5-htp");
            if (cache.isDirectory() || cache.mkdirs()) {
                MessageDigest digest = MessageDigest.getInstance("SHA-256");
                digest.update(((ByteBuffer) model).duplicate());
                StringBuilder token = new StringBuilder("n7-" + name + "-");
                for (byte b : digest.digest()) {
                    token.append(Character.forDigit((b >> 4) & 15, 16));
                    token.append(Character.forDigit(b & 15, 16));
                }
                options.setCacheDir(cache.getPath());
                options.setModelToken(token.toString());
            }
            delegate = new QnnDelegate(options);
            try {
                interpreter = new Interpreter(model, new Interpreter.Options().setUseXNNPACK(false).addDelegate(delegate));
            } catch (RuntimeException | LinkageError error) {
                delegate.close();
                throw error;
            }
        }

        void run(Object[] inputs, Map<Integer, Object> outputs) {
            for (Object input : inputs) ((ByteBuffer) input).rewind();
            for (Object output : outputs.values()) ((ByteBuffer) output).rewind();
            interpreter.runForMultipleInputsOutputs(inputs, outputs);
        }

        void close() {
            interpreter.close();
            if (delegate != null) delegate.close();
        }
    }
}
