#pragma once
#include <onnxruntime_cxx_api.h>
#include <android/asset_manager.h>
#include <array>
#include <functional>
#include <memory>

#include "bayer_phase.hpp"
#include "neural_gpu.hpp"
namespace neural {
using Floats=std::vector<float>;
struct Session {
 std::unique_ptr<Gpu> gpu;
 Ort::Session net{nullptr};
 explicit Session(const void* bytes,size_t length){
  static Ort::Env env(ORT_LOGGING_LEVEL_WARNING,"Prism mosaic");Ort::SessionOptions opt;
  opt.SetIntraOpNumThreads(4);opt.SetInterOpNumThreads(1);
  opt.AddConfigEntry("session.intra_op.allow_spinning","0");
  net=Ort::Session(env,bytes,length,opt);
 }
};
inline std::unique_ptr<Session> asset(AAssetManager* manager){
 std::unique_ptr<AAsset,decltype(&AAsset_close)> file(AAssetManager_open(manager,"bayer-grbg.onnx",AASSET_MODE_BUFFER),AAsset_close);
 if(!file)throw std::runtime_error("BayerNet asset missing");
 auto s=std::make_unique<Session>(AAsset_getBuffer(file.get()),AAsset_getLength(file.get()));s->gpu=std::make_unique<Gpu>(manager);return s;
}


struct WideTileUnavailable {};
// Both BayerNet shapes use the same 36-pixel receptive-field margin. The origin mapping translates CFA parity without rotations.
// Reflection retains parity even at the outer boundary. Only the interior of each tile is kept.
inline Floats tiles(Session& model,const Floats& raw,int w,int h,int rx,int ry,const std::function<bool(int,int)>& cancel,bool wide=false){

 int tw=wide?512:256,th=wide?384:192,halo=36;
 auto* gpu=model.gpu.get();
 if(gpu&&gpu->checkedWidth!=tw){gpu->checkedWidth=tw;gpu->checked=false;}
 int padX=halo+((rx^1)&1),padY=halo+ry;
 int sw=tw-2*halo-2,sh=th-2*halo-2,plane=tw*th,channels=3;
 Floats out(size_t(w)*h*3),tile(plane*channels);
 Ort::MemoryInfo mem=Ort::MemoryInfo::CreateCpu(OrtArenaAllocator,OrtMemTypeDefault);
 std::array<int64_t,4> size={1,channels,th,tw};
 std::vector<Ort::Value> inputs;inputs.emplace_back(Ort::Value::CreateTensor<float>(mem,tile.data(),tile.size(),size.data(),4));
 const char* names[]={"mosaic"};const char* resultName="rgb";
 const int total=((w+sw-1)/sw)*((h+sh-1)/sh);int done=0;
 for(int y=0;y<h;y+=sh)for(int x=0;x<w;x+=sw){
  if(cancel(done++,total))throw std::runtime_error("Cancelled RAW decode");
  for(int j=0;j<th;j++)for(int i=0;i<tw;i++){
   int yy=reflect(y+j-padY,h),xx=reflect(x+i-padX,w);
   int c=channel(i,j,1,0);tile[c*plane+j*tw+i]=raw[size_t(yy)*w+xx];
  }
  Floats accelerated;
  if(gpu&&gpu->enabled&&!gpu->run(tile,tw,th,accelerated)){
   if(wide)throw WideTileUnavailable{};
   gpu->enabled=false;
  }
  const float* data=nullptr;std::vector<Ort::Value> result;
  if(!gpu||!gpu->enabled||!gpu->checked){
  result=model.net.Run(Ort::RunOptions{nullptr},names,inputs.data(),inputs.size(),&resultName,1);
  auto ty=result[0].GetTensorTypeAndShapeInfo();
  if(ty.GetShape()!=std::vector<int64_t>{1,3,th,tw})throw std::runtime_error("Unexpected neural tile shape");
  data=result[0].GetTensorData<float>();
  if(gpu&&gpu->enabled){
   float mx=0,peak=0;for(size_t i=0;i<accelerated.size();i++){
    if(!std::isfinite(data[i])||!std::isfinite(accelerated[i])){mx=INFINITY;break;}
    mx=std::max(mx,std::abs(data[i]-accelerated[i]));peak=std::max(peak,std::abs(data[i]));
   }
   gpu->firstError=mx;
   if(wide&&!(mx<=.0001f+.0003f*peak))throw WideTileUnavailable{};
   gpu->checked=true;gpu->enabled=mx<=.0001f+.0003f*peak;
  }}
  if(gpu&&gpu->enabled)data=accelerated.data();int nc=3;
  for(int j=0;j<std::min(sh,h-y);j++)for(int i=0;i<std::min(sw,w-x);i++)for(int c=0;c<nc;c++){
   float v=data[c*plane+(j+padY)*tw+i+padX];if(!std::isfinite(v))throw std::runtime_error("Nonfinite neural RAW");
   out[(size_t(y+j)*w+x+i)*nc+c]=v;
  }
 }
 return out;
}
inline Floats bayerTiles(Session& model,const Floats& raw,int w,int h,int rx,int ry,bool full,const std::function<bool(int,int)>& cancel){
 auto* gpu=model.gpu.get();
 if(full&&w>=512&&h>=384&&gpu&&gpu->enabled&&gpu->wideBayer){
  try{return tiles(model,raw,w,h,rx,ry,cancel,true);}
  catch(const WideTileUnavailable&){gpu->wideBayer=false;}
  catch(const Ort::Exception&){gpu->wideBayer=false;}
  catch(const std::bad_alloc&){gpu->wideBayer=false;}
 }
 return tiles(model,raw,w,h,rx,ry,cancel);
}
inline Floats reduced(const Floats& raw,int w,int h,int step,int pw,int ph){
 Floats out(size_t(pw)*ph);
 for(int y=0;y<ph;y++)for(int x=0;x<pw;x++){
  int startX=(x/2)*2*step+(x&1),startY=(y/2)*2*step+(y&1);float sum=0;int count=0;
  for(int j=0;j<step&&startY+2*j<h;j++)for(int i=0;i<step&&startX+2*i<w;i++){
   sum+=raw[size_t(startY+2*j)*w+startX+2*i];count++;
  }
  out[size_t(y)*pw+x]=count?sum/count:raw[size_t(reflect(startY,h))*w+reflect(startX,w)];
 }
 return out;
}
}
