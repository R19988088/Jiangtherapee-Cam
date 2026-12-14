package com.prismraw.camera;

import android.content.Context;
import android.content.res.AssetFileDescriptor;
import android.os.Build;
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
import java.util.Locale;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;

final class N7Htp {
    private static final String TAG = "JCamN7";
    private enum Backend {
        HTP("Qualcomm HTP"), NPU("MediaTek NeuroPilot APU"), GPU("LiteRT GPU"), CPU("XNNPACK CPU");
        final String label;
        Backend(String label) { this.label = label; }
    }

    // Keep accelerator creation, invocation and teardown on the same thread, including EGL-backed GPU devices.
    private static final ExecutorService inference = Executors.newSingleThreadExecutor(
            action -> new Thread(action, "n7-inference"));
    private static volatile N7Htp active;
    private static final AtomicBoolean warming = new AtomicBoolean();

    private final Context context;
    private volatile Session prior;
    private volatile Session frame;
    private volatile Fallback fallback;

    static void prewarm(Context context, Consumer<Fallback> onFallback) {
        N7Htp cached = active;
        if (cached != null) {
            cached.reportFallback(onFallback);
            return;
        }
        if (!warming.compareAndSet(false, true)) return;
        Context app = context.getApplicationContext();
        inference.execute(() -> {
            long started = SystemClock.elapsedRealtime();
            try {
                N7Htp session = get(app);
                session.reportFallback(onFallback);
                Log.i(TAG, "N7 preview warmup ready in "
                    + (SystemClock.elapsedRealtime() - started) + " ms: " + session.backend());
            } catch (Exception | LinkageError | OutOfMemoryError failure) {
                Log.w(TAG, "N7 preview warmup could not prepare inference", failure);
            } finally {
                warming.set(false);
            }
        });
    }

    private static N7Htp get(Context context) throws Exception {
        if (active != null) return active;
        N7Htp engine = new N7Htp(context.getApplicationContext());
        engine.prior = engine.open("prior", 0, new StringBuilder(), "重建网络");
        try {
            engine.frame = engine.open("frame", 0, new StringBuilder(), "FrameCheck");
        } catch (Exception | LinkageError | OutOfMemoryError error) {
            engine.prior.close();
            throw error;
        }
        active = engine;
        return engine;
    }

    private final Backend[] backends;

    private N7Htp(Context context) {
        this.context = context;
        String soc = Build.VERSION.SDK_INT >= 31 ? Build.SOC_MANUFACTURER + " " + Build.SOC_MODEL : "";
        String platform = (Build.HARDWARE + " " + Build.BOARD + " " + soc).toLowerCase(Locale.ROOT);
        // The SoC only sets probe order. A device can continue on another backend after failure.
        Backend[] order;
        if (platform.contains("mediatek") || platform.matches(".*\\bmt[0-9].*")) {
            order = new Backend[]{Backend.NPU, Backend.GPU, Backend.HTP, Backend.CPU};
        } else if (platform.contains("qcom") || platform.contains("qualcomm") || platform.contains("qti")) {
            order = new Backend[]{Backend.HTP, Backend.GPU, Backend.NPU, Backend.CPU};
        } else {
            order = new Backend[]{Backend.GPU, Backend.NPU, Backend.HTP, Backend.CPU};
        }
        backends = reorder(order, context.getSharedPreferences("preferences", 0).getString("n7Backend", "auto"));
    }

    private static Backend[] reorder(Backend[] order, String forced) {
        Backend first = null;
        if ("htp".equals(forced)) first = Backend.HTP;
        else if ("gpu".equals(forced)) first = Backend.GPU;
        else if ("cpu".equals(forced)) first = Backend.CPU;
        if (first == null) return order;
        Backend[] result = new Backend[order.length];
        result[0] = first;
        int at = 1;
        for (Backend backend : order) if (backend != first) result[at++] = backend;
        return result;
    }

    static Job openJob(Context context, Consumer<Fallback> onFallback) throws Exception {
        N7Htp engine = onInference(() -> get(context));
        engine.reportFallback(onFallback);
        return new Job(engine, onFallback);
    }

    private static <T> T onInference(Callable<T> action) throws Exception {
        Future<T> future = inference.submit(action);
        boolean interrupted = false;
        try {
            while (true) {
                try {
                    return future.get();
                } catch (InterruptedException error) {
                    // JNI owns the direct buffers until this call returns.
                    interrupted = true;
                } catch (ExecutionException error) {
                    Throwable cause = error.getCause();
                    if (cause instanceof Error) throw (Error) cause;
                    if (cause instanceof Exception) throw (Exception) cause;
                    throw new IllegalStateException(cause);
                }
            }
        } finally {
            if (interrupted) Thread.currentThread().interrupt();
        }
    }

    private void reportFallback(Consumer<Fallback> listener) {
        Fallback event = fallback;
        if (event != null) listener.accept(event);
    }

    static final class Fallback {
        final String reason;

        Fallback(String reason) { this.reason = reason; }
    }

    // The native runner calls these two methods on the job that owns the fallback listener.
    static final class Job {
        private final N7Htp engine;
        private final Consumer<Fallback> onFallback;

