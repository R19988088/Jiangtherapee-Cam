#pragma once
#include "lcnn.hpp"
#include "lidn.hpp"
#include "neural_gpu.hpp"
#include <memory>

namespace neural {
class CompactSession {
    bool lidn;
    std::unique_ptr<ncnn::Net> net;
    bool vulkan=false,half=false;
    void load(AAssetManager* assets,bool useGpu){
        auto next=std::make_unique<ncnn::Net>();
        bool fp16=useGpu&&ncnn::get_gpu_info().support_fp16_storage()&&ncnn::get_gpu_info().support_fp16_arithmetic();
        next->opt.use_vulkan_compute=useGpu;
        next->opt.use_fp16_packed=next->opt.use_fp16_storage=next->opt.use_fp16_arithmetic=fp16;
        next->opt.num_threads=4;
        if(next->load_param(assets,lidn?"lidn.param":"lcnn.param")||next->load_model(assets,lidn?"lidn.bin":"lcnn.bin"))
            throw std::runtime_error("Could not initialize RAW neural model");
        net=std::move(next);vulkan=useGpu;half=fp16;
    }
    std::vector<float> render(const std::vector<float>& raw,int w,int h,int rx,int ry,bool full,const std::function<bool(int,int)>& cancel){
        if(lidn)return lidnTiles(*net,raw,w,h,rx,ry,vulkan?512:192,vulkan?384:144,cancel);
        return lcnnTiles(*net,raw,w,h,rx,ry,vulkan?(full?384:256):176,vulkan?(full?256:192):144,cancel);
    }
public:
    explicit CompactSession(bool fastLidn):lidn(fastLidn){}
    bool matches(bool fastLidn)const{return lidn==fastLidn;}
    const char* backend()const{return vulkan?(half?"ncnn-vulkan-fp16":"ncnn-vulkan-fp32"):"ncnn-cpu-fp32";}
    std::vector<float> decode(AAssetManager* assets,const std::vector<float>& raw,
            int w,int h,int rx,int ry,bool full,const std::function<bool(int,int)>& cancel){
        initGpu();
        if(!net){
            if(ncnn::get_gpu_count()>0){try{load(assets,true);}catch(const std::runtime_error&){}}
            if(!net)load(assets,false);
        }
        if(vulkan){
            try{return render(raw,w,h,rx,ry,full,cancel);}
            catch(const std::exception&){if(cancel(0,1))throw;net.reset();load(assets,false);}
        }
        return render(raw,w,h,rx,ry,full,cancel);
    }
};
}
