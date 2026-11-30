// Fused ncnn convolution subgraphs and the original K14 non-convolution shaders
// share Vulkan buffers and a command stream. Sensor evidence remains float32.
#pragma once
#include <net.h>
#include <gpu.h>
#include <command.h>
#include <pipeline.h>
#include <map>
#include <mutex>
#ifdef K14_HTP_TRIAL
#include "../research/k14-htp/htp_stage.hpp"
#endif
struct NCModel {
    using V=ncnn::VkMat;
    struct Kernel { std::unique_ptr<ncnn::Pipeline> pipe; std::array<int,3> local; };
    struct Slot { int id,c,h,w; std::string name; };
    struct Stage {
        bool network=false;int shader=0;std::array<int,3> grid{};std::vector<int> bindings;
        std::vector<Slot> inputs,outputs;
        Bytes weights;std::unique_ptr<ncnn::Net> net;
#ifdef K14_HTP_TRIAL
        std::unique_ptr<HtpStage> htp;
#endif
    };
    const ncnn::VulkanDevice* device=nullptr;
    ncnn::Option opt;
    int tile,raw,flow,rgb,copyID,frontendSlot,noiseSlot;
    std::array<uint32_t,16> frontendParams{};
    std::vector<int> sizes;
    std::vector<V> buffers;
    std::map<int,Kernel> kernels;
    std::vector<Stage> stages;
    int precision=0;
    ~NCModel(){
        stages.clear();buffers.clear();kernels.clear();
        if(device && opt.blob_vkallocator)device->reclaim_blob_allocator(opt.blob_vkallocator);
        if(device && opt.staging_vkallocator)device->reclaim_staging_allocator(opt.staging_vkallocator);
    }
    static std::string name(Reader& r){auto n=r.word();return std::string(reinterpret_cast<const char*>(r.take(n)),n);}
    void init(const Bytes& graph,float black=-1,const uint32_t* cfa=nullptr){
        static std::once_flag initGpu;std::call_once(initGpu,[]{ncnn::create_gpu_instance();});
        require(ncnn::get_gpu_count()>0,"no ncnn Vulkan device");device=ncnn::get_gpu_device();
        opt.use_vulkan_compute=true;opt.use_fp16_arithmetic=false;opt.use_fp16_packed=false;opt.use_fp16_storage=false;
        opt.use_bf16_storage=false;
        opt.blob_vkallocator=device->acquire_blob_allocator();opt.workspace_vkallocator=opt.blob_vkallocator;
        opt.staging_vkallocator=device->acquire_staging_allocator();
        Reader r{graph};require(!std::memcmp(r.take(4),"K14N",4)&&r.word()==1,"invalid optimized graph");
        tile=r.word();int nb=r.word(),nk=r.word(),ns=r.word();raw=r.word();flow=r.word();rgb=r.word();
        int frontend=r.word(),noise=r.word();copyID=r.word();frontendSlot=frontend;noiseSlot=noise;
        require(nb>0&&nb<500&&ns>0&&ns<200&&nk>0&&nk<200,"invalid graph sizes");
        ncnn::VkCompute cmd(device);buffers.resize(nb);sizes.resize(nb);
        uint32_t params[16];float readNoise=black>=0?black:0.00014398298f;
        for(int i=0;i<nb;i++){
            sizes[i]=r.word();auto len=r.word();const uint8_t* src=r.take(len);
            require(sizes[i]>0 && sizes[i]%4==0 && len<=uint32_t(sizes[i]),"invalid buffer extent");
            if(i==frontend){
                require(len==64,"bad phase uniform");std::memcpy(params,src,64);std::memcpy(frontendParams.data(),src,64);
                if(cfa)std::memcpy(params+12,cfa,16);src=reinterpret_cast<const uint8_t*>(params);
            }
            if(i==noise){src=reinterpret_cast<const uint8_t*>(&readNoise);len=4;}
            if(len){require(len==uint32_t(sizes[i]),"partial constant");ncnn::Mat host(sizes[i]/4,const_cast<uint8_t*>(src));cmd.record_clone(host,buffers[i],opt);}
            else buffers[i].create(sizes[i]/4,4u,opt.blob_vkallocator);
            require(!buffers[i].empty(),"insufficient Vulkan buffer memory");
        }
        require(!cmd.submit_and_wait(),"uploading model constants failed");
        for(int i=0;i<nk;i++){
            int id=r.word();auto& k=kernels[id];for(int& d:k.local)d=r.word();
            auto bytes=r.word();require(bytes%4==0,"invalid SPIR-V extent");std::vector<uint32_t> sp(bytes/4);std::memcpy(sp.data(),r.take(bytes),bytes);
            k.pipe=std::make_unique<ncnn::Pipeline>(device);k.pipe->set_local_size_xyz(k.local[0],k.local[1],k.local[2]);
            require(!k.pipe->create(sp.data(),bytes,{}),"Vulkan shader rejected");
        }
        stages.reserve(ns);
        for(int i=0;i<ns;i++){
            stages.emplace_back();auto& s=stages.back();s.network=r.word()!=0;
            if(!s.network){
                s.shader=r.word();for(int& d:s.grid)d=r.word();auto n=r.word();require(n<=16,"too many bindings");
                for(uint32_t j=0;j<n;j++)s.bindings.push_back(r.word());
                continue;
            }
            int ins=r.word(),outs=r.word();require(ins<=8&&outs<=12,"invalid CNN interface");
            for(int j=0;j<ins+outs;j++){
                Slot a;a.id=r.word();a.c=r.word();a.h=r.word();a.w=r.word();a.name=name(r);
                require(a.id>=0&&a.id<nb&&int64_t(a.c)*a.h*a.w*4<=sizes[a.id],"invalid CNN tensor extent");
                (j<ins?s.inputs:s.outputs).push_back(std::move(a));
            }
            auto param=name(r);auto length=r.word();auto data=r.take(length);s.weights.assign(data,data+length);
#ifdef K14_HTP_TRIAL
            const char* stagesEnv=std::getenv("K14_HTP_STAGES");const char* dir=std::getenv("K14_HTP_DIR");
            if(dir && stagesEnv && (std::string(stagesEnv)=="all" ||
                (","+std::string(stagesEnv)+",").find(","+std::to_string(i)+",")!=std::string::npos)){
                s.htp=std::make_unique<HtpStage>();s.htp->init(std::string(dir)+"/stage"+std::to_string(i)+".tflite");continue;
            }
#endif
            s.net=std::make_unique<ncnn::Net>();s.net->opt=opt;s.net->set_vulkan_device(device);
#ifdef K14_PRECISION_TRIAL
            bool arm=param.find("gelu7")!=std::string::npos || param.find("conv15")!=std::string::npos;
            bool mixed=precision==1||precision==2||precision==6||((precision==3||precision==4)&&arm);
            s.net->opt.use_fp16_packed=mixed;s.net->opt.use_fp16_storage=mixed;
            s.net->opt.use_fp16_arithmetic=mixed&&(precision==1||precision==3);
            if(precision==5 || precision==6 || precision==7){
                s.net->opt.use_winograd63_convolution=false;
                if(precision!=7)s.net->opt.use_winograd43_convolution=false;
            }
#endif
            require(!s.net->load_param_mem(param.c_str()),"invalid CNN parameters");
            require(s.net->load_model(s.weights.data())==s.weights.size(),"invalid CNN weights");
        }
        require(r.pos==graph.size(),"trailing optimized graph");
    }
    void conditions(float noise,const uint32_t* cfa){
        auto params=frontendParams;std::memcpy(params.data()+12,cfa,16);
        ncnn::VkCompute cmd(device);cmd.record_clone(ncnn::Mat(16,params.data()),buffers[frontendSlot],opt);
        cmd.record_clone(ncnn::Mat(1,&noise),buffers[noiseSlot],opt);require(!cmd.submit_and_wait(),"cannot set sensor conditions");
    }
    void qualify(const Bytes& sample,float originalBlack,const uint32_t* originalCfa){
        Reader r{sample};require(!std::memcmp(r.take(4),"K14Q",4),"invalid numerical check");
        int n=r.word();require(n==192 && tile>=n && (tile-n)%8==0,"invalid numerical check dimensions");
        float noise;std::memcpy(&noise,r.take(4),4);uint32_t phase[]={0,1,1,2};conditions(noise,phase);
        Bytes frames(size_t(tile)*tile*14*4,0),motion(frames.size()*2,0);int off=(tile-n)/2;
        for(int channels:{1,2}){
            auto& dst=channels==1?frames:motion;
            for(int k=0;k<14;k++)for(int y=0;y<n;y++){
                auto bytes=size_t(n)*channels*4;
                std::memcpy(dst.data()+((size_t(k)*tile+off+y)*tile+off)*channels*4,r.take(bytes),bytes);
            }
        }
        auto test=run(frames,motion);const auto* pixels=reinterpret_cast<const float*>(test.data());
        const int wide=tile*2;float maxError=0;
        for(int c=0;c<3;c++)for(int y=48;y<2*n-48;y+=3)for(int x=48;x<2*n-48;x+=3){
            float target;std::memcpy(&target,r.take(4),4);
            float error=std::abs(pixels[c*wide*wide+(y+2*off)*wide+x+2*off]-target);
            require(std::isfinite(error),"Vulkan output is not finite");maxError=std::max(maxError,error);
        }
        if(r.pos!=sample.size() || maxError>=1.e-4f)throw std::runtime_error("Vulkan numerical check failed: "+std::to_string(maxError));
        std::fprintf(stderr,"K14 admission max_abs %.9g\n",maxError);
        conditions(originalBlack,originalCfa);
    }
    void dispatch(ncnn::VkCompute& cmd,int id,const std::vector<V>& bind,int x,int y,int z){
        auto& k=kernels.at(id);
        ncnn::Mat extent(x*k.local[0],y*k.local[1],z*k.local[2],(void*)nullptr);
        cmd.record_pipeline(k.pipe.get(),bind,{}, {},extent);
    }
    Bytes run(const Bytes& frames,const Bytes& motion){
        ncnn::VkCompute cmd(device);
        auto upload=[&](int slot,const Bytes& data){require(data.size()==uint32_t(sizes[slot]),"wrong input size");cmd.record_clone(ncnn::Mat(sizes[slot]/4,(void*)data.data()),buffers[slot],opt);};
        upload(raw,frames);upload(flow,motion);
#ifdef K14_TRACE
        auto trace=[&](int index){
            auto range=tracePlan().equal_range(index);
            for(auto it=range.first;it!=range.second;it++){
                int id=it->second;V v=buffers[id];v.w=sizes[id]/4;v.cstep=v.w;v.nstep=v.w;
                ncnn::Mat host;cmd.record_clone(v,host,opt);
                require(!cmd.submit_and_wait(),"trace submit");saveSamples(index,id,(const float*)host.data,v.w);
                cmd.reset();
            }
        };
#endif
        for(auto& stage:stages){
            if(!stage.network){
                std::vector<V> bind;for(int id:stage.bindings)bind.push_back(buffers.at(id));
                dispatch(cmd,stage.shader,bind,stage.grid[0],stage.grid[1],stage.grid[2]);
#ifdef K14_TRACE
                trace(&stage-stages.data());
#endif
                continue;
            }
#ifdef K14_HTP_TRIAL
            if(stage.htp){stage.htp->execute(stage.inputs,stage.outputs,buffers,cmd,opt);continue;}
#endif
            auto ex=stage.net->create_extractor();
            ex.set_blob_vkallocator(opt.blob_vkallocator);ex.set_workspace_vkallocator(opt.workspace_vkallocator);ex.set_staging_vkallocator(opt.staging_vkallocator);
            for(auto& in:stage.inputs){
                V data=buffers[in.id];data.dims=3;data.w=in.w;data.h=in.h;data.d=1;data.c=in.c;data.cstep=in.h*in.w;
                V packed;
                device->convert_packing(data,packed,in.c%4?1:4,stage.net->opt.use_fp16_storage?2:1,cmd,stage.net->opt);
#ifdef K14_TRACE
                if(&stage-stages.data()==8 && std::getenv("K14_PACK_TRACE")){
                    std::fprintf(stderr,"input %d %d %d %d n=%d nstep=%zu cstep=%zu bytes=%zu off=%zu size=%zu packed %d %d %d n=%d nstep=%zu cstep=%zu bytes=%zu\n",data.w,data.h,data.d,data.c,data.n,data.nstep,data.cstep,data.buffer_capacity(),data.buffer_offset(),data.elemsize,packed.w,packed.h,packed.c,packed.n,packed.nstep,packed.cstep,packed.buffer_capacity());
                    V check;device->convert_packing(packed,check,1,1,cmd,opt);ncnn::Mat host,orig;cmd.record_clone(data,orig,opt);cmd.record_clone(check,host,opt);
                    require(!cmd.submit_and_wait(),"pack trace");cmd.reset();FILE* f=fopen("packcheck.f32","wb");fwrite(host.data,4,host.total(),f);fclose(f);f=fopen("original.f32","wb");fwrite(orig.data,4,orig.total(),f);fclose(f);
                }
#endif
                require(!packed.empty()&&!ex.input(in.name.c_str(),packed),"cannot bind CNN input");
            }
            for(auto& out:stage.outputs){
                V data;require(!ex.extract(out.name.c_str(),data,cmd)&&!data.empty(),"CNN dispatch failed");
                V flat;device->convert_packing(data,flat,1,1,cmd,opt);
                require(flat.elembits()==32 && flat.cstep==size_t(out.w)*out.h && flat.c==out.c,"invalid CNN output layout");
#ifdef K14_TRACE
                if(&stage-stages.data()==8 && std::getenv("K14_PACK_TRACE")){
                    ncnn::Mat host;cmd.record_clone(flat,host,opt);require(!cmd.submit_and_wait(),"flat trace");
                    cmd.reset();FILE* f=fopen("flatcheck.f32","wb");fwrite(host.data,4,host.total(),f);fclose(f);
                }
#endif
                int values=out.c*out.w*out.h;require(values%256==0,"unaligned tensor copy");
                int groups=values/256;
                dispatch(cmd,copyID,{flat,buffers[out.id]},std::min(groups,65535),(groups+65534)/65535,1);
            }
#ifdef K14_TRACE
            trace(&stage-stages.data());
#endif
        }
        V data=buffers[rgb];data.w=tile*tile*12;data.cstep=data.w;
        ncnn::Mat host;cmd.record_clone(data,host,opt);
        require(!cmd.submit_and_wait() && !host.empty(),"Vulkan submission failed");
        auto ptr=static_cast<const uint8_t*>(host.data);
        return Bytes(ptr,ptr+size_t(data.w)*4);
    }
};