        Job(N7Htp engine, Consumer<Fallback> onFallback) {
            this.engine = engine;
            this.onFallback = onFallback;
        }

        void prior(ByteBuffer stats, ByteBuffer aux, ByteBuffer result) throws Exception {
            engine.run(true, new Object[]{stats, aux}, Collections.singletonMap(0, result), onFallback);
        }

        void frame(ByteBuffer inputs, ByteBuffer trust, ByteBuffer shift) throws Exception {
            Map<Integer, Object> outputs = new HashMap<>();
            outputs.put(0, trust);
            outputs.put(1, shift);
            engine.run(false, new Object[]{inputs}, outputs, onFallback);
        }

        String backend() { return engine.backend(); }
    }

    private Session open(String name, int start, StringBuilder reasons, String stage) throws Exception {
        for (int index = start; index < backends.length; index++) {
            Backend backend = backends[index];
            try {
                Session session = new Session(context, name, backend, index);
                if (backend == Backend.CPU) {
                    String reason = stage + " 切换到 CPU\n" + reasons;
                    if (fallback != null) reason = fallback.reason + "\n\n" + reason;
                    fallback = new Fallback(reason);
                }
                Log.i(TAG, name + " selected " + backend.label);
                return session;
            } catch (Exception | LinkageError | OutOfMemoryError error) {
                if (backend == Backend.CPU) throw error;
                appendFailure(reasons, backend, "初始化", error);
            }
        }
        throw new IllegalStateException("No inference backend");
    }

    private static void appendFailure(StringBuilder reasons, Backend backend, String stage, Throwable error) {
        Log.w(TAG, backend.label + " failed during " + stage, error);
        String detail = error.getMessage();
        if (detail == null || detail.trim().isEmpty()) detail = error.getClass().getSimpleName();
        if (reasons.length() > 0) reasons.append('\n');
        reasons.append(backend.label).append(' ').append(stage).append(" · ")
                .append(detail, 0, Math.min(detail.length(), 350));
    }

    private void run(boolean isPrior, Object[] inputs, Map<Integer, Object> outputs,
                     Consumer<Fallback> onFallback) throws Exception {
        onInference(() -> {
            if (active != this) throw new IllegalStateException("The N7 inference session has closed");
            Session session = isPrior ? prior : frame;
            StringBuilder reasons = new StringBuilder();
            while (true) {
                try {
                    session.run(inputs, outputs);
                    return null;
                } catch (RuntimeException | LinkageError | OutOfMemoryError error) {
                    if (session.backend == Backend.CPU) throw error;
                    appendFailure(reasons, session.backend, "推理", error);
                    session.close();
                    try {
                        session = open(isPrior ? "prior" : "frame", session.index + 1, reasons,
                                isPrior ? "重建网络" : "FrameCheck");
                    } catch (Exception | LinkageError | OutOfMemoryError unavailable) {
                        active = null;
                        (isPrior ? frame : prior).close();
                        throw unavailable;
                    }
                    if (isPrior) prior = session;
                    else frame = session;
                    reportFallback(onFallback);
                }
            }
        });
    }

    private String backend() {
        Session p = prior, f = frame;
        if (p.backend == f.backend) return p.backend.label;
        return "Prior " + p.backend.label + " / FrameCheck " + f.backend.label;
    }

    private static final class Session {
        private final Backend backend;
        private final int index;
        private final QnnDelegate delegate;
        private final Interpreter interpreter;
        private final N7LiteRt accelerator;

        Session(Context context, String name, Backend backend, int index) throws Exception {
            this.backend = backend;
            this.index = index;
            if (backend == Backend.NPU || backend == Backend.GPU) {
                accelerator = new N7LiteRt(context, name, backend == Backend.NPU);
                delegate = null;
                interpreter = null;
                return;
            }
            accelerator = null;
            MappedByteBuffer model;
            try (AssetFileDescriptor asset = context.getAssets().openFd("n7v5/" + name + ".tflite");
                 FileInputStream file = new FileInputStream(asset.getFileDescriptor())) {
                model = file.getChannel().map(FileChannel.MapMode.READ_ONLY, asset.getStartOffset(), asset.getLength());
            }
            if (backend == Backend.CPU) {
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
            } catch (RuntimeException | LinkageError | OutOfMemoryError error) {
                delegate.close();
                throw error;
            }
        }

        void run(Object[] inputs, Map<Integer, Object> outputs) {
            if (accelerator != null) {
                if (inputs.length == 1) {
                    accelerator.run((ByteBuffer) inputs[0], (ByteBuffer) outputs.get(0), (ByteBuffer) outputs.get(1));
                } else {
                    accelerator.run((ByteBuffer) inputs[0], (ByteBuffer) inputs[1], (ByteBuffer) outputs.get(0));
                }
                return;
            }
            for (Object input : inputs) ((ByteBuffer) input).rewind();
            for (Object output : outputs.values()) ((ByteBuffer) output).rewind();
            interpreter.runForMultipleInputsOutputs(inputs, outputs);
        }

        void close() {
            if (accelerator != null) accelerator.close();
            if (interpreter != null) interpreter.close();
            if (delegate != null) delegate.close();
        }
    }
}
