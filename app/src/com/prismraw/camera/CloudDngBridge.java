package com.prismraw.camera;
import java.io.IOException;
/** The same lossless JPEG XL CFA decoder used by JCam's local RAW reader. */
final class CloudDngBridge {
    static {System.loadLibrary("jcam_clouddng");}
    static native boolean isJxl(int source)throws IOException;
    static native void unpack(int source,int output)throws IOException;
    static native void validateJpeg(int source)throws IOException;
}
