// Sensor-linear, planar Bayer input. Coordinates and motion use native sensor pixels.
#pragma once
#include <array>
#include <cmath>
#include <cstdint>
#include <cstring>
#include <algorithm>
#include <stdexcept>
#include <vector>
#include <limits>
namespace k14 {
struct Shift { float x=0,y=0; };
struct Plane {
    int w,h;
    const float* data;
    float operator()(int x,int y)const {return data[y*w+x];}
};
struct Guide {
    int w,h;
    std::vector<float> data;
    float at(int x,int y)const{return data[y*w+x];}
};
inline Guide green(Plane p,const uint32_t* cfa) {
    Guide g{p.w/2,p.h/2,{}}; g.data.resize(size_t(g.w)*g.h);
    int greenSites[2]={},n=0;
    for(int i=0;i<4;i++)if(cfa[i]==1 && n<2)greenSites[n++]=i;
    if(n!=2)throw std::runtime_error("invalid Bayer phase");
    for(int y=0;y<g.h;y++)for(int x=0;x<g.w;x++){
        int a=greenSites[0],b=greenSites[1];
        g.data[y*g.w+x]=.5f*(p(2*x+(a&1),2*y+(a>>1))+p(2*x+(b&1),2*y+(b>>1)));
    }
    return g;
}
inline Guide shrink(const Guide& g) {
    Guide out{g.w/2,g.h/2,{}}; out.data.resize(size_t(out.w)*out.h);
    for(int y=0;y<out.h;y++)for(int x=0;x<out.w;x++)
        out.data[y*out.w+x]=.25f*(g.at(2*x,2*y)+g.at(2*x+1,2*y)+g.at(2*x,2*y+1)+g.at(2*x+1,2*y+1));
    return out;
}
inline float score(const Guide&a,const Guide&b,int x,int y,int dx,int dy,int radius,int step) {
    double s=0;
    for(int j=-radius;j<=radius;j+=step)for(int i=-radius;i<=radius;i+=step){
        const float e=a.at(x+i,y+j)-b.at(x+i+dx,y+j+dy);
        s+=std::min(std::abs(e),.12f);
    }
    return float(s);
}
inline float parabola(float left,float center,float right) {
    float curvature=left+right-2*center;
    return curvature>1.e-10f?std::clamp(.5f*(left-right)/curvature,-.5f,.5f):0.f;
}
inline Shift fit(const Guide&a,const Guide&b,int x,int y,Shift prediction,int search,int rad,int step) {
    int cx=std::lround(prediction.x),cy=std::lround(prediction.y);
    const int margin=rad+search+std::max(std::abs(cx),std::abs(cy))+2;
    if(2*margin>=std::min(a.w,a.h))return prediction;
    x=std::clamp(x,margin,a.w-1-margin); y=std::clamp(y,margin,a.h-1-margin);
    int bx=cx,by=cy;float best=score(a,b,x,y,cx,cy,rad,step);
    for(int j=-search;j<=search;j++)for(int i=-search;i<=search;i++){
        float value=score(a,b,x,y,cx+i,cy+j,rad,step);
        if(value<best){best=value;bx=cx+i;by=cy+j;}
    }
    float sx=parabola(score(a,b,x,y,bx-1,by,rad,step),best,score(a,b,x,y,bx+1,by,rad,step));
    float sy=parabola(score(a,b,x,y,bx,by-1,rad,step),best,score(a,b,x,y,bx,by+1,rad,step));
    return {bx+sx,by+sy};
}
inline Shift refine(const Guide& ref,const Guide& src,int x,int y,Shift initial){
    constexpr int radius=7;
    int guard=radius+int(std::ceil(std::max(std::abs(initial.x),std::abs(initial.y))))+4;
    if(guard*2>=std::min(ref.w,ref.h))return initial;
    x=std::clamp(x,guard,ref.w-guard-1);y=std::clamp(y,guard,ref.h-guard-1);
    Shift s=initial;
    for(int iteration=0;iteration<4;iteration++){
        int ox=int(std::floor(s.x)),oy=int(std::floor(s.y));float u=s.x-ox,v=s.y-oy;
        double xx=0,xy=0,yy=0,ex=0,ey=0;
        for(int j=-radius;j<=radius;j+=2)for(int i=-radius;i<=radius;i+=2){
            int ax=x+i+ox,ay=y+j+oy;
            float a=src.at(ax,ay),b=src.at(ax+1,ay),c=src.at(ax,ay+1),d=src.at(ax+1,ay+1);
            float gx=(1-v)*(b-a)+v*(d-c),gy=(1-u)*(c-a)+u*(d-b);
            float e=ref.at(x+i,y+j)-((1-v)*(a+u*(b-a))+v*(c+u*(d-c)));
            float wt=1.f/std::max(1.f,std::abs(e)/.025f);
            xx+=wt*gx*gx;xy+=wt*gx*gy;yy+=wt*gy*gy;ex+=wt*gx*e;ey+=wt*gy*e;
        }
        double det=xx*yy-xy*xy;
        if(det<1.e-12 || det<1.e-4*(xx+yy)*(xx+yy))break;
        float dx=std::clamp(float((yy*ex-xy*ey)/det),-.5f,.5f);
        float dy=std::clamp(float((xx*ey-xy*ex)/det),-.5f,.5f);
        s.x+=dx;s.y+=dy;if(dx*dx+dy*dy<1.e-5f)break;
    }
    return s;
}
struct Field {
    static constexpr int spacing=48;
    int w,h;
    std::vector<Shift> cells;
    Shift sample(int x,int y)const {
        float gx=std::clamp(float(x)/spacing,0.f,float(w-1)),gy=std::clamp(float(y)/spacing,0.f,float(h-1));
        int i=int(gx),j=int(gy),k=std::min(i+1,w-1),l=std::min(j+1,h-1);
        Shift a=cells[j*w+i],b=cells[j*w+k],c=cells[l*w+i],d=cells[l*w+k];
        float u=gx-i,v=gy-j;
        return {(1-v)*(a.x+(b.x-a.x)*u)+v*(c.x+(d.x-c.x)*u),
                (1-v)*(a.y+(b.y-a.y)*u)+v*(c.y+(d.y-c.y)*u)};
    }
};
using Pyramid=std::vector<Guide>;
inline Pyramid pyramid(Plane plane,const uint32_t* cfa) {
    Pyramid p;p.push_back(green(plane,cfa));
    while(std::min(p.back().w,p.back().h)>=96 && p.size()<5)p.push_back(shrink(p.back()));
    return p;
}
inline Field registerFrame(const Pyramid&a,const Pyramid&b,int w,int h) {
    Shift global{};
    for(int l=int(a.size())-1;l>=0;l--){
        const auto&g=a[l];
        std::array<float,9> xs{},ys{};
        for(int i=0;i<9;i++){
            Shift s=fit(g,b[l],g.w*((i%3)+1)/4,g.h*((i/3)+1)/4,global, l==int(a.size())-1?6:2,10,2);
            xs[i]=s.x;ys[i]=s.y;
        }
        std::sort(xs.begin(),xs.end()); std::sort(ys.begin(),ys.end());
        float scale=l?2:1; global={xs[4]*scale,ys[4]*scale};
    }
    Field f{(w-1)/Field::spacing+2,(h-1)/Field::spacing+2,{}};
    f.cells.resize(size_t(f.w)*f.h);
    for(int j=0;j<f.h;j++)for(int i=0;i<f.w;i++){
        int x=i*Field::spacing/2,y=j*Field::spacing/2;
        Shift local=global;
        if(a.size()>1){
            local=fit(a[1],b[1],x/2,y/2,{global.x*.5f,global.y*.5f},2,6,2);
            local={2*local.x,2*local.y};
        }
        local=fit(a[0],b[0],x,y,local,2,6,2);
        local=refine(a[0],b[0],x,y,local);
        f.cells[j*f.w+i]={2*local.x,2*local.y};
    }
    return f;
}
inline int reflect(int x,int length) {
    int period=2*(length-1);x%=period;if(x<0)x+=period;return x<length?x:period-x;
}
// Even integer recentering preserves Bayer phase. Remaining per-pixel motion goes to the K14 network.
inline void pack(Plane p,const Field* field,int left,int top,int n,float* raw,float* flow,bool useSensorWindow) {
    Shift center{};
    if(field && !useSensorWindow){
        center=field->sample(left+n/2,top+n/2);
        const Shift anchor=field->sample(p.w/2,p.h/2);
        if(std::abs(anchor.x-center.x)<=8.f && std::abs(anchor.y-center.y)<=8.f)center=anchor;
    }
    int dx=2*std::lround(center.x*.5f),dy=2*std::lround(center.y*.5f);
    // At an outer cut, include source samples beyond the mapped edge whenever
    // they exist. This prevents artificial frame loss at the boundary of a tile.
    if(left==0)dx=std::max(0,dx-24);
    if(left+n>=p.w)dx=std::min(0,dx+24);
    if(top==0)dy=std::max(0,dy-24);
    if(top+n>=p.h)dy=std::min(0,dy+24);
    // Choose a real Bayer patch at sensor edges. Keep source and reference in the same CFA phase.
    if(p.w>=n)dx=std::clamp((left+dx)/2*2,0,(p.w-n)/2*2)-left;
    if(p.h>=n)dy=std::clamp((top+dy)/2*2,0,(p.h-n)/2*2)-top;
    for(int y=0;y<n;y++){
        const int sourceY=reflect(top+dy+y,p.h);
        if(p.w>=n)std::memcpy(raw+y*n,p.data+size_t(sourceY)*p.w+left+dx,n*sizeof(float));
        else for(int x=0;x<n;x++)raw[y*n+x]=p(reflect(left+dx+x,p.w),sourceY);
    }
    if(!field){std::fill_n(flow,2*n*n,0.f);return;}
    for(int y=0;y<n;y++)for(int x=0;x<n;x++){
        const int q=y*n+x,xx=left+x,yy=top+y;
        Shift shift=field->sample(xx,yy);
        // Form the sample coordinate in sensor space first. This preserves the
        // rounding of a single full-frame evaluation at Bayer phase boundaries.
        shift.x=(float(xx)+shift.x)-float(xx);
        shift.y=(float(yy)+shift.y)-float(yy);
        flow[2*q]=shift.x-dx;flow[2*q+1]=shift.y-dy;
    }
}
}
