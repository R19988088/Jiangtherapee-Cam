// Retouch 65000-r1. The model's import/export boundary is linear sRGB.
#include <android/asset_manager_jni.h>
#include <jni.h>
#include <onnxruntime_cxx_api.h>
#include <algorithm>
#include <array>
#include <cmath>
#include <cstdio>
#include <cstring>
#include <memory>
#include <stdexcept>
#include <vector>
#include <unistd.h>

namespace {
using Floats=std::vector<float>;
using Tensor=Ort::Value;
using Values=std::vector<Tensor>;
void require(bool b,const char* message){ if(!b) throw std::runtime_error(message); }
float encode(float x){return x<=.0031308f?12.92f*x:1.055f*powf(x,1.f/2.4f)-.055f;}
float linear(float x){return x<=.04045f?x/12.92f:powf((x+.055f)/1.055f,2.4f);}
struct Models {
    Ort::Env env{ORT_LOGGING_LEVEL_WARNING,"PrismColor"};
    Ort::SessionOptions options;
    Ort::MemoryInfo mem=Ort::MemoryInfo::CreateCpu(OrtArenaAllocator,OrtMemTypeDefault);
    AAssetManager* assets;
    explicit Models(AAssetManager* a):assets(a) {
        options.SetIntraOpNumThreads(4); options.SetInterOpNumThreads(1);
        options.SetGraphOptimizationLevel(GraphOptimizationLevel::ORT_ENABLE_EXTENDED);
        options.AddConfigEntry("session.intra_op.allow_spinning","0");
    }
    Ort::Session open(const char* path){
        std::unique_ptr<AAsset,decltype(&AAsset_close)> asset(AAssetManager_open(assets,path,AASSET_MODE_BUFFER),AAsset_close);
        require(bool(asset),"调色组件缺失");
        const void* data=AAsset_getBuffer(asset.get());require(data,"无法加载调色组件");
        return Ort::Session(env,data,AAsset_getLength64(asset.get()),options);
    }
    Tensor tensor(Floats& a,int c,int h,int w){
        std::array<int64_t,4> shape{1,c,h,w};
        return Tensor::CreateTensor<float>(mem,a.data(),a.size(),shape.data(),4);
    }
};
Values run(Ort::Session& s,std::initializer_list<const char*> inputs,Values& v,std::initializer_list<const char*> outputs){
    return s.Run(Ort::RunOptions{nullptr},inputs.begin(),v.data(),v.size(),outputs.begin(),outputs.size());
}
struct Axis {int a,b;float t;Axis(float v,int n){v=std::clamp(v,0.f,float(n-1));a=int(v);b=std::min(n-1,a+1);t=v-a;}};
float blend(float a,float b,float t){return a+(b-a)*t;}
float xy(const float* f,int w,Axis x,Axis y){
    return blend(blend(f[y.a*w+x.a],f[y.a*w+x.b],x.t),blend(f[y.b*w+x.a],f[y.b*w+x.b],x.t),y.t);
}
using Tap=std::pair<int,float>;
std::vector<std::vector<Tap>> cubicTaps(int from,int to){
    std::vector<std::vector<Tap>> taps(to); double scale=double(from)/to,s=std::max(1.,scale);
    for(int i=0;i<to;i++){
        double pos=(i+.5)*scale-.5,sum=0;
        for(int j=std::max(0,int(ceil(pos-2*s)));j<=std::min(from-1,int(floor(pos+2*s)));j++){
            double d=std::abs(j-pos)/s,k=d<1?((1.5*d-2.5)*d)*d+1:((-.5*d+2.5)*d-4)*d+2;
            taps[i].push_back({j,float(k)});sum+=k;
        }
        for(auto& t:taps[i])t.second/=sum;
    }
    return taps;
}
Floats dinoInput(const Floats& image){
    auto xs=cubicTaps(512,504),ys=cubicTaps(384,378);
    Floats temp(384*504),out(3*378*504);
    for(int c=0;c<3;c++){
        for(int y=0;y<384;y++)for(int x=0;x<504;x++){
            float v=0;for(auto [j,k]:xs[x])v+=image[(c*384+y)*512+j]*k;temp[y*504+x]=v;
        }
        for(int y=0;y<378;y++)for(int x=0;x<504;x++){
            float v=0;for(auto [j,k]:ys[y])v+=temp[j*504+x]*k;out[(c*378+y)*504+x]=std::clamp(v,0.f,1.f);
        }
    }
    return out;
}
struct Region{int x,y,w,h,W,H;};
Floats field(const Tensor& t,const Region& r){
    auto shape=t.GetTensorTypeAndShapeInfo().GetShape();
    int ch=shape[1],gh=shape[2],gw=shape[3];auto src=t.GetTensorData<float>();Floats out(ch*r.w*r.h);
    std::vector<Axis> xs;for(int x=0;x<r.w;x++)xs.emplace_back((r.x+x+.5f)*gw/r.W-.5f,gw);
    for(int y=0;y<r.h;y++){Axis a((r.y+y+.5f)*gh/r.H-.5f,gh);
        for(int c=0;c<ch;c++)for(int x=0;x<r.w;x++)
            out[(c*r.h+y)*r.w+x]=xy(src+c*gh*gw,gw,xs[x],a);
    }return out;
}
Floats grid(const Tensor& t,const Tensor& guide,const Floats& input,int in,int out,const Region& r){
    auto shape=t.GetTensorTypeAndShapeInfo().GetShape();
    int gh=shape[2],gw=shape[3],layer=gh*gw,count=r.w*r.h;
    auto g=t.GetTensorData<float>(),ctx=guide.GetTensorData<float>();Floats result(out*count);
    std::vector<Axis> xs;for(int x=0;x<r.w;x++)xs.emplace_back(float(r.x+x)*gw/r.W-.5f,gw);
    for(int y=0;y<r.h;y++){Axis ay(float(r.y+y)*gh/r.H-.5f,gh);
        for(int n=0;n<=in;n++)for(int x=0;x<r.w;x++){
            int k=y*r.w+x;Axis az((ctx[n*count+k]+1)*4-.5f,8);
            float mul=n==in?1:input[n*count+k];const float* f=g+n*out*8*layer;
            for(int c=0;c<out;c++,f+=8*layer)
                result[c*count+k]+=mul*blend(xy(f+az.a*layer,gw,xs[x],ay),xy(f+az.b*layer,gw,xs[x],ay),az.t);
        }
    }
    for(float& v:result)v=std::max(0.f,v);
    return result;
}
void render(JNIEnv* e,jobject job,AAssetManager* assets,const _Float16* src,int W,int H,int fd,jintArray preview){
    Models models(assets);
    jclass cls=e->GetObjectClass(job);auto rpc=e->GetMethodID(cls,"exchange","([B)[B");
    auto progress=e->GetMethodID(cls,"progress","(I)V");
    auto report=[&](int n){e->CallVoidMethod(job,progress,n);require(!e->ExceptionCheck(),"调色已取消");};
    Floats small(3*512*384);
    for(int y=0;y<384;y++)for(int x=0;x<512;x++){
        int y0=y*H/384,y1=((y+1)*H+383)/384,x0=x*W/512,x1=((x+1)*W+511)/512;
        std::array<float,3> sum{};
        for(int j=y0;j<y1;j++)for(int i=x0;i<x1;i++)for(int c=0;c<3;c++)sum[c]+=float(src[(j*W+i)*3+c]);
        for(int c=0;c<3;c++)small[(c*384+y)*512+x]=encode(sum[c]/((x1-x0)*(y1-y0)));
    }
    Values front;
    {auto model=models.open("color/front.onnx");Floats dino=dinoInput(small);Values v;
     v.push_back(models.tensor(small,3,384,512));v.push_back(models.tensor(dino,3,378,504));
     front=run(model,{"small","dino"},v,{"z","sem","s0","s1","s2","detail","person","edge","oldguide","newguide"});}
    report(6);
    std::vector<_Float16> half;half.reserve(122880);
    for(int i=0;i<2;i++){auto a=front[i].GetTensorData<float>();auto n=front[i].GetTensorTypeAndShapeInfo().GetElementCount();
        for(size_t j=0;j<n;j++)half.push_back((_Float16)a[j]);}
    require(half.size()==122880,"调色组件版本不一致");
    auto packet=e->NewByteArray(245760);require(packet,"内存不足");
    e->SetByteArrayRegion(packet,0,245760,reinterpret_cast<const jbyte*>(half.data()));
    auto response=static_cast<jbyteArray>(e->CallObjectMethod(job,rpc,packet));
    require(!e->ExceptionCheck()&&response&&e->GetArrayLength(response)==196608,"调色服务连接失败");
    e->GetByteArrayRegion(response,0,196608,reinterpret_cast<jbyte*>(half.data()));
    Floats reply(98304);for(size_t i=0;i<reply.size();i++)reply[i]=float(half[i]);
    Values grids;
    {auto model=models.open("color/back.onnx");Values v;v.push_back(models.tensor(reply,128,24,32));
     for(int i=2;i<5;i++)v.push_back(std::move(front[i]));
     grids=run(model,{"reply","s0","s1","s2"},v,{"grid1","grid2"});}
    auto g1=models.open("color/guide1.onnx"),g2=models.open("color/guide2.onnx");
    // The linear image is nonnegative IEEE binary16. Precompute the display transfer for tile reads.
    Floats gamma(0x3c01);
    for(unsigned i=0;i<gamma.size();i++){uint16_t bits=i;_Float16 v;memcpy(&v,&bits,2);gamma[i]=encode(float(v));}
    std::unique_ptr<FILE,decltype(&fclose)> file(fdopen(dup(fd),"wb"),fclose);require(bool(file),"无法写入成片");
    std::vector<jint> thumb(512*384);
    const int tile=256,stride=(W*30+7)/8;
    for(int Y=0;Y<H;Y+=tile){
        int bh=std::min(tile,H-Y);std::vector<unsigned char> packed(size_t(stride)*bh);
        for(int X=0;X<W;X+=tile){
            int bw=std::min(tile,W-X),left=std::max(0,X-16),top=std::max(0,Y-16);
            Region r{left,top,std::min(W,X+bw+16)-left,std::min(H,Y+bh+16)-top,W,H};
            int N=r.w*r.h;Floats x(3*N);
            for(int j=0;j<r.h;j++)for(int i=0;i<r.w;i++)for(int c=0;c<3;c++){
                uint16_t u;memcpy(&u,src+((r.y+j)*W+r.x+i)*3+c,2);
                x[c*N+j*r.w+i]=gamma[std::min<unsigned>(u&32767,0x3c00)];
            }
            auto detail=field(front[5],r),person=field(front[6],r),edge=field(front[7],r);
            auto guides=field(front[8],r),extra=field(front[9],r);
            for(size_t i=0;i<guides.size();i++)guides[i]+=extra[i];
            Values first;for(auto p:{&x,&detail,&person,&edge,&guides})first.push_back(models.tensor(*p,p->size()/N,r.h,r.w));
            auto a=run(g1,{"x","detail","person","edge","guides"},first,{"ctx1","g9"});
            auto hidden=grid(grids[0],a[0],x,3,8,r);Values second;
            second.push_back(models.tensor(hidden,8,r.h,r.w));second.push_back(std::move(a[1]));
            auto b=run(g2,{"hidden","g9"},second,{"ctx2"});
            auto rgb=grid(grids[1],b[0],hidden,8,3,r);
            for(int j=0;j<bh;j++){
                int bit=X*30;
                for(int i=0;i<bw;i++){int k=(Y+j-r.y)*r.w+X+i-r.x;
                    uint32_t color=0xff000000;
                    for(int c=0;c<3;c++){
                        float v=rgb[c*N+k];require(std::isfinite(v),"调色数值异常");v=std::clamp(v,0.f,1.f);
                        int code=lroundf(linear(v)*1023),shift=bit%8;
                        auto* q=&packed[j*stride+bit/8];
                        q[0]|=code>>(2+shift);
                        q[1]|=uint8_t(code<<(6-shift));
                        bit+=10;color|=uint32_t(lroundf(v*255))<<(16-c*8);
                    }
                    // Exactly one source sample per preview location.
                    int tx=(X+i)*512/W,ty=(Y+j)*384/H;
                    if((X+i)==(tx*W+511)/512&&(Y+j)==(ty*H+383)/384)thumb[ty*512+tx]=jint(color);
                }
            }
        }
        require(fwrite(packed.data(),1,packed.size(),file.get())==packed.size(),"DNG 存储空间不足");
        report(10+90*(Y+bh)/H);
    }
    require(fflush(file.get())==0,"DNG 写入失败");
    e->SetIntArrayRegion(preview,0,thumb.size(),thumb.data());
}
}
extern "C" JNIEXPORT void JNICALL Java_com_prismraw_camera_ColorJob_render(JNIEnv* e,jobject job,jobject assets,jobject bytes,jint w,jint h,jint fd,jintArray preview){
    try{require(w>=512&&h>=384&&int64_t(w)*3==int64_t(h)*4&&int64_t(w)*h<=16000000,"仅支持横向传感器 4:3、1600 万像素以内的 RAW");
        auto* src=static_cast<_Float16*>(e->GetDirectBufferAddress(bytes));
        require(src&&e->GetDirectBufferCapacity(bytes)==int64_t(w)*h*6&&e->GetArrayLength(preview)==512*384,"输入尺寸错误");
        render(e,job,AAssetManager_fromJava(e,assets),src,w,h,fd,preview);
    }catch(const std::exception& ex){if(!e->ExceptionCheck())e->ThrowNew(e->FindClass("java/io/IOException"),ex.what());}
}
