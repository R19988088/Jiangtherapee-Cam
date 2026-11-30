#pragma once
#include "bayer_phase.hpp"
#include <net.h>
#include <algorithm>
#include <cmath>
#include <functional>
#include <stdexcept>
#include <vector>

namespace neural {
// The 23 packed-pixel receptive radius follows the initial convolution, four
// dense convolutions, eight two-convolution blocks and two final convolutions.
inline std::vector<float> lcnnTiles(ncnn::Net& net,const std::vector<float>& raw,
        int width,int height,int redX,int redY,int tw,int th,
        const std::function<bool(int,int)>& cancel) {
    constexpr int halo=23;
    const int left=2*halo+(1^redX),top=2*halo+redY;
    const int stepX=2*(tw-2*halo-1),stepY=2*(th-2*halo-1);
    if(stepX<=0||stepY<=0)throw std::invalid_argument("LCNN tile too small");
    std::vector<float> rgb(size_t(width)*height*3);
    std::vector<int> xs(2*tw);
    const int count=((width+stepX-1)/stepX)*((height+stepY-1)/stepY);
    int index=0;
    for(int y=0;y<height;y+=stepY)for(int x=0;x<width;x+=stepX){
        if(cancel(index++,count))throw std::runtime_error("Cancelled RAW decode");
        // Trim the final partial tile, retaining a full halo and an aligned shape.
        const int nx=std::min(stepX,width-x),ny=std::min(stepY,height-y);
        const int w=std::min(tw,((nx+2*left+15)/16)*8);
        const int h=std::min(th,((ny+2*top+15)/16)*8);
        ncnn::Mat input(w,h,4),residual;
        if(input.empty())throw std::bad_alloc();
        for(int i=0;i<2*w;i++)xs[i]=reflect(x-left+i,width);
        for(int j=0;j<h;j++){
            auto row0=raw.data()+size_t(reflect(y-top+2*j,height))*width;
            auto row1=raw.data()+size_t(reflect(y-top+2*j+1,height))*width;
            float* g1=input.channel(0).row(j);float* b=input.channel(1).row(j);
            float* r=input.channel(2).row(j);float* g2=input.channel(3).row(j);
            for(int i=0;i<w;i++){
                g1[i]=row0[xs[2*i]];b[i]=row1[xs[2*i]];r[i]=row0[xs[2*i+1]];g2[i]=row1[xs[2*i+1]];
            }
        }
        auto ex=net.create_extractor();
        if(ex.input("v0",input)||ex.extract("v37",residual)||residual.w!=w||residual.h!=h||
                residual.c!=12||residual.elempack!=1||residual.elemsize!=4)
            throw std::runtime_error("LCNN device inference failed");
        const float *base[4],*detail[12];
        for(int c=0;c<4;c++)base[c]=input.channel(c);
        for(int c=0;c<12;c++)detail[c]=residual.channel(c);
        for(int j=0;j<ny;j++){
            float* dst=rgb.data()+3*(size_t(y+j)*width+x);
            for(int i=0;i<nx;i++){
                const int col=i+left,row=j+top,k=(row/2)*w+col/2,phase=2*(col&1)+(row&1);
                float r=base[2][k]+detail[phase][k];
                float g=base[phase<2?0:3][k]+detail[4+phase][k];
                float b=base[1][k]+detail[8+phase][k];
                if(!std::isfinite(r)||!std::isfinite(g)||!std::isfinite(b))
                    throw std::runtime_error("Nonfinite LCNN RAW");
                *dst++=r;*dst++=g;*dst++=b;
            }
        }
    }
    return rgb;
}
}