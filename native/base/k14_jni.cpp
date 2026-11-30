#define K14_JNI
#include "k14_full.cpp"
#include <jni.h>
#include <android/bitmap.h>
#include <android/asset_manager_jni.h>
#include <android/log.h>

namespace {
struct Pixels {
    JNIEnv* env; jobject bitmap; uint8_t* address=nullptr;
    ~Pixels(){if(address)AndroidBitmap_unlockPixels(env,bitmap);}
};
inline std::array<float,3> transform(const double* m,float a,float b,float c) {
    return {float(m[0]*a+m[1]*b+m[2]*c),float(m[3]*a+m[4]*b+m[5]*c),float(m[6]*a+m[7]*b+m[8]*c)};
}
float noiseFloor(k14::Plane p) {
    // Conservative fallback when the HAL did not supply normalized read-noise variance.
    // Estimate from low-gradient 2-pixel same-site differences in the darkest cells.
    std::vector<std::pair<float,float>> samples;
    for(int y=4;y<p.h-4;y+=16)for(int x=4;x<p.w-4;x+=16){
        float a=p(x,y),b=p(x+2,y),c=p(x,y+2),d=p(x+2,y+2);
        samples.emplace_back(a+b+c+d,std::abs(a-b-c+d)*.5f);
    }
    require(samples.size()>8,"insufficient pixels for noise estimation");
    std::sort(samples.begin(),samples.end());
    std::vector<float> differences; for(size_t i=0;i<std::max<size_t>(4,samples.size()/10);i++)differences.push_back(samples[i].second);
    auto mid=differences.begin()+differences.size()/2;std::nth_element(differences.begin(),mid,differences.end());
    return std::clamp(*mid*1.4826f,1.e-6f,.025f);
}
}
extern "C" JNIEXPORT jdoubleArray JNICALL Java_com_prismraw_camera_K14Job_synthesize(
    JNIEnv* e,jobject job,jobject assets,jstring directory,jint w,jint h,jint flip,jintArray phase,jfloat black,
    jdoubleArray color,jdoubleArray display,jobject bitmap,jboolean optimized){
 try {
    const char* path=e->GetStringUTFChars(directory,nullptr);
    if(!path)return nullptr;
    std::string dir(path);e->ReleaseStringUTFChars(directory,path);
    require(w>0 && h>0 && int64_t(w)*h<=32000000,"invalid sensor area");
    require(e->GetArrayLength(color)==9 && e->GetArrayLength(display)==9 && e->GetArrayLength(phase)==4,"invalid color metadata");
    uint32_t cfa[4];double camera[9],srgb[9];
    e->GetIntArrayRegion(phase,0,4,reinterpret_cast<jint*>(cfa));
    e->GetDoubleArrayRegion(color,0,9,camera);e->GetDoubleArrayRegion(display,0,9,srgb);
    std::array<k14::Mapping,14> maps;
    std::array<k14::Plane,14> frames;
    for(int k=0;k<14;k++){
        maps[k].openFile(dir+"/"+std::to_string(k)+".f32",size_t(w)*h*4,false);
        frames[k]={w,h,static_cast<const float*>(maps[k].ptr)};
    }
    if(!(black>0 && std::isfinite(black)))black=noiseFloor(frames[0]);
    AAssetManager* manager=AAssetManager_fromJava(e,assets);require(manager,"missing assets");
    auto readAsset=[&](const char* name){
        auto asset=AAssetManager_open(manager,name,AASSET_MODE_BUFFER);require(asset,"K14 asset missing");
        Bytes data(AAsset_getLength(asset));int count=AAsset_read(asset,data.data(),data.size());AAsset_close(asset);
        require(count==int(data.size()),"incomplete K14 asset");return data;
    };
    auto graph=readAsset(optimized?"fast-k14-320.kn":"fast-k14-320.graph");
    Bytes qualification;if(optimized)qualification=readAsset("fast-k14-check.bin");
    AndroidBitmapInfo info{};require(!AndroidBitmap_getInfo(e,bitmap,&info),"bitmap inaccessible");
    require(flip==0 || flip==3 || flip==5 || flip==6,"unsupported image orientation");
    bool rotate=flip==5 || flip==6;
    require(info.width==uint32_t(2*(rotate?h:w)) && info.height==uint32_t(2*(rotate?w:h)) && info.format==ANDROID_BITMAP_FORMAT_RGBA_8888,"incorrect output bitmap");
    Pixels pixels{e,bitmap};require(!AndroidBitmap_lockPixels(e,bitmap,reinterpret_cast<void**>(&pixels.address)),"could not lock bitmap");
    std::array<uint8_t,65536> encode;
    for(size_t i=0;i<encode.size();i++){float v=float(i)/65535;encode[i]=std::lround(255*(v<=.0031308f?12.92f*v:1.055f*std::pow(v,1.f/2.4f)-.055f));}
    auto sink=[&](const float* src,int stride,int sx,int sy,int x,int y,int nx,int ny){
        for(int j=0;j<ny;j++)for(int i=0;i<nx;i++){
            int q=(sy+j)*stride+sx+i;
            auto p=transform(camera,src[q],src[q+stride*stride],src[q+2*stride*stride]);
            auto rgb=transform(srgb,p[0],p[1],p[2]);int xx=x+i,yy=y+j,u=xx,v=yy;
            if(flip==3){u=2*w-1-xx;v=2*h-1-yy;}else if(flip==6){u=2*h-1-yy;v=xx;}else if(flip==5){u=yy;v=2*w-1-xx;}
            auto dst=pixels.address+size_t(v)*info.stride+4*u;
            for(int c=0;c<3;c++){require(std::isfinite(rgb[c]),"nonfinite synthesis result");dst[c]=encode[std::lround(std::clamp(rgb[c],0.f,1.f)*65535)];}
            dst[3]=255;
        }
    };
    auto step=e->GetMethodID(e->GetObjectClass(job),"step","(II)Z");require(step,"progress callback missing");
    auto progress=[&](int n,int total){require(e->CallBooleanMethod(job,step,n,total) && !e->ExceptionCheck(),"已取消合成");};
    auto t=k14::synthesize(graph,frames,cfa,black,sink,progress,optimized?&qualification:nullptr);
    double stats[]={t.setup,t.registration,t.pack,t.inference,t.output,t.total,double(t.count),black,double(t.halo),double(t.retries),t.maxMotion};
    auto result=e->NewDoubleArray(11);if(result)e->SetDoubleArrayRegion(result,0,11,stats);return result;
 }catch(const std::exception& err){if(!e->ExceptionCheck())e->ThrowNew(e->FindClass("java/io/IOException"),err.what());return nullptr;}
}

