// Headless Android Vulkan compute for the serialized FastK14 dispatch graph.
#include <webgpu/wgpu.h>
#include <array>
#include <atomic>
#include <chrono>
#include <cstdio>
#include <cstring>
#include <fstream>
#include <stdexcept>
#include <string>
#include <thread>
#include <vector>
#include <memory>
#include <cstdlib>
#include <algorithm>
#include <cmath>
#include "k14_trace.hpp"
using Clock = std::chrono::steady_clock;
using Bytes = std::vector<uint8_t>;
static double elapsed(Clock::time_point t) { return std::chrono::duration<double>(Clock::now()-t).count(); }
static void require(bool ok,const char* msg) { if (!ok) throw std::runtime_error(msg); }
static Bytes load(const char* file, size_t cap) {
    std::ifstream f(file,std::ios::binary|std::ios::ate);
    require(f.good(),"input unavailable");
    auto size=f.tellg();
    require(size>=0 && static_cast<size_t>(size)<=cap,"file outside size limit");
    Bytes data(size); f.seekg(0); f.read(reinterpret_cast<char*>(data.data()),size);
    require(f.good(),"short read"); return data;
}
struct Reader {
    const Bytes& data;
    size_t pos=0;
    const uint8_t* take(size_t n) { require(n<=data.size()-pos,"short graph"); pos+=n; return data.data()+pos-n; }
    uint32_t word() { uint32_t x; std::memcpy(&x,take(4),4); return x; }
};
static void logmsg(WGPUStringView s) {
    if(s.data) std::fprintf(stderr,"%.*s\n",int(s.length),s.data);
}
template<class T,auto release> class Handles : public std::vector<T> {
public:
    ~Handles(){ for(auto value:*this) if(value) release(value); }
};
struct Gpu {
    WGPUInstance instance=nullptr;
    WGPUAdapter adapter=nullptr;
    WGPUDevice device=nullptr;
    WGPUQueue queue=nullptr;
    std::atomic<bool> error{false},done{false};
    void wait() {
        auto start=Clock::now();
        while(!done.load()) {
            wgpuInstanceProcessEvents(instance);
            require(elapsed(start)<30,"GPU callback timed out");
            std::this_thread::sleep_for(std::chrono::milliseconds(1));
        }
        done=false;
    }
    void init() {
        auto instanceDesc=WGPU_INSTANCE_DESCRIPTOR_INIT;
        instance=wgpuCreateInstance(&instanceDesc); require(instance,"WebGPU unavailable");
        auto opts=WGPU_REQUEST_ADAPTER_OPTIONS_INIT; opts.backendType=WGPUBackendType_Vulkan;
        auto ac=WGPU_REQUEST_ADAPTER_CALLBACK_INFO_INIT;
        ac.mode=WGPUCallbackMode_AllowSpontaneous; ac.userdata1=this;
        ac.callback=[](WGPURequestAdapterStatus status,WGPUAdapter a,WGPUStringView msg,void* u,void*){
            auto& g=*static_cast<Gpu*>(u); if(status!=WGPURequestAdapterStatus_Success)logmsg(msg);
            g.adapter=a; g.done=true;
        };
        wgpuInstanceRequestAdapter(instance,&opts,ac); wait(); require(adapter,"no Vulkan adapter");
        auto info=WGPU_ADAPTER_INFO_INIT; wgpuAdapterGetInfo(adapter,&info);
        std::fprintf(stderr,"Vulkan adapter %.*s\n",int(info.device.length),info.device.data);
        wgpuAdapterInfoFreeMembers(info);
        auto desc=WGPU_DEVICE_DESCRIPTOR_INIT;
        desc.uncapturedErrorCallbackInfo.userdata1=this;
        desc.uncapturedErrorCallbackInfo.callback=[](WGPUDevice const*,WGPUErrorType,WGPUStringView msg,void* u,void*){
            static_cast<Gpu*>(u)->error=true; logmsg(msg);
        };
        auto dc=WGPU_REQUEST_DEVICE_CALLBACK_INFO_INIT; dc.mode=WGPUCallbackMode_AllowSpontaneous; dc.userdata1=this;
        dc.callback=[](WGPURequestDeviceStatus s,WGPUDevice d,WGPUStringView m,void* u,void*){
            auto& g=*static_cast<Gpu*>(u); if(s!=WGPURequestDeviceStatus_Success)logmsg(m);
            g.device=d; g.done=true;
        };
        wgpuAdapterRequestDevice(adapter,&desc,dc); wait(); require(device,"device creation failed");
        queue=wgpuDeviceGetQueue(device);
    }
    ~Gpu() {
        if(queue)wgpuQueueRelease(queue);
        if(device)wgpuDeviceRelease(device);
        if(adapter)wgpuAdapterRelease(adapter);
        if(instance)wgpuInstanceRelease(instance);
    }
};
struct Dispatch { uint32_t pipe; std::array<uint32_t,3> grid; };
struct Model {
    Gpu gpu;
    Handles<WGPUBuffer,wgpuBufferRelease> buffers;
    Handles<WGPUComputePipeline,wgpuComputePipelineRelease> pipes;
    Handles<WGPUBindGroup,wgpuBindGroupRelease> groups;
    std::vector<Dispatch> ops;
    std::vector<size_t> sizes;
    uint32_t tile,raw,flow,rgb;
    WGPUBuffer staging=nullptr;
    ~Model(){ if(staging)wgpuBufferRelease(staging); }
    void init(const Bytes& graph, float black=-1, const uint32_t* cfa=nullptr) {
        Reader r{graph};
        require(!std::memcmp(r.take(4),"K14G",4)&&r.word()==2,"unknown graph");
        tile=r.word();
        uint32_t nb=r.word(),np=r.word(),no=r.word();
        raw=r.word(); flow=r.word(); rgb=r.word(); uint32_t frontend=r.word();
        require(tile && tile<=512 && nb<=500 && np<=200 && no<=500 && raw<nb && flow<nb && rgb<nb,"invalid graph");
        gpu.init();
        for(uint32_t i=0;i<nb;i++) {
            auto bd=WGPU_BUFFER_DESCRIPTOR_INIT;
            bd.size=r.word(); bd.usage=r.word()|WGPUBufferUsage_CopyDst;
            sizes.push_back(bd.size);
            auto len=r.word(); require(len<=bd.size,"constant too big");
            auto b=wgpuDeviceCreateBuffer(gpu.device,&bd); buffers.push_back(b);
            if(len)wgpuQueueWriteBuffer(gpu.queue,b,0,r.take(len),len);
            if(i==frontend && cfa)wgpuQueueWriteBuffer(gpu.queue,b,48,cfa,16);
        }
        for(uint32_t i=0;i<np;i++) {
            auto src=WGPU_SHADER_SOURCE_WGSL_INIT;
            auto size=r.word(); src.code={reinterpret_cast<const char*>(r.take(size)),size};
            auto sd=WGPU_SHADER_MODULE_DESCRIPTOR_INIT; sd.nextInChain=&src.chain;
            auto shader=wgpuDeviceCreateShaderModule(gpu.device,&sd);
            auto cd=WGPU_COMPUTE_PIPELINE_DESCRIPTOR_INIT;
            cd.compute.module=shader; cd.compute.entryPoint={"main",4};
            auto constant=WGPU_CONSTANT_ENTRY_INIT;
            if(black>=0 && std::string_view(src.code.data,src.code.length).find("override sensor_black_std")!=std::string_view::npos) {
                constant.key={"sensor_black_std",16}; constant.value=black;
                cd.compute.constants=&constant; cd.compute.constantCount=1;
            }
            pipes.push_back(wgpuDeviceCreateComputePipeline(gpu.device,&cd));
            wgpuShaderModuleRelease(shader); require(!gpu.error,"shader pipeline rejected");
        }
        for(uint32_t i=0;i<no;i++) {
            uint32_t id=r.word(),count=r.word(); require(id<np && count<=16,"bad operation");
            ops.push_back({id,{r.word(),r.word(),r.word()}});
            std::vector<WGPUBindGroupEntry> entries(count,WGPU_BIND_GROUP_ENTRY_INIT);
            for(uint32_t j=0;j<count;j++) {
                auto idx=r.word(); require(idx<nb,"invalid binding");
                entries[j].binding=j; entries[j].buffer=buffers[idx]; entries[j].size=sizes[idx];
            }
            auto desc=WGPU_BIND_GROUP_DESCRIPTOR_INIT;
            desc.layout=wgpuComputePipelineGetBindGroupLayout(pipes[id],0);
            desc.entryCount=count; desc.entries=entries.data();
            groups.push_back(wgpuDeviceCreateBindGroup(gpu.device,&desc)); wgpuBindGroupLayoutRelease(desc.layout);
            require(!gpu.error,"binding rejected");
        }
        require(r.pos==graph.size(),"trailing data");
        auto d=WGPU_BUFFER_DESCRIPTOR_INIT;
        d.size=tile*tile*12ull*sizeof(float); d.usage=WGPUBufferUsage_MapRead|WGPUBufferUsage_CopyDst;
        require(sizes[rgb]>=d.size,"invalid output size");
        staging=wgpuDeviceCreateBuffer(gpu.device,&d);
    }
    Bytes run(const Bytes& frames,const Bytes& motion) {
        require(frames.size()==sizes[raw] && motion.size()==sizes[flow],"incorrect RAW or flow size");
        wgpuQueueWriteBuffer(gpu.queue,buffers[raw],0,frames.data(),frames.size());
        wgpuQueueWriteBuffer(gpu.queue,buffers[flow],0,motion.data(),motion.size());
        auto enc=wgpuDeviceCreateCommandEncoder(gpu.device,nullptr);
        for(size_t i=0;i<ops.size();i++) {
#ifdef K14_PROFILE
            auto tick=Clock::now();
#endif
            auto& op=ops[i]; auto p=wgpuCommandEncoderBeginComputePass(enc,nullptr);
            wgpuComputePassEncoderSetPipeline(p,pipes[op.pipe]);
            wgpuComputePassEncoderSetBindGroup(p,0,groups[i],0,nullptr);
            wgpuComputePassEncoderDispatchWorkgroups(p,op.grid[0],op.grid[1],op.grid[2]);
            wgpuComputePassEncoderEnd(p); wgpuComputePassEncoderRelease(p);
#ifdef K14_TRACE
            auto range=tracePlan().equal_range(i);
            for(auto it=range.first;it!=range.second;it++){
                int id=it->second;
                uint32_t n=sizes[id]/4;
                auto desc=WGPU_BUFFER_DESCRIPTOR_INIT;desc.size=n*4;desc.usage=WGPUBufferUsage_MapRead|WGPUBufferUsage_CopyDst;
                auto stage=wgpuDeviceCreateBuffer(gpu.device,&desc);
                wgpuCommandEncoderCopyBufferToBuffer(enc,buffers[id],0,stage,0,n*4);
                auto sub=wgpuCommandEncoderFinish(enc,nullptr);wgpuCommandEncoderRelease(enc);
                wgpuQueueSubmit(gpu.queue,1,&sub);wgpuCommandBufferRelease(sub);
                auto callback=WGPU_BUFFER_MAP_CALLBACK_INFO_INIT;callback.mode=WGPUCallbackMode_AllowSpontaneous;
                callback.callback=[](WGPUMapAsyncStatus,WGPUStringView,void*,void*){};
                wgpuBufferMapAsync(stage,WGPUMapMode_Read,0,n*4,callback);wgpuDevicePoll(gpu.device,true,nullptr);
                saveSamples(i,id,(const float*)wgpuBufferGetConstMappedRange(stage,0,n*4),n);
                wgpuBufferUnmap(stage);wgpuBufferRelease(stage);
                enc=wgpuDeviceCreateCommandEncoder(gpu.device,nullptr);
            }
#endif
#ifdef K14_PROFILE
            auto part=wgpuCommandEncoderFinish(enc,nullptr);wgpuCommandEncoderRelease(enc);
            wgpuQueueSubmit(gpu.queue,1,&part);wgpuCommandBufferRelease(part);
            wgpuDevicePoll(gpu.device,true,nullptr);
            std::printf("op %zu pipe %u %.3f ms\n",i,op.pipe,elapsed(tick)*1000);
            enc=wgpuDeviceCreateCommandEncoder(gpu.device,nullptr);
#endif
        }
        size_t bytes=tile*tile*12ull*sizeof(float);
        wgpuCommandEncoderCopyBufferToBuffer(enc,buffers[rgb],0,staging,0,bytes);
        auto cmd=wgpuCommandEncoderFinish(enc,nullptr); wgpuCommandEncoderRelease(enc);
        wgpuQueueSubmit(gpu.queue,1,&cmd); wgpuCommandBufferRelease(cmd);
        auto cb=WGPU_BUFFER_MAP_CALLBACK_INFO_INIT;
        cb.mode=WGPUCallbackMode_AllowSpontaneous; cb.userdata1=&gpu;
        cb.callback=[](WGPUMapAsyncStatus s,WGPUStringView m,void* u,void*){
            auto& g=*static_cast<Gpu*>(u); if(s!=WGPUMapAsyncStatus_Success){g.error=true;logmsg(m);} g.done=true;
        };
        wgpuBufferMapAsync(staging,WGPUMapMode_Read,0,bytes,cb);
        wgpuDevicePoll(gpu.device,true,nullptr); gpu.wait(); require(!gpu.error,"GPU synthesis failed");
        auto ptr=static_cast<const uint8_t*>(wgpuBufferGetConstMappedRange(staging,0,bytes));
        require(ptr,"missing output mapping"); Bytes result(ptr,ptr+bytes);
        wgpuBufferUnmap(staging); return result;
    }
};
#ifndef K14_ANDROID_APP
int main(int argc,char** argv) {
    try {
        require(argc==6,"usage: k14 graph raw.f32 flow.f32 rgb.f32 repetitions");
        int repeats=std::atoi(argv[5]); require(repeats>=1 && repeats<=20,"invalid repetitions");
        auto t=Clock::now();
        auto graph=load(argv[1],32<<20),raw=load(argv[2],64<<20),flow=load(argv[3],128<<20);
        Model m; m.init(graph); double setup=elapsed(t); Bytes result;
        for(int i=0;i<repeats;i++) {
            auto start=Clock::now(); result=m.run(raw,flow);
            std::printf("tile=%u frames=14 iteration=%d setup_s=%.6f inference_s=%.6f elapsed_s=%.6f\n",
                  m.tile,i,setup,elapsed(start),elapsed(t)); std::fflush(stdout);
        }
        std::ofstream out(argv[4],std::ios::binary); out.write(reinterpret_cast<const char*>(result.data()),result.size());
        require(out.good(),"output write failed");
    } catch(const std::exception& e) {std::fprintf(stderr,"%s\n",e.what());return 1;}
}
#endif
