#pragma once
#include <algorithm>
#include <cmath>
#include <functional>
#include <memory>
#include <stdexcept>
#include <vector>
#include "bayer_phase.hpp"
#include "librtprocess.h"

// librtprocess operates on planar camera-linear floats. The sensor mosaic has
// already been black-level corrected; unit input/output scales preserve that domain.
inline std::unique_ptr<float[]> amazePlanes(const float* mosaic,int w,int h,
        const unsigned (&cfa)[2][2],const std::function<bool(int,int)>& cancelled,
        const std::function<void(int)>& prepareRows = {}){
    const size_t area=size_t(w)*h;
    auto planes=std::unique_ptr<float[]>(new float[3*area]);
    std::vector<const float*> rows(h);
    std::vector<float*> red(h),green(h),blue(h);
    for(int y=0;y<h;y++){
        size_t offset=size_t(y)*w;rows[y]=mosaic+offset;
        red[y]=planes.get()+offset;green[y]=red[y]+area;blue[y]=green[y]+area;
    }
    bool stopped=false;
    auto progress=[&](double v){stopped=stopped||cancelled(int(v*100),100);return stopped;};
    rpError status = RP_NO_ERROR;
    if (prepareRows) {
        // AMaZE uses 160-pixel tiles with 32 pixels of overlap. Keep their global origin.
        constexpr int bandRows = 4 * (160 - 32), halo = 16;
        for (int y = 0, end; y < h; y = end) {
            end = y + bandRows;
            if (h - end < halo) end = h;
            prepareRows(std::min(h, end + halo));
            status = amaze_demosaic(w,h,0,y,w,end-y,rows.data(),red.data(),green.data(),blue.data(),
                                    cfa,progress,1.0,4,1.f,1.f);
            if (status != RP_NO_ERROR || stopped) break;
        }
        if (status == RP_NO_ERROR && !stopped)
            status = bayerborder_demosaic(w,h,3,rows.data(),red.data(),green.data(),blue.data(),cfa);
    } else {
        status = amaze_demosaic(w,h,0,0,w,h,rows.data(),red.data(),green.data(),blue.data(),
                               cfa,progress,1.0,0,1.f,1.f);
    }
    if(stopped)throw std::runtime_error("Cancelled RAW decode");
    if(status!=RP_NO_ERROR)throw std::runtime_error("AMaZE demosaicing failed");
    return planes;
}

inline std::vector<float> amazeCameraRgb(const std::vector<float>& mosaic,int width,int height,
        int redX,int redY,const std::function<bool(int,int)>& cancelled){
    // The upstream tile border reflects 16 pixels; also complete the last CFA cell.
    const int w=std::max(64,(width+1)&~1), h=std::max(64,(height+1)&~1);
    const size_t area=size_t(w)*h;
    std::vector<float> padded;
    if(w!=width||h!=height){
        padded.resize(area);
        for(int y=0;y<h;y++)for(int x=0;x<w;x++)
            padded[size_t(y)*w+x]=mosaic[size_t(neural::reflect(y,height))*width+neural::reflect(x,width)];
    }
    const float* source=padded.empty()?mosaic.data():padded.data();
    unsigned cfa[2][2];
    for(int y=0;y<2;y++)for(int x=0;x<2;x++)cfa[y][x]=neural::channel(x,y,redX,redY);
    auto planes=amazePlanes(source,w,h,cfa,cancelled);
    std::vector<float> rgb(size_t(width)*height*3);
    for(int y=0;y<height;y++)for(int x=0;x<width;x++){
        const size_t at=(size_t(y)*width+x)*3;
        size_t k=size_t(y)*w+x;
        rgb[at]=planes[k];rgb[at+1]=planes[area+k];rgb[at+2]=planes[2*area+k];
        // The measured CFA sample is authoritative, including below-black and HDR values.
        rgb[at+cfa[y&1][x&1]]=mosaic[size_t(y)*width+x];
        if(!std::isfinite(rgb[at])||!std::isfinite(rgb[at+1])||!std::isfinite(rgb[at+2]))
            throw std::runtime_error("Nonfinite AMaZE output");
    }
    return rgb;
}
