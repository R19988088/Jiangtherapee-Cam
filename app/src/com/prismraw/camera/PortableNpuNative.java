package com.prismraw.camera;
import java.nio.ByteBuffer;
import android.graphics.Bitmap;
public final class PortableNpuNative {
 static {System.loadLibrary("PortableNpuBridge");}
 public static native String identity();
 public static native long beginNv12(byte[]input,ByteBuffer styleInput);
 public static native long beginBitmap(Bitmap input,ByteBuffer styleInput);
 public static native void mask(long job,ByteBuffer probabilities,ByteBuffer styleInput);
 public static native void style(long job,ByteBuffer styleOutput);
 public static native void tileInput(long job,int tile,ByteBuffer input);
 public static native void tileOutput(long job,int tile,ByteBuffer output);
 public static native void finishBitmap(long job,Bitmap output);
 public static native String stats(long job);
 public static native void save(long job,String prefix);
 public static native void release(long job);
}