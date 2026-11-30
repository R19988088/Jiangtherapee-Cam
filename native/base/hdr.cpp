#include <android/asset_manager_jni.h>
#include <android/bitmap.h>
#include <jni.h>
#include <onnxruntime_cxx_api.h>
#ifdef HDR_NNAPI_TEST
#include <nnapi_provider_factory.h>
#endif
#ifndef HDR_MAP_TEST
#include <opencv2/video/tracking.hpp>
#endif
#include <algorithm>
#include <array>
#include <chrono>
#include <cmath>
#include <cstdio>
#include <cstring>
#include <fstream>
#include <memory>
#include <stdexcept>
#include <string>
#include <vector>

namespace {
constexpr int GW=512, GH=384, GS=GW*GH;
using Pixel=std::array<float,4>;
using RGB=std::array<float,3>;
using Clock=std::chrono::steady_clock;
double seconds(Clock::time_point t){return std::chrono::duration<double>(Clock::now()-t).count();}
void check(bool valid,const char* reason){if(!valid)throw std::runtime_error(reason);}
RGB transform(const double* m,const RGB& v){
    RGB o{};for(int c=0;c<3;c++)o[c]=float(m[3*c]*v[0]+m[3*c+1]*v[1]+m[3*c+2]*v[2]);return o;
}
#include "hdr_bracket.hpp"
#ifndef HDR_MAP_TEST
#include "dis_wavelet.hpp"
#endif
struct Frame{
    std::vector<Pixel> pixels;
    void load(const std::string& file,int w,int h,const int* cfa,const double* cam,const double* display,double exposure,float* guide,std::vector<float> plane={}){
        size_t count=size_t(w)*h;
        if(plane.empty())plane=bracket::load(file,w,h);
        pixels.resize(count);
        std::vector<double> sums(3*GS);
        std::vector<int> counts(GS);
        for(int y=0;y<h;y++){
            const int up=y==0?1:y-1,down=y+1==h?h-2:y+1;
            for(int x=0;x<w;x++){
                int left=x==0?1:x-1,right=x+1==w?w-2:x+1;
                auto at=[&](int yy,int xx){return plane[size_t(yy)*w+xx];};
                int phase=(y%2)*2+x%2,channel=cfa[phase];
                RGB sensor{};sensor[channel]=at(y,x);
                const float horizontal=.5f*(at(y,left)+at(y,right));
                const float vertical=.5f*(at(up,x)+at(down,x));
                if(channel==1){sensor[cfa[phase^1]]=horizontal;sensor[cfa[phase^2]]=vertical;}
                else{
                    sensor[1]=.5f*(horizontal+vertical);
                    sensor[2-channel]=.25f*(at(up,left)+at(up,right)+at(down,left)+at(down,right));
                }
                const auto pro=transform(cam,sensor);
                pixels[size_t(y)*w+x]={float(pro[0]/exposure),float(pro[1]/exposure),float(pro[2]/exposure),
                                        std::max({sensor[0],sensor[1],sensor[2]})};
                const auto rgb=transform(display,pro);
                int k=(y*GH/h)*GW+x*GW/w;
                for(int c=0;c<3;c++)sums[c*GS+k]+=std::clamp(rgb[c],0.f,1.f);
                ++counts[k];
            }
        }
        for(int k=0;k<GS;k++){
            check(counts[k]>0,"HDR 输入尺寸不足");
            for(int c=0;c<3;c++){
                float v=float(sums[c*GS+k]/counts[k]);
                guide[c*GS+k]=float(v/exposure);
                guide[(c+3)*GS+k]=std::pow(v,1.f/2.2f);
            }
        }
    }
};
struct Sample {
    int a,b,c,d;float u,v;
    Sample(float x,float y,int w,int h){
        x=std::clamp(x,0.f,float(w-1));y=std::clamp(y,0.f,float(h-1));
        int ix=int(x),iy=int(y);u=x-ix;v=y-iy;
        a=iy*w+ix;b=iy*w+std::min(ix+1,w-1);
        c=std::min(iy+1,h-1)*w+ix;d=std::min(iy+1,h-1)*w+std::min(ix+1,w-1);
    }
    template<class T>float get(T pixel)const{
        float top=pixel(a)+(pixel(b)-pixel(a))*u,bot=pixel(c)+(pixel(d)-pixel(c))*u;
        return top+(bot-top)*v;
    }
};
std::vector<float> infer(const void* model,size_t len,const std::vector<float>& input){
    Ort::Env env(ORT_LOGGING_LEVEL_WARNING,"PrismHDR");
    Ort::SessionOptions options;options.SetIntraOpNumThreads(4);options.SetInterOpNumThreads(1);
    options.SetGraphOptimizationLevel(GraphOptimizationLevel::ORT_ENABLE_EXTENDED);
#ifdef HDR_NNAPI_TEST
    Ort::ThrowOnError(OrtSessionOptionsAppendExecutionProvider_Nnapi(options,NNAPI_FLAG_CPU_DISABLED));
#endif
    Ort::Session session(env,model,len,options);
    std::array<int64_t,4> shape{3,6,GH,GW};
    auto mem=Ort::MemoryInfo::CreateCpu(OrtArenaAllocator,OrtMemTypeDefault);
    auto tensor=Ort::Value::CreateTensor<float>(mem,const_cast<float*>(input.data()),input.size(),shape.data(),4);
    const char* in[]={"frames"};const char* out[]={"maps"};
    auto result=session.Run(Ort::RunOptions{nullptr},in,&tensor,1,out,1);
    check(result[0].GetTensorTypeAndShapeInfo().GetShape()==std::vector<int64_t>({1,7,GH,GW}),"HDR 网络输出尺寸错误");
    const float* values=result[0].GetTensorData<float>();
    for(int k=0;k<GS;k++){
        for(int c=0;c<7;c++)check(std::isfinite(values[c*GS+k]),"HDR 网络输出无效");
        check(std::abs(values[k]+values[GS+k]+values[2*GS+k]-1.f)<.001f,"HDR 网络融合权重无效");
    }
    return {values,values+7*GS};
}
void render(const Frame* frames,const float* maps,int w,int h,double mid,const double* display,int flip,uint8_t* bitmap,int stride){
    std::array<uint8_t,65536> gamma;
    for(size_t i=0;i<gamma.size();i++){float v=float(i)/65535;gamma[i]=uint8_t(std::lround(255*(v<=.0031308f?12.92f*v:1.055f*std::pow(v,1/2.4f)-.055f)));}
    for(int y=0;y<h;y++)for(int x=0;x<w;x++){
        Sample g((x+.5f)*GW/w-.5f,(y+.5f)*GH/h-.5f,GW,GH);
        auto map=[&](int c){return g.get([&](int i){return maps[c*GS+i];});};
        RGB fused{};float sum=0;
        for(int k=0;k<3;k++){
            float sx=x,sy=y;
            if(k){sx+=map(2*k+1)*w/GW;sy+=map(2*k+2)*h/GH;}
            if(sx<0||sx>w-1||sy<0||sy>h-1)continue;
            Sample loc(sx,sy,w,h);auto component=[&](int c){return loc.get([&](int i){return frames[k].pixels[i][c];});};
            float weight=std::clamp(map(k),0.f,1.f);
            // Avoid carrying a clipped longer exposure into the radiance estimate.
            if(k)weight*=std::clamp((.995f-component(3))/.055f,0.f,1.f);
            for(int c=0;c<3;c++)fused[c]+=weight*component(c);
            sum+=weight;
        }
        for(int c=0;c<3;c++)fused[c]=float(mid*(sum>1e-6f?fused[c]/sum:frames[0].pixels[size_t(y)*w+x][c]));
        const float lum=.2880402f*fused[0]+.7118741f*fused[1]+.0000857f*fused[2];
        if(lum>.7f){float scale=(.7f+.3f*(1-std::exp(-((lum-.7f)/.3f))))/lum;for(float& v:fused)v*=scale;}
        auto rgb=transform(display,fused);int u=x,v=y;
        if(flip==3){u=w-1-x;v=h-1-y;}else if(flip==6){u=h-1-y;v=x;}else if(flip==5){u=y;v=w-1-x;}
        uint8_t* dst=bitmap+size_t(v)*stride+4*u;
        for(int c=0;c<3;c++){check(std::isfinite(rgb[c]),"HDR 成片数值无效");dst[c]=gamma[std::lround(65535*std::clamp(rgb[c],0.f,1.f))];}
        dst[3]=255;
    }
}
}
#ifndef HDR_MAP_TEST
extern "C" JNIEXPORT jdoubleArray JNICALL Java_com_prismraw_camera_HdrJob_merge(
        JNIEnv* e,jclass,jobject assets,jstring directory,jint w,jint h,jint flip,jintArray phase,
        jdoubleArray matrices,jdoubleArray display,jdoubleArray exposures,jobject bitmap,jboolean wavelet){
    void* pixels=nullptr;
    try{
        check(w>=GW&&h>=GH && int64_t(w)*h<=32000000,"HDR 输入尺寸无效");
        const int count=e->GetArrayLength(exposures),group=count/3;
        check((count==3 || count==9)&&e->GetArrayLength(phase)==4&&e->GetArrayLength(matrices)==27&&e->GetArrayLength(display)==9,"HDR 元数据无效");
        const char* chars=e->GetStringUTFChars(directory,nullptr);if(!chars)return nullptr;
        std::string dir(chars);e->ReleaseStringUTFChars(directory,chars);
        int cfa[4];double cam[27],srgb[9],exp[9];e->GetIntArrayRegion(phase,0,4,cfa);
        e->GetDoubleArrayRegion(matrices,0,27,cam);e->GetDoubleArrayRegion(display,0,9,srgb);e->GetDoubleArrayRegion(exposures,0,count,exp);
        auto layout=std::array<int,4>{cfa[0],cfa[1],cfa[2],cfa[3]};std::sort(layout.begin(),layout.end());check(layout==std::array<int,4>{0,1,1,2} && cfa[0]==2-cfa[3] && (cfa[0]==1)!=(cfa[1]==1),"不支持的 Bayer 排列");
        for(int i=0;i<count;i++)check(std::isfinite(exp[i])&&exp[i]>0,"无效实际曝光");
        check(exp[0]==1 && exp[group]>1 && exp[2*group]>exp[group],"HDR 需要三档真实曝光");
        Frame f[3];std::vector<float> input(3*6*GS);
        auto start=Clock::now();
        for(int k=0;k<3;k++){
            int first=k*group;
            std::vector<float> plane;
            if(wavelet){
                check(group==3,"DIS needs three frames at each exposure");
                plane=dis_wavelet::merge(dir,first,w,h,cfa,exp);
            }else if(group==3)plane=bracket::merge(dir,first,w,h,cfa,exp);
            f[k].load(dir+"/"+std::to_string(first)+".f32",w,h,cfa,cam+9*k,srgb,exp[first],input.data()+k*6*GS,std::move(plane));
        }
        double prepare=seconds(start);auto t=Clock::now();
        auto mgr=AAssetManager_fromJava(e,assets);
        std::unique_ptr<AAsset,decltype(&AAsset_close)> model(AAssetManager_open(mgr,"lucky-guide.onnx",AASSET_MODE_BUFFER),AAsset_close);
        check(bool(model),"缺少 LuckyHDR 模型");
        auto maps=infer(AAsset_getBuffer(model.get()),AAsset_getLength(model.get()),input);double predict=seconds(t);t=Clock::now();
        AndroidBitmapInfo info{};bool rotate=flip==5||flip==6;
        check(AndroidBitmap_getInfo(e,bitmap,&info)==0 && info.format==ANDROID_BITMAP_FORMAT_RGBA_8888 && info.width==unsigned(rotate?h:w)&&info.height==unsigned(rotate?w:h),"HDR 输出尺寸错误");
        check(AndroidBitmap_lockPixels(e,bitmap,&pixels)==0,"无法访问 HDR 输出");
        render(f,maps.data(),w,h,exp[group],srgb,flip,(uint8_t*)pixels,info.stride);
        AndroidBitmap_unlockPixels(e,bitmap);pixels=nullptr;
        double times[]={prepare,predict,seconds(t)};auto result=e->NewDoubleArray(3);if(result)e->SetDoubleArrayRegion(result,0,3,times);return result;
    }catch(const std::exception& err){
        if(pixels)AndroidBitmap_unlockPixels(e,bitmap);
        if(!e->ExceptionCheck())e->ThrowNew(e->FindClass("java/io/IOException"),err.what());return nullptr;
    }
}
#endif
