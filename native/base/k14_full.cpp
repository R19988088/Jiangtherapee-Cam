#define K14_ANDROID_APP
#include "k14_runner.cpp"
#include "k14_photo.hpp"
#ifdef K14_OPTIMIZED
#include "k14_ncnn.hpp"
#endif
#include <functional>
#include <unistd.h>
#include <fcntl.h>
#include <sys/mman.h>
#include <sys/stat.h>
#include <cerrno>

namespace k14 {
struct Timings { double setup=0,registration=0,pack=0,inference=0,output=0,total=0;float maxMotion=0;int count=0,halo=48,retries=0; };
using Output=std::function<void(const float*,int,int,int,int,int,int,int)>;
using Progress=std::function<void(int,int)>;
struct Span {int origin,first,last;};
#include "k14_seams.hpp"
static std::vector<Span> spans(int length,int n,int halo){
    std::vector<Span> spans;
    int first=0;
    while(first<length){
        int origin=std::max(0,first-halo);
        // Keep pixel-unshuffle and CFA origins aligned across neighbouring tiles.
        int finalOrigin=std::max(0,(length-n+3)/4*4);
        origin=std::min(origin,finalOrigin);
        int last=origin+n>=length?length:origin+n-halo;
        require(last>first,"invalid tiling");spans.push_back({origin,first,last});first=last;
    }
    return spans;
}
template<typename Engine>
Timings synthesizeWith(const Bytes& graph,const std::array<Plane,14>& frames,const uint32_t* cfa,float black,
                   Output write,Progress progress,const Bytes* qualification=nullptr) {
    auto start=Clock::now(); Timings times;
    int w=frames[0].w,h=frames[0].h;
    require(w>=32 && h>=32 && w<=12000 && h<=12000,"invalid active area");
    for(auto& p:frames)require(p.w==w && p.h==h && p.data,"incompatible frames");
    Engine m; m.init(graph,black,cfa);
#ifdef K14_OPTIMIZED
    if constexpr(std::is_same_v<Engine,NCModel>){if(qualification)m.qualify(*qualification,black,cfa);}
#endif
    times.setup=elapsed(start);
    auto t=Clock::now();
    std::array<Field,14> motion;
    auto ref=pyramid(frames[0],cfa);
    for(int k=1;k<14;k++)motion[k]=registerFrame(ref,pyramid(frames[k],cfa),w,h);
    times.registration=elapsed(t);
    for(int k=1;k<14;k++)for(const auto& cell:motion[k].cells){
        require(std::isfinite(cell.x) && std::isfinite(cell.y),"invalid registration field");
        times.maxMotion=std::max({times.maxMotion,std::abs(cell.x),std::abs(cell.y)});
    }
    // Moderate motion fits in a 32-pixel margin. Keeping identical source
    // windows across neighbouring tiles avoids phase changes on noisy frames.
    const bool useSensorWindow=times.maxMotion>6.f && times.maxMotion<=16.f;
    const int n=m.tile;
    Bytes raw(size_t(14)*n*n*4),flow(2*raw.size());
    auto render=[&](int halo,bool inspectSeams){
        require(n>2*halo && (n-2*halo)%4==0,"invalid tile halo");
        times.halo=halo;
        auto columns=spans(w,n,halo),rows=spans(h,n,halo);
        int count=int(columns.size()*rows.size()),done=0;
        SeamStrip previousColumn;
        std::vector<SeamStrip> previousRow(columns.size());
        for(const auto& row:rows)for(const auto& column:columns){
            progress(done++,count);
            int x=column.first,y=row.first,left=column.origin,top=row.origin;
            t=Clock::now();
            for(int k=0;k<14;k++)pack(frames[k],k?&motion[k]:nullptr,left,top,n,
                    reinterpret_cast<float*>(raw.data())+size_t(k)*n*n,
                    reinterpret_cast<float*>(flow.data())+size_t(k)*n*n*2,useSensorWindow);
            times.pack+=elapsed(t);
            t=Clock::now(); auto result=m.run(raw,flow); times.inference+=elapsed(t);
            t=Clock::now();
            const auto* pixels=reinterpret_cast<const float*>(result.data());
            const int sx=2*(x-left),sy=2*(y-top),nx=2*(column.last-x),ny=2*(row.last-y);
            ++times.count;
            if(inspectSeams){
                auto& above=previousRow[&column-columns.data()];
                if((x>0 && !previousColumn.inspect(pixels,2*n,sx-4,sy,8,ny,true)) ||
                   (y>0 && !above.inspect(pixels,2*n,sx,sy-4,nx,8,true))){
                    times.output+=elapsed(t);
                    return false;
                }
                if(column.last<w)previousColumn.inspect(pixels,2*n,sx+nx-4,sy,8,ny,false);
                if(row.last<h)above.inspect(pixels,2*n,sx,sy+ny-4,nx,8,false);
            }
            write(pixels,2*n,sx,sy,2*x,2*y,nx,ny);
            times.output+=elapsed(t);
        }
        return true;
    };
    const bool shortMotion=n==320 && times.maxMotion<=16.f;
    if(!shortMotion)render(48,false);
    else if(!render(useSensorWindow?32:24,true)){++times.retries;render(48,false);}
    times.total=elapsed(start);return times;
}

Timings synthesize(const Bytes& graph,const std::array<Plane,14>& frames,const uint32_t* cfa,float black,Output write,Progress progress,const Bytes* qualification=nullptr){
#ifdef K14_OPTIMIZED
    if(graph.size()>=4 && std::memcmp(graph.data(),"K14N",4)==0)
        return synthesizeWith<NCModel>(graph,frames,cfa,black,write,progress,qualification);
#endif
    return synthesizeWith<Model>(graph,frames,cfa,black,write,progress);
}
struct Mapping {
    void* ptr=MAP_FAILED; size_t bytes=0;
    void openFile(const std::string& path,size_t length,bool create) {
        int fd=open(path.c_str(),create?(O_CREAT|O_TRUNC|O_RDWR):O_RDONLY,0600);
        require(fd>=0,"cannot open mosaic");
        struct stat st{};
        bool good=create ? ftruncate(fd,length)==0 : fstat(fd,&st)==0 && st.st_size==static_cast<off_t>(length);
        if(good)ptr=mmap(nullptr,length,create?PROT_READ|PROT_WRITE:PROT_READ,MAP_SHARED,fd,0);
        close(fd); bytes=length;
        require(ptr!=MAP_FAILED,"invalid or unavailable mosaic");
    }
    ~Mapping(){if(ptr!=MAP_FAILED)munmap(ptr,bytes);}
    Mapping()=default; Mapping(const Mapping&)=delete; Mapping& operator=(const Mapping&)=delete;
};
}
#ifndef K14_JNI
int main(int argc,char**argv){
    try{
        require(argc==5 || argc==6,"usage: full graph width height output-camera-linear-interleaved-f32 [fine|large-motion|long-pan]");
        const std::string scene=argc==6?argv[5]:"standard";
        require(scene=="standard" || scene=="fine" || scene=="large-motion" || scene=="long-pan","unknown test scene");
        const int w=std::atoi(argv[2]),h=std::atoi(argv[3]);require(w>=32 && h>=32 && int64_t(w)*h<=16000000,"fixture size");
        const uint32_t cfa[]={0,1,1,2};
        auto generate=Clock::now();
        std::array<std::vector<float>,14> source;
        std::array<k14::Plane,14> frames;
        for(int k=0;k<14;k++){
            auto& plane=source[k];plane.resize(size_t(w)*h);
            float dx=k?((k*17)%21-10)*.39f:0,dy=k?((k*13)%17-8)*.49f:0;
            if(scene=="large-motion"){dx*=3;dy*=3;}
            if(scene=="long-pan"){dx*=8;dy*=8;}
            std::vector<float> wave(w),vertical(h);
            for(int x=0;x<w;x++)wave[x]=.09f*std::sin(.091f*(x-dx))+.035f*std::cos(.024f*(x-dx));
            for(int y=0;y<h;y++)vertical[y]=.08f*std::sin(.083f*(y-dy))+.03f*std::cos(.034f*(y-dy));
            for(int y=0;y<h;y++)for(int x=0;x<w;x++){
                float xx=x-dx, yy=y-dy;
                int code=(int(std::floor((xx+.63f*yy)/37))^int(std::floor((yy-.37f*xx)/43)))&1;
                uint32_t hash=uint32_t(y*w+x)*2654435761u+uint32_t(k)*2246822519u;
                float noise=((hash>>24)-127.5f)*.000012f;
                plane[size_t(y)*w+x]=(.34f+wave[x]+vertical[y]+.08f*code)*(1.f-.09f*cfa[(y%2)*2+x%2])+noise;
                if(scene=="fine"){
                    const float pattern=.08f*std::sin(1.13f*xx+.49f*yy)+.07f*std::cos(1.39f*yy-.21f*xx);
                    const float signal=.07f+wave[x]+vertical[y]+.60f*code+pattern;
                    plane[size_t(y)*w+x]=std::clamp(signal*(1.f-.15f*cfa[(y%2)*2+x%2])+noise,0.f,1.f);
                }
            }
            frames[k]={w,h,plane.data()};
        }
        std::printf("generated_s=%.3f\n",elapsed(generate));std::fflush(stdout);
        k14::Mapping output; output.openFile(argv[4],size_t(w)*h*48,true);
        auto sink=[&](const float* src,int stride,int sx,int sy,int x,int y,int nx,int ny) {
            float* pixels=static_cast<float*>(output.ptr);
            for(int j=0;j<ny;j++)for(int i=0;i<nx;i++)for(int c=0;c<3;c++)
                pixels[3*(size_t(y+j)*w*2+x+i)+c]=src[c*stride*stride+(sy+j)*stride+sx+i];
        };
        auto t=k14::synthesize(load(argv[1],32<<20),frames,cfa,.00015f,sink,[](int done,int total){
            if(done%10==0){std::printf("tiles %d/%d\n",done,total);std::fflush(stdout);}
        });
        auto flush=Clock::now();require(msync(output.ptr,output.bytes,MS_SYNC)==0,"failed to flush output");
        auto fsyncSeconds=elapsed(flush);
        std::printf("{\"frames\":14,\"width\":%d,\"height\":%d,\"outWidth\":%d,\"outHeight\":%d,\"tiles\":%d,\"halo\":%d,\"seam_retries\":%d,\"setup\":%.6f,\"registration\":%.6f,\"pack\":%.6f,\"inference\":%.6f,\"output\":%.6f,\"flush\":%.6f,\"total\":%.6f}\n",
            w,h,2*w,2*h,t.count,t.halo,t.retries,t.setup,t.registration,t.pack,t.inference,t.output,fsyncSeconds,t.total+fsyncSeconds);
    }catch(const std::exception&e){std::fprintf(stderr,"%s\n",e.what());return 1;}
}
#endif
