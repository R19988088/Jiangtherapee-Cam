#include <jni.h>
#include <android/bitmap.h>
#include <sys/prctl.h>
#include <unistd.h>
#include <dlfcn.h>
#include <cstdio>
#include <cstdint>
#include <cstring>
#include <cstdlib>
#include <vector>
#include <string>
#include <memory>
#include <stdexcept>
#include <chrono>
#include "portable_resize_cpu.hpp"
#include "sha256_portable.hpp"
using Err=uint64_t;using Clock=std::chrono::steady_clock;
template<class T>static T at(const void*p,size_t off){T x;memcpy(&x,(const char*)p+off,sizeof x);return x;}
template<class T>static void put(void*p,size_t off,T x){memcpy((char*)p+off,&x,sizeof x);}
static void require(bool v,const char*s){if(!v)throw std::runtime_error(s);}
static double sec(Clock::time_point t){return std::chrono::duration<double>(Clock::now()-t).count();}
static std::string string(JNIEnv*e,jstring s){const char*p=e->GetStringUTFChars(s,nullptr);require(p,"string allocation");std::string r=p;e->ReleaseStringUTFChars(s,p);return r;}
static void error(JNIEnv*e,const std::exception&x){e->ThrowNew(e->FindClass("java/io/IOException"),x.what());}
static std::vector<uint8_t>file(const std::string&p){FILE*f=fopen(p.c_str(),"rb");require(f,"model file missing");fseek(f,0,SEEK_END);auto n=ftell(f);require(n>0&&n<160000000,"model size");rewind(f);std::vector<uint8_t>v(n);bool ok=fread(v.data(),1,n,f)==size_t(n);fclose(f);require(ok,"model read");return v;}
struct Job{std::vector<uint8_t>original,image,style;double segmentationSeconds=0,prepareSeconds=0;unsigned tiles=0,maskNonzero=0;};

