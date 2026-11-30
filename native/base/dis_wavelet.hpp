// Same-exposure RAW fusion. Flow is estimated on a luminance proxy. All resampling
// and Haar coefficients below operate on one CFA phase at a time.
#pragma once
namespace dis_wavelet {
using bracket::Plane;

inline cv::Mat guide8(const bracket::Guide& guide,float scale){
    cv::Mat image(guide.h,guide.w,CV_8UC1);
    for(int y=0;y<guide.h;++y)for(int x=0;x<guide.w;++x)
        image.at<unsigned char>(y,x)=cv::saturate_cast<unsigned char>(
            220.f*std::sqrt(std::max(0.f,guide.v[y*guide.w+x])*scale));
    return image;
}

inline cv::Mat offsets(const cv::Mat& ref,const cv::Mat& peer){
    auto dis=cv::DISOpticalFlow::create(cv::DISOpticalFlow::PRESET_MEDIUM);
    dis->setFinestScale(0);
    dis->setPatchSize(8);
    dis->setPatchStride(4);
    dis->setGradientDescentIterations(24);
    dis->setUseSpatialPropagation(true);
    dis->setVariationalRefinementIterations(0);
    cv::Mat flow;
    dis->calc(ref,peer,flow);
    return flow;
}

// Orthonormal 2x2 Haar, self-inverse. LL, horizontal, vertical, diagonal.
inline std::array<float,4> haar(const std::array<float,4>& a){
    float top=a[0]+a[1],bottom=a[2]+a[3],dx=a[0]-a[1],dy=a[2]-a[3];
    return {.5f*(top+bottom),.5f*(dx+dy),.5f*(top-bottom),.5f*(dx-dy)};
}

inline bool alignedDelta(const Plane& anchor,const Plane& peer,int w,int h,int x,int y,
                         cv::Vec2f offset,float gain,std::array<float,4>& delta){
    float dx=2*offset[0],dy=2*offset[1]; // guide pixel = four sensor pixels = two phase samples
    if(!std::isfinite(dx)||!std::isfinite(dy)||std::abs(dx)>w/2||std::abs(dy)>h/2)return false;
    int ix=int(std::floor(dx)),iy=int(std::floor(dy));
    float u=dx-ix,v=dy-iy;
    int sx=x+2*ix,sy=y+2*iy;
    if(sx<0||sy<0||sx+4>=w||sy+4>=h)return false;
    for(int k=0;k<4;k++){
        int step=(k/2)*2*w+(k%2)*2;
        const float *p=&peer[sy*w+sx+step];
        float a=p[0]+u*(p[2]-p[0]),b=p[2*w]+u*(p[2*w+2]-p[2*w]);
        delta[k]=gain*(a+v*(b-a))-anchor[y*w+x+step];
    }
    return true;
}

inline void accumulate(const Plane& anchor,const Plane& peer,Plane& sum,int w,int h,const cv::Mat& flow,float gain){
    std::array<Plane,4> samples;
    for(int y=4;y+4<h;y+=28)for(int x=4;x+4<w;x+=28){
        std::array<float,4> d;
        // Rotate the sampled CFA phase so noise calibration includes all channels.
        int phase=(x/28+3*(y/28))%4;
        if(alignedDelta(anchor,peer,w,h,x+phase%2,y+phase/2,flow.at<cv::Vec2f>(y/4,x/4),gain,d)){
            auto sub=haar(d);
            for(int k=0;k<4;k++)samples[k].push_back(std::abs(sub[k]));
        }
    }
    std::array<float,4> variance;
    for(int k=0;k<4;k++){
        auto& s=samples[k];float sigma=.001f;
        if(!s.empty()){
            auto mid=s.begin()+s.size()/2;std::nth_element(s.begin(),mid,s.end());
            sigma=std::clamp(*mid*1.4826f,.0005f,.04f);
        }
        variance[k]=sigma*sigma;
    }
    // Overlapping 16-sensor-pixel blocks, four-pixel overlap. Coefficient
    // disagreement beyond measured noise increases the anchor's Wiener gain.
    for(int by=0;by+3<h;by+=12)for(int bx=0;bx+3<w;bx+=12){
        for(int phase=0;phase<4;phase++){
            std::array<std::array<float,4>,16> bands{};
            bool valid[16]={};std::array<float,4> energy{};int count=0;
            for(int j=0;j<16;j++){
                int x=bx+4*(j%4),y=by+4*(j/4);
                if(x+3>=w||y+3>=h)continue;
                std::array<float,4> delta;
                valid[j]=alignedDelta(anchor,peer,w,h,x+phase%2,y+phase/2,flow.at<cv::Vec2f>(y/4,x/4),gain,delta);
                if(!valid[j])continue;
                bands[j]=haar(delta);count++;
                for(int k=0;k<4;k++)energy[k]+=bands[j][k]*bands[j][k];
            }
            if(!count)continue;
            for(int j=0;j<16;j++)if(valid[j]){
                auto& b=bands[j];
                for(int k=0;k<4;k++){
                    float power=std::max(energy[k]/count,.25f*b[k]*b[k]);
                    b[k]*=std::min(1.f,variance[k]/std::max(variance[k],power));
                }
                int x=bx+4*(j%4),y=by+4*(j/4);
                float wx=((j%4==0&&bx>0)||(j%4==3&&x+3<w))?.5f:1.f;
                float wy=((j/4==0&&by>0)||(j/4==3&&y+3<h))?.5f:1.f;
                auto d=haar(b);
                for(int k=0;k<4;k++){
                    int index=(y+phase/2+2*(k/2))*w+x+phase%2+2*(k%2);
                    sum[index]+=wx*wy*d[k]/3.f;
                }
            }
        }
    }
}

inline Plane merge(const std::string& dir,int first,int w,int h,const int* cfa,const double* exposures){
    auto read=[&](int i){return bracket::load(dir+"/"+std::to_string(i)+".f32",w,h);};
    Plane anchor=read(first),result=anchor;
    bracket::Guide guide(anchor,w,h,cfa,1);
    Plane sample;
    for(size_t i=0;i<guide.v.size();i+=37)sample.push_back(guide.v[i]);
    auto hi=sample.begin()+sample.size()*9/10;
    std::nth_element(sample.begin(),hi,sample.end());
    float scale=1.f/std::max(*hi,.02f);
    auto ref=guide8(guide,scale);
    for(int j=1;j<3;j++){
        float gain=float(exposures[first]/exposures[first+j]);
        Plane peer=read(first+j);
        auto flow=offsets(ref,guide8(bracket::Guide(peer,w,h,cfa,gain),scale));
        accumulate(anchor,peer,result,w,h,flow,gain);
    }
    return result;
}
}
