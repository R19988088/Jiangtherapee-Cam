#pragma once
#include <net.h>
#include <gpu.h>
#include <mutex>

namespace neural {
inline void initGpu(){static std::once_flag once;std::call_once(once,[]{ncnn::create_gpu_instance();});}
class Gpu {
 ncnn::Net net;
public:
 bool enabled=false,checked=false,wideBayer=false;int checkedWidth=0;double firstError=0;
 explicit Gpu(AAssetManager* assets){
  initGpu();
  if(ncnn::get_gpu_count()<1)return;
  // This tile size has full-frame parity and throughput measurements on the Adreno 750.
  wideBayer=assets&&std::string(ncnn::get_gpu_info().device_name())=="Adreno (TM) 750";
  net.opt.use_vulkan_compute=true;net.opt.use_fp16_arithmetic=false;net.opt.use_fp16_storage=false;net.opt.use_fp16_packed=false;
  net.opt.num_threads=1;
  enabled=net.load_param(assets,"bayer.param")==0&&net.load_model(assets,"bayer.bin")==0;
 }
 bool run(const std::vector<float>& tile,int w,int h,std::vector<float>& out){
  ncnn::Mat input(w,h,3),result;
  for(int c=0;c<3;c++)memcpy(input.channel(c),tile.data()+c*w*h,w*h*sizeof(float));
  auto ex=net.create_extractor();
  if(ex.input("in0",input)||ex.extract("out0",result)||
      result.w!=w||result.h!=h||result.c!=3||result.elempack!=1||result.elemsize!=4)return false;
  out.resize(size_t(w)*h*3);
  for(int c=0;c<3;c++)memcpy(out.data()+c*w*h,result.channel(c),w*h*sizeof(float));
  return true;
 }
};
}