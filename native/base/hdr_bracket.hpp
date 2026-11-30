// Combine three native Bayer samples of the same nominal exposure before
// cross-exposure fusion. Integer parity is preserved by warping each CFA lattice.
#pragma once
namespace bracket {
using Plane=std::vector<float>;
inline Plane load(const std::string& path,int w,int h){
    Plane p(size_t(w)*h);std::ifstream in(path,std::ios::binary);
    check(bool(in.read(reinterpret_cast<char*>(p.data()),p.size()*sizeof(float)))&&in.peek()==EOF,"HDR 原始平面不完整");return p;
}
struct Guide{
    int w,h;Plane v;float scale;
    Guide(const Plane& raw,int width,int height,const int* cfa,double gain):w(width/4),h(height/4),v(w*h),scale(float(gain)){
        for(int y=0;y<h;y++)for(int x=0;x<w;x++){
            float channels[3]{};
            for(int k=0;k<4;k++)for(int j=0;j<2;j++)for(int i=0;i<2;i++)
                channels[cfa[k]]+=raw[size_t(y*4+j*2+k/2)*width+x*4+i*2+k%2];
            const float r=channels[0]*.25f,g=channels[1]*.125f,b=channels[2]*.25f;
            // A clipped green channel can hide motion while red or blue still has texture.
            v[y*w+x]=float((.5f*std::min({r,g,b})+.125f*r+.25f*g+.125f*b)*gain);
        }
    }
};
struct Offset{float x=0,y=0;};
struct Motion{
    int w,h;std::vector<Offset> offsets;
    Motion(const Guide& a,const Guide& b):w((a.w+7)/8+1),h((a.h+7)/8+1),offsets(w*h){
        const float cap=.075f*a.scale;
        int globalX=0,globalY=0;
        auto globalCost=[&](int dx,int dy){
            double error=0;
            for(int y=5;y<a.h-5;y+=5)for(int x=5;x<a.w-5;x+=5)
                error+=std::min(std::abs(a.v[y*a.w+x]-b.v[(y+dy)*b.w+x+dx]),cap);
            return error;
        };
        double lowest=globalCost(0,0);
        for(int dy=-4;dy<=4;dy++)for(int dx=-4;dx<=4;dx++){
            double error=globalCost(dx,dy);
            if(error<lowest){lowest=error;globalX=dx;globalY=dy;}
        }
        for(int j=0;j<h;j++)for(int i=0;i<w;i++){
            int x=std::clamp(i*8,9,a.w-10),y=std::clamp(j*8,9,a.h-10);
            auto cost=[&](int dx,int dy){
                float total=0;
                for(int u=-4;u<=4;u+=2)for(int v=-4;v<=4;v+=2){
                    float d=a.v[(y+u)*a.w+x+v]-b.v[(y+u+dy)*b.w+x+v+dx];
                    total+=std::min(std::abs(d),cap);
                }return total;
            };
            int bx=globalX,by=globalY;float best=cost(bx,by);
            for(int dy=-4;dy<=4;dy++)for(int dx=-4;dx<=4;dx++){
                float score=cost(dx,dy)+.0015f*a.scale*(std::abs(dx-globalX)+std::abs(dy-globalY));
                if(score<best){bx=dx;by=dy;best=score;}
            }
            float center=cost(bx,by);
            auto refine=[center](float l,float r){
                float d=l+r-2*center;
                return d>.00001f?std::clamp(.5f*(l-r)/d,-.5f,.5f):0.f;
            };
            float fx=refine(cost(bx-1,by),cost(bx+1,by)),fy=refine(cost(bx,by-1),cost(bx,by+1));
            // Verify the proposed subpixel shift against the actual interpolated guide.
            // An exact whole-guide translation need not gain spurious fractional motion.
            int ix=bx+(fx<0?-1:0),iy=by+(fy<0?-1:0);
            float uf=fx<0?fx+1:fx,vf=fy<0?fy+1:fy,sub=0;
            for(int u=-4;u<=4;u+=2)for(int v=-4;v<=4;v+=2){
                const float* row=&b.v[(y+u+iy)*b.w+x+v+ix];
                float p=(1-vf)*(row[0]+uf*(row[1]-row[0]))+vf*(row[b.w]+uf*(row[b.w+1]-row[b.w]));
                sub+=std::min(std::abs(a.v[(y+u)*a.w+x+v]-p),cap);
            }
            if(sub>=center*.97f)fx=fy=0;
            offsets[j*w+i]={4*(bx+fx),4*(by+fy)};
        }
    }
    Offset at(int x,int y)const{
        int i=x/32,j=y/32;float u=(x%32)/32.f,v=(y%32)/32.f;
        int i1=std::min(i+1,w-1),j1=std::min(j+1,h-1);i=std::min(i,w-1);j=std::min(j,h-1);
        const auto a=offsets[j*w+i],b=offsets[j*w+i1],c=offsets[j1*w+i],d=offsets[j1*w+i1];
        return {(1-v)*(a.x+(b.x-a.x)*u)+v*(c.x+(d.x-c.x)*u),(1-v)*(a.y+(b.y-a.y)*u)+v*(c.y+(d.y-c.y)*u)};
    }
};
inline void accumulate(const Plane& anchor,const Plane& peer,int w,int h,const Motion& motion,double gain,
                       Plane& sum,Plane& mass){
    auto aligned=[&](int x,int y,float& value){
        Offset off=motion.at(x,y);float dx=off.x*.5f,dy=off.y*.5f;
        int ix=int(std::floor(dx)),iy=int(std::floor(dy)),sx=x+2*ix,sy=y+2*iy;
        if(sx<0||sx+2>=w||sy<0||sy+2>=h)return false;
        float u=dx-ix,v=dy-iy;
        const float* a=&peer[sy*w+sx];const float* b=a+2*w;
        value=float(gain*((1-v)*(a[0]+(a[2]-a[0])*u)+v*(b[0]+(b[2]-b[0])*u)));
        return true;
    };
    // Estimate the actual dispersion of registered frame differences by signal
    // level. Moving objects must not set the gate for a whole exposure group.
    std::array<Plane,8> residuals;Plane all;
    auto bin=[](float v){return int(std::clamp(v,0.f,.9999f)*8);};
    for(int y=3;y<h-3;y+=7)for(int x=(y%5)+2;x<w-3;x+=9){
        float value,ref=anchor[y*w+x];
        if(ref>.985f || !aligned(x,y,value))continue;
        float error=std::abs(ref-value);residuals[bin(ref)].push_back(error);all.push_back(error);
    }
    auto sigma=[](Plane& samples){
        auto mid=samples.begin()+samples.size()/2;
        std::nth_element(samples.begin(),mid,samples.end());
        return std::clamp(*mid*1.4826f,.0007f,.035f);
    };
    float fallback=all.empty()?.001f:sigma(all);
    std::array<float,8> limits;
    for(int i=0;i<8;i++)limits[i]=residuals[i].size()<16?fallback:sigma(residuals[i]);
    for(int y=0;y<h;y++)for(int x=0;x<w;x++){
        int k=y*w+x;float value;
        if(!aligned(x,y,value))continue;
        float threshold=limits[bin(anchor[k])];
        float d=(value-anchor[k])/threshold;
        float weight=std::max(0.f,1.f-d*d*.0625f);
        weight*=weight;
        sum[k]+=weight*value;mass[k]+=weight;
    }
}
inline Plane merge(const std::string& dir,int first,int w,int h,const int* cfa,const double* exposures){
    auto read=[&](int i){return load(dir+"/"+std::to_string(i)+".f32",w,h);};
    Plane anchor=read(first),sum=anchor,mass(anchor.size(),1.f);
    // RASD Eq. 2: match on linear RAW scaled to the longest exposure, without clipping.
    const double toLongest=*std::max_element(exposures,exposures+9)/exposures[first];
    Guide reference(anchor,w,h,cfa,toLongest);
    for(int n=1;n<3;n++){
        Plane peer=read(first+n);
        double gain=exposures[first]/exposures[first+n];
        Guide g(peer,w,h,cfa,gain*toLongest);
        Motion motion(reference,g);accumulate(anchor,peer,w,h,motion,gain,sum,mass);
    }
    for(size_t i=0;i<sum.size();i++)sum[i]/=mass[i];
    return sum;
}
}
