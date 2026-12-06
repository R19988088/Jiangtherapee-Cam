package com.prismraw.camera;

import android.content.Context;
import android.content.res.AssetFileDescriptor;
import android.os.ParcelFileDescriptor;
import java.io.File;
import java.io.IOException;
import java.nio.ByteBuffer;

final class N7LiteRt implements AutoCloseable {
    private final long model;

    N7LiteRt(Context context, String name, boolean npu) throws IOException {
        System.loadLibrary("JCamN7LiteRt");
        String assetName = "prior".equals(name) ? "prior-compatible" : name;
        try (AssetFileDescriptor asset = context.getAssets().openFd("n7v5/" + assetName + ".tflite")) {
            model = open(asset.getParcelFileDescriptor().getFd(), asset.getStartOffset(), asset.getLength(),
                    context.getApplicationInfo().nativeLibraryDir, npu);
        }
    }

    N7LiteRt(Context context, File file, boolean npu) throws IOException {
        System.loadLibrary("JCamN7LiteRt");
        try (ParcelFileDescriptor asset = ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY)) {
            model = open(asset.getFd(), 0, file.length(), context.getApplicationInfo().nativeLibraryDir, npu);
        }
    }

    void run(ByteBuffer first, ByteBuffer second, ByteBuffer third) {
        run(model, first, second, third);
    }

    @Override public void close() { close(model); }

    private static native long open(int fd, long offset, long size, String libraryDir, boolean npu);
    private static native void run(long model, ByteBuffer first, ByteBuffer second, ByteBuffer third);
    private static native void close(long model);
}
