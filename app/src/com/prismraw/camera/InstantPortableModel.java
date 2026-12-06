package com.prismraw.camera;

import android.content.Context;
import android.util.Log;

import org.tensorflow.lite.Interpreter;

import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;

/** One model, owned by the serialized Instant renderer. */
final class InstantPortableModel implements AutoCloseable {
    private final Context context;
    private final File file;
    private final String[] order;
    private int next;
    private String backend;
    private N7LiteRt accelerator;
    private Interpreter cpu;

    InstantPortableModel(Context context, File file, boolean cpuOnly) {
        this.context = context;
        this.file = file;
        if (cpuOnly) order = new String[]{"cpu"};
        else if (InstantBackend.mediaTek()) order = new String[]{"apu", "gpu", "cpu"};
        else order = new String[]{"gpu", "cpu"};
    }

    String run(ByteBuffer input, ByteBuffer output) throws IOException {
        while (true) {
            if (accelerator == null && cpu == null) open();
            input.rewind();
            output.rewind();
            try {
                if (accelerator != null) accelerator.run(input, output, null);
                else cpu.run(input, output);
                return backend;
            } catch (RuntimeException | LinkageError | OutOfMemoryError error) {
                if (cpu != null) throw error;
                Log.w("JCamInstant", file.getName() + " failed on " + backend, error);
                close();
            }
        }
    }

    private void open() throws IOException {
        while (next < order.length) {
            backend = order[next++];
            if (backend.equals("cpu")) {
                try (FileInputStream source = new FileInputStream(file)) {
                    cpu = new Interpreter(source.getChannel().map(FileChannel.MapMode.READ_ONLY, 0, file.length()),
                            new Interpreter.Options().setUseXNNPACK(true).setNumThreads(4));
                }
                return;
            }
            try {
                accelerator = new N7LiteRt(context, file, backend.equals("apu"));
                return;
            } catch (IOException | RuntimeException | LinkageError | OutOfMemoryError error) {
                Log.w("JCamInstant", file.getName() + " unavailable on " + backend, error);
            }
        }
        throw new IOException("无法初始化一瞬模型 " + file.getName());
    }

    @Override public void close() {
        if (accelerator != null) accelerator.close();
        if (cpu != null) cpu.close();
        accelerator = null;
        cpu = null;
    }
}
