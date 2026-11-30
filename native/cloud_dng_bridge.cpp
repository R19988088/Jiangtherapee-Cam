#include <jni.h>
#include <fcntl.h>
#include <unistd.h>
#include <cerrno>
#include <stdexcept>
#include <string>
#include "jxl_dng.hpp"

extern "C" JNIEXPORT jboolean JNICALL Java_com_prismraw_camera_CloudDngBridge_isJxl(JNIEnv* env,jclass,jint fd){
    try{return jxldng::compressed(fd)?JNI_TRUE:JNI_FALSE;}
    catch(const std::exception& e){env->ThrowNew(env->FindClass("java/io/IOException"),e.what());return JNI_FALSE;}
}
extern "C" JNIEXPORT void JNICALL Java_com_prismraw_camera_CloudDngBridge_unpack(JNIEnv* env,jclass,jint source,jint output){
    try{
        auto bytes=jxldng::unpack(source);jxldng::check(ftruncate(output,0)==0&&lseek(output,0,SEEK_SET)==0,"Cannot initialize DNG transport copy");
        size_t at=0;while(at<bytes.size()){ssize_t n=write(output,bytes.data()+at,bytes.size()-at);if(n<0&&errno==EINTR)continue;jxldng::check(n>0,"Cannot write DNG transport copy");at+=n;}
        jxldng::check(fsync(output)==0,"Cannot sync DNG transport copy");
    }catch(const std::exception& e){env->ThrowNew(env->FindClass("java/io/IOException"),e.what());}
}
// Parse every JPEG scan/MCU with the existing libjxl JPEG reconstruction reader.
// No JXL encoding or pixel transformation is performed. Android's decoder alone
// silently fills missing MCUs when a truncated file contains an early EOI marker.
extern "C" JNIEXPORT void JNICALL Java_com_prismraw_camera_CloudDngBridge_validateJpeg(JNIEnv* env,jclass,jint source){
    try{
        auto bytes=jxldng::readFile(source);
        std::unique_ptr<JxlEncoder,decltype(&JxlEncoderDestroy)> enc(JxlEncoderCreate(nullptr),JxlEncoderDestroy);
        jxldng::check(bool(enc),"Cannot allocate JPEG validator");
        auto* frame=JxlEncoderFrameSettingsCreate(enc.get(),nullptr);
        jxldng::check(frame&&JxlEncoderAddJPEGFrame(frame,bytes.data(),bytes.size())==JXL_ENC_SUCCESS,"Incomplete or unsupported cloud JPEG data");
    }catch(const std::exception& e){env->ThrowNew(env->FindClass("java/io/IOException"),e.what());}
}
