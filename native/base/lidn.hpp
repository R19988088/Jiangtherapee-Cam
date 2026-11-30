#pragma once
#include "bayer_phase.hpp"
#include <net.h>
#include <algorithm>
#include <cmath>
#include <functional>
#include <stdexcept>
#include <vector>

namespace neural {
// Coordinates are in packed RGGB cells. The publisher orders the two greens as
// bottom-left, top-right. The learned reconstruction copies observed CFA sites.
class LidnMosaic {
    const std::vector<float>& raw;
    int w,h,rx,ry;
public:
    int cols,rows;
    LidnMosaic(const std::vector<float>& src,int width,int height,int redX,int redY)
        :raw(src),w(width),h(height),rx(redX),ry(redY),cols((w+rx+1)/2),rows((h+ry+1)/2){}
    void pack(ncnn::Mat& dst,int x0,int y0,int dx,int dy,int nx,int ny) const{
        std::vector<int> xs(nx*2);
        for(int i=0;i<nx*2;i++)xs[i]=reflect(2*x0+i-rx,w);
        for(int j=0;j<ny;j++){
            auto a=raw.data()+size_t(reflect(2*(y0+j)-ry,h))*w;
            auto b=raw.data()+size_t(reflect(2*(y0+j)+1-ry,h))*w;
            float* r=dst.channel(0).row(dy+j)+dx;float* g1=dst.channel(1).row(dy+j)+dx;
            float* g2=dst.channel(2).row(dy+j)+dx;float* blue=dst.channel(3).row(dy+j)+dx;
            for(int i=0;i<nx;i++){
                r[i]=255*a[xs[2*i]];g1[i]=255*b[xs[2*i]];g2[i]=255*a[xs[2*i+1]];blue[i]=255*b[xs[2*i+1]];
            }
        }
    }
    // Construct one image-level attention input. Whole small frames are used directly.
    // On large frames sample intact 16x16-cell neighborhoods across the sensor.
    ncnn::Mat overview() const{
        const int ow=std::min(cols,256),oh=std::min(rows,192);
        ncnn::Mat input(ow,oh,4);if(input.empty())throw std::bad_alloc();
        for(int y=0;y<oh;y+=16)for(int x=0;x<ow;x+=16){
            int nx=std::min(16,ow-x),ny=std::min(16,oh-y);
            int sx=ow==cols?x:std::min(cols-nx,int((x+.5*nx)*cols/ow)-nx/2);
            int sy=oh==rows?y:std::min(rows-ny,int((y+.5*ny)*rows/oh)-ny/2);
            pack(input,sx,sy,x,y,nx,ny);
        }
        return input;
    }
    void unpack(const ncnn::Mat& detail,int x0,int y0,int x,int y,int nx,int ny,std::vector<float>& rgb)const{
        int xmin=std::max(0,2*x-rx),xend=std::min(w,2*(x+nx)-rx);
        int ymin=std::max(0,2*y-ry),yend=std::min(h,2*(y+ny)-ry);
        const float* planes[12];for(int i=0;i<12;i++)planes[i]=detail.channel(i);
        for(int j=ymin;j<yend;j++){
            float* out=rgb.data()+3*(size_t(j)*w+xmin);
            int row=(j+ry)/2-y0;
            for(int i=xmin;i<xend;i++){
                int col=(i+rx)/2-x0,k=row*detail.w+col;
                int p=2*((j+ry)&1)+((i+rx)&1),sensor=p==0?0:p==3?2:1;
                for(int c=0;c<3;c++){
                    float v=c==sensor?raw[size_t(j)*w+i]:planes[4*c+p][k]*(1.f/255);
                    if(!std::isfinite(v))throw std::runtime_error("Nonfinite LIDN output");
                    *out++=v;
                }
            }
        }
    }
};
inline std::vector<float> lidnTiles(ncnn::Net& net,const std::vector<float>& raw,int w,int h,int rx,int ry,
        int stepX,int stepY,const std::function<bool(int,int)>& cancel){
    LidnMosaic m(raw,w,h,rx,ry);
    constexpr int halo=12;
    std::vector<float> rgb(size_t(w)*h*3);
    const char* gates[]={"63","88","107"};ncnn::Mat weights[3];
    bool single=m.cols<=stepX&&m.rows<=stepY;
    if(!single){
        auto input=m.overview();auto ex=net.create_extractor();
        if(ex.input("in0",input))throw std::runtime_error("LIDN overview input");
        for(int i=0;i<3;i++)if(ex.extract(gates[i],weights[i])||weights[i].total()!=32)
            throw std::runtime_error("LIDN global attention");
    }
    int idx=0,total=((m.cols+stepX-1)/stepX)*((m.rows+stepY-1)/stepY);
    for(int y=0;y<m.rows;y+=stepY)for(int x=0;x<m.cols;x+=stepX){
        if(cancel(idx++,total))throw std::runtime_error("Cancelled RAW decode");
        int nx=std::min(stepX,m.cols-x),ny=std::min(stepY,m.rows-y);
        int x0=std::max(0,x-halo),y0=std::max(0,y-halo);
        int tw=std::min(m.cols,x+nx+halo)-x0,th=std::min(m.rows,y+ny+halo)-y0;
        ncnn::Mat input(tw,th,4),result;if(input.empty())throw std::bad_alloc();
        m.pack(input,x0,y0,0,0,tw,th);auto ex=net.create_extractor();
        if(ex.input("in0",input))throw std::runtime_error("LIDN input");
        if(!single)for(int i=0;i<3;i++)if(ex.input(gates[i],weights[i]))throw std::runtime_error("LIDN attention input");
        if(ex.extract("111",result)||result.w!=tw||result.h!=th||result.c!=12||result.elempack!=1||result.elemsize!=4)
            throw std::runtime_error("LIDN reconstruction");
        m.unpack(result,x0,y0,x,y,nx,ny,rgb);
    }
    return rgb;
}
}