static Job*begin(std::vector<uint8_t>rgb,float*segmentInput){
 auto start=Clock::now();auto j=std::make_unique<Job>();j->original=std::move(rgb);
 // Exact block area for fixed4096x3072 ->256x256, RGB0..1.
 for(unsigned y=0;y<256;y++)for(unsigned x=0;x<256;x++)for(unsigned c=0;c<3;c++){
  unsigned sum=0;for(unsigned dy=0;dy<12;dy++)for(unsigned dx=0;dx<16;dx++)sum+=j->original[((size_t(y*12+dy)*4096+x*16+dx)*3)+c];segmentInput[(y*256+x)*3+c]=float(sum)/(192.f*255.f);
 }j->image.resize(4096*3072*3);j->prepareSeconds=sec(start);return j.release();
}
static void mask(Job*j,const float*probability,float*packed){
 auto start=Clock::now();std::vector<uint8_t>mask768(768*768);
 for(int y=0;y<768;y++)for(int x=0;x<768;x++){
  float sy=(y+.5f)/3.f-.5f,sx=(x+.5f)/3.f-.5f;int yy=int(floorf(sy)),xx=int(floorf(sx));float fy=sy-yy,fx=sx-xx;int y0=std::max(0,std::min(255,yy)),y1=std::max(0,std::min(255,yy+1)),x0=std::max(0,std::min(255,xx)),x1=std::max(0,std::min(255,xx+1));float a=probability[y0*256+x0]*(1-fx)+probability[y0*256+x1]*fx,b=probability[y1*256+x0]*(1-fx)+probability[y1*256+x1]*fx,v=a*(1-fy)+b*fy;require(std::isfinite(v),"nonfinite person probability");mask768[y*768+x]=leicaimg::clip(int(nearbyintf(v*255.f)));
 }
 j->maskNonzero=0;for(auto x:mask768)j->maskNonzero+=x!=0;auto raw=leicaimg::style_input(j->original,mask768);std::fill(packed,packed+280*216*64,0.f);
 for(unsigned y=0;y<216;y++)for(unsigned x=0;x<280;x++){
  float*p=packed+(y*280+x)*64;for(unsigned c=0;c<3;c++)for(unsigned dy=0;dy<4;dy++)for(unsigned dx=0;dx<4;dx++)p[c*16+dy*4+dx]=(float(raw[((y*4+dy)*1120+x*4+dx)*4+c])-128.f)/127.5f;
  unsigned sum=0;for(unsigned dy=0;dy<4;dy++)for(unsigned dx=0;dx<4;dx++)sum+=raw[((y*4+dy)*1120+x*4+dx)*4+3];p[48]=(float(sum)/16.f-128.f)/127.5f;
 }j->prepareSeconds+=sec(start);
}
static float*buffer(JNIEnv*e,jobject b,size_t count){require(e->GetDirectBufferCapacity(b)==jlong(count*sizeof(float)),"direct buffer capacity");auto p=(float*)e->GetDirectBufferAddress(b);require(p,"direct buffer address");return p;}
static std::string hex(const std::vector<uint8_t>&v){uint8_t d[32];leicasha::sha256(v.data(),v.size(),d);std::string s;char b[3];for(auto x:d){snprintf(b,3,"%02x",x);s+=b;}return s;}
extern "C" JNIEXPORT jstring JNICALL Java_com_prismraw_camera_PortableNpuNative_identity(JNIEnv*e,jclass){std::string s="JCAM_NATIVE_ID uid="+std::to_string(getuid())+" euid="+std::to_string(geteuid())+"\n";FILE*f=fopen("/proc/self/attr/current","r");char line[512];if(f){if(fgets(line,sizeof(line),f))s+="JCAM_SELINUX "+std::string(line)+"\n";fclose(f);}f=fopen("/proc/self/status","r");if(f){while(fgets(line,sizeof(line),f))if(!strncmp(line,"CapEff:",7))s+="JCAM_"+std::string(line);fclose(f);}s+="JCAM_NO_NEW_PRIVS "+std::to_string(prctl(PR_GET_NO_NEW_PRIVS,0,0,0,0))+"\n";return e->NewStringUTF(s.c_str());}
extern "C" JNIEXPORT jlong JNICALL Java_com_prismraw_camera_PortableNpuNative_beginNv12(JNIEnv*e,jclass,jbyteArray nv,jobject out){try{require(e->GetArrayLength(nv)==4096*3072*3/2,"NV12 shape");std::vector<uint8_t>v(4096*3072*3/2);e->GetByteArrayRegion(nv,0,v.size(),(jbyte*)v.data());return(jlong)begin(leicaimg::decode(v,4096,3072),buffer(e,out,256*256*3));}catch(std::exception&x){error(e,x);return 0;}}
extern "C" JNIEXPORT jlong JNICALL Java_com_prismraw_camera_PortableNpuNative_beginBitmap(JNIEnv*e,jclass,jobject bitmap,jobject out){try{AndroidBitmapInfo info{};require(!AndroidBitmap_getInfo(e,bitmap,&info)&&info.width==4096&&info.height==3072&&info.format==ANDROID_BITMAP_FORMAT_RGBA_8888,"bitmap input shape");void*p=nullptr;require(!AndroidBitmap_lockPixels(e,bitmap,&p),"bitmap lock");std::vector<uint8_t>rgb(4096*3072*3);for(unsigned y=0;y<3072;y++)for(unsigned x=0;x<4096;x++)memcpy(rgb.data()+(size_t(y)*4096+x)*3,(uint8_t*)p+y*info.stride+x*4,3);AndroidBitmap_unlockPixels(e,bitmap);return(jlong)begin(std::move(rgb),buffer(e,out,256*256*3));}catch(std::exception&x){error(e,x);return 0;}}
extern "C" JNIEXPORT void JNICALL Java_com_prismraw_camera_PortableNpuNative_style(JNIEnv*e,jclass,jlong h,jobject b){try{auto j=(Job*)h;float*p=buffer(e,b,1120*864*3);j->style.resize(1120*864*3);for(size_t i=0;i<j->style.size();i++){require(std::isfinite(p[i]),"nonfinite style output");j->style[i]=leicaimg::clip(int(nearbyintf(p[i]*127.5f+128.f)));}}catch(std::exception&x){error(e,x);}}
extern "C" JNIEXPORT void JNICALL Java_com_prismraw_camera_PortableNpuNative_tileInput(JNIEnv*e,jclass,jlong h,jint tile,jobject b){try{auto j=(Job*)h;require(tile>=0&&tile<48&&unsigned(tile)==j->tiles&&j->style.size()==1120*864*3,"tile order");float*p=buffer(e,b,544*544*8);std::vector<uint8_t>input(544*544*6);leicaimg::colorfix_input(input,j->original,j->style,tile);for(unsigned i=0;i<544*544;i++){for(unsigned c=0;c<6;c++)p[i*8+c]=(float(input[i*6+c])-128.f)/127.5f;p[i*8+6]=p[i*8+7]=0.f;}}catch(std::exception&x){error(e,x);}}
extern "C" JNIEXPORT void JNICALL Java_com_prismraw_camera_PortableNpuNative_tileOutput(JNIEnv*e,jclass,jlong h,jint tile,jobject b){try{auto j=(Job*)h;require(tile>=0&&tile<48&&unsigned(tile)==j->tiles,"output tile order");float*p=buffer(e,b,544*544*3);std::vector<uint8_t>out(544*544*3);for(size_t i=0;i<out.size();i++){require(std::isfinite(p[i]),"nonfinite colorfix output");out[i]=leicaimg::clip(int(nearbyintf(p[i]*127.5f+128.f)));}leicaimg::colorfix_stitch(j->image,out,tile);j->tiles++;}catch(std::exception&x){error(e,x);}}
extern "C" JNIEXPORT void JNICALL Java_com_prismraw_camera_PortableNpuNative_finishBitmap(JNIEnv*e,jclass,jlong h,jobject bitmap){try{auto j=(Job*)h;require(j->tiles==48,"all Colorfix tiles required");AndroidBitmapInfo info{};require(!AndroidBitmap_getInfo(e,bitmap,&info)&&info.width==4096&&info.height==3072&&info.format==ANDROID_BITMAP_FORMAT_RGBA_8888,"bitmap output shape");void*p=nullptr;require(!AndroidBitmap_lockPixels(e,bitmap,&p),"output bitmap lock");for(unsigned y=0;y<3072;y++)for(unsigned x=0;x<4096;x++){auto d=(uint8_t*)p+y*info.stride+x*4;memcpy(d,j->image.data()+(size_t(y)*4096+x)*3,3);d[3]=255;}AndroidBitmap_unlockPixels(e,bitmap);}catch(std::exception&x){error(e,x);}}
extern "C" JNIEXPORT jstring JNICALL Java_com_prismraw_camera_PortableNpuNative_stats(JNIEnv*e,jclass,jlong h){try{auto j=(Job*)h;char s[512];snprintf(s,sizeof(s),"{\"segmentationSeconds\":%.9f,\"preparationSeconds\":%.9f,\"tiles\":%u,\"maskNonzero\":%u,\"uid\":%u,\"euid\":%u,\"nativeRgbSha256\":\"%s\"}",j->segmentationSeconds,j->prepareSeconds,j->tiles,j->maskNonzero,getuid(),geteuid(),hex(j->image).c_str());return e->NewStringUTF(s);}catch(std::exception&x){error(e,x);return nullptr;}}
extern "C" JNIEXPORT void JNICALL Java_com_prismraw_camera_PortableNpuNative_save(JNIEnv*e,jclass,jlong h,jstring prefix){try{auto j=(Job*)h;require(j->tiles==48,"full photo before save");auto p=string(e,prefix);require(leicaimg::write((p+".rgb").c_str(),j->image),"RGB save");require(leicaimg::write((p+".nv12").c_str(),leicaimg::encode(j->image,4096,3072)),"NV12 save");}catch(std::exception&x){error(e,x);}}
extern "C" JNIEXPORT void JNICALL Java_com_prismraw_camera_PortableNpuNative_release(JNIEnv*,jclass,jlong h){delete(Job*)h;}

extern "C" JNIEXPORT void JNICALL Java_com_prismraw_camera_PortableNpuNative_mask(JNIEnv*e,jclass,jlong h,jobject probability,jobject out){try{mask((Job*)h,buffer(e,probability,256*256),buffer(e,out,280*216*64));}catch(std::exception&x){error(e,x);}}
extern "C" JNIEXPORT jint JNICALL JNI_OnLoad(JavaVM*,void*){if(getuid()==0||geteuid()==0||prctl(PR_SET_NO_NEW_PRIVS,1,0,0,0))return JNI_ERR;return JNI_VERSION_1_6;}
