#pragma once
#include <algorithm>
#include <cmath>
#include <functional>
#include <stdexcept>
#include <vector>
#include "bayer_phase.hpp"
#include "librtprocess.h"

// librtprocess operates on planar camera-linear floats. The sensor mosaic has
// already been black-level corrected; unit input/output scales preserve that domain.
inline std::vector<float> amazeCameraRgb(const std::vector<float>& mosaic,int width,int height,
        int redX,int redY,const std::function<bool(int,int)>& cancelled){
    // The upstream tile border reflects 16 pixels; also complete the last CFA cell.
    const int w=std::max(64,(width+1)&~1), h=std::max(64,(height+1)&~1);
    const size_t area=size_t(w)*h;
    std::vector<const float*> rows(h);
    std::vector<float> padded;
    if(w!=width||h!=height){
        padded.resize(area);
        for(int y=0;y<h;y++)for(int x=0;x<w;x++)
            padded[size_t(y)*w+x]=mosaic[size_t(neural::reflect(y,height))*width+neural::reflect(x,width)];
    }
    const float* source=padded.empty()?mosaic.data():padded.data();
    std::vector<float> planes(3*area);
    std::vector<float*> red(h),green(h),blue(h);
    for(int y=0;y<h;y++){
        size_t offset=size_t(y)*w;rows[y]=source+offset;
        red[y]=planes.data()+offset;green[y]=red[y]+area;blue[y]=green[y]+area;
    }
    unsigned cfa[2][2];
    for(int y=0;y<2;y++)for(int x=0;x<2;x++)cfa[y][x]=neural::channel(x,y,redX,redY);
    bool stopped=false;
    auto progress=[&](double v){stopped=stopped||cancelled(int(v*100),100);return stopped;};
    const auto status=amaze_demosaic(w,h,0,0,w,h,rows.data(),red.data(),green.data(),blue.data(),
                                      cfa,progress,1.0,0,1.f,1.f);
    if(stopped)throw std::runtime_error("Cancelled RAW decode");
    if(status!=RP_NO_ERROR)throw std::runtime_error("AMaZE demosaicing failed");
    std::vector<float> rgb(size_t(width)*height*3);
    for(int y=0;y<height;y++)for(int x=0;x<width;x++){
        const size_t at=(size_t(y)*width+x)*3;
        rgb[at]=red[y][x];rgb[at+1]=green[y][x];rgb[at+2]=blue[y][x];
        // The measured CFA sample is authoritative, including below-black and HDR values.
        rgb[at+cfa[y&1][x&1]]=mosaic[size_t(y)*width+x];
        if(!std::isfinite(rgb[at])||!std::isfinite(rgb[at+1])||!std::isfinite(rgb[at+2]))
            throw std::runtime_error("Nonfinite AMaZE output");
    }
    return rgb;
}