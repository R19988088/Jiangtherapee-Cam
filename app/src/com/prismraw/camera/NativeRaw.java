package com.prismraw.camera;
import android.graphics.Bitmap;
final class NativeRaw {
 static final class Cancellation { volatile boolean cancelled; volatile int percent=-1; }
 static {System.loadLibrary("prism");}
 static native void packJxl(int source,int output,java.nio.ByteBuffer plane,int stride,int width,int height) throws java.io.IOException;
 static native void prepareDecode(long handle,android.content.res.AssetManager assets,int method,boolean full,Cancellation token) throws java.io.IOException;
 static native void colorInput(long handle, double[] cameraToProphoto, double[] prophotoToSrgb, java.nio.ByteBuffer output) throws java.io.IOException;
 static native String decodeStats(long handle);
 static native void dropFull(long handle);
 static native long open(int fd) throws java.io.IOException;
 static native String metadata(long handle);
 static native int[] k14Mosaic(long handle,String output) throws java.io.IOException;
 static native String greenAudit(long handle);
 static native String spectralStats();
 static native String spectralTiming();
 static native void linearPreview(long handle,Bitmap bitmap) throws java.io.IOException;
 static native String jsrPreview(int rawFd,int lutFd,int outputFd,int width,int height,int redPhase,double[] matrix,double unit) throws java.io.IOException;
 static native void render(long handle,Bitmap target,double[] matrix,double[] params,int mode,float[] film,double[] srgb,boolean full) throws java.io.IOException;
 static native void close(long handle);
 static void spectral(long handle,android.content.res.AssetManager assets,Bitmap target,double[] cameraToEngine,double[] engineToSrgb,int stock,double exposure,double grain,double halation,boolean scanFilm,boolean full,boolean accelerated,Cancellation cancellation) throws java.io.IOException{
  spectralGraded(handle,assets,target,cameraToEngine,engineToSrgb,stock,exposure,grain,halation,scanFilm,full,accelerated,cancellation,null);
 }
 static native void spectralGraded(long handle,android.content.res.AssetManager assets,Bitmap target,double[] cameraToEngine,double[] engineToSrgb,int stock,double exposure,double grain,double halation,boolean scanFilm,boolean full,boolean accelerated,Cancellation cancellation,double[] curve) throws java.io.IOException;
}
