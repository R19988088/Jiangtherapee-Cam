// Included after Raw in prism.cpp. Row coordinates and operator order follow Raw::sample.
#pragma once
struct MosaicRows {
    struct Tap { int lo, hi; float fraction; };
    struct Map {
        const Gain* gain;
        int start, end;
        std::vector<Tap> x;
    };
    Raw& raw;
    bool simpleBlack;
    std::vector<Map> maps;
    static Tap tap(int sensor, int extent, int count, double origin, double step) {
        double f=std::clamp(((sensor+.5)/extent-origin)/step,0.,double(count-1));
        int i=int(f);
        return {i,std::min(i+1,count-1),float(f-i)};
    }
    explicit MosaicRows(Raw& src):raw(src) {
        const auto& l=raw.lib.imgdata.color.dng_levels;
        int bw=int(l.dng_fcblack[5]);
        simpleBlack=(bw>=0 && bw<=2 && !raw.lib.get_internal_data_pointer()->internal_output_params.fuji_width);
        for(const Gain& g:raw.gains) {
            // Irregular metadata uses the decoder's general scalar implementation.
            if(g.cp>32768 || g.rp>32768 || g.left<0 || g.top<0 || !std::isfinite(g.ox) || !std::isfinite(g.oy)){
                simpleBlack=false;break;
            }
            int begin=std::max(g.left,raw.left),end=std::min(g.right,raw.left+raw.w);
            if(begin>=end)continue;
            begin+=(g.cp-(begin-g.left)%g.cp)%g.cp;
            if(begin>=end)continue;
            Map m{&g,begin-raw.left,end-raw.left,{}};
            for(int x=m.start;x<m.end;x+=g.cp)m.x.push_back(tap(x+raw.left,raw.rw,g.w,g.ox,g.sx));
            maps.push_back(std::move(m));
        }
    }
    void read(int y,float* out)const{
        if(!simpleBlack || !raw.normalized.empty()){
            for(int x=0;x<raw.w;x++)out[x]=raw.sample(y,x);
            return;
        }
        auto& data=raw.lib.imgdata;
        const auto& l=data.color.dng_levels;
        int yy=y+raw.top,bh=int(l.dng_fcblack[4]),bw=int(l.dng_fcblack[5]);
        float black[2],range[2];
        for(int site=0;site<2;site++){
            int xx=raw.left+site,c=raw.lib.COLOR(yy,xx);
            black[site]=l.dng_fblack+l.dng_fcblack[c];
            if(bh>0 && bw>0 && 6+int64_t(bh)*bw<LIBRAW_CBLACK_SIZE)
                black[site]+=l.dng_fcblack[6+(yy%bh)*bw+xx%bw];
            range[site]=float(l.dng_whitelevel[0])-black[site];
            if(!(range[site]>0))throw std::runtime_error("Invalid per-file black/white levels");
        }
        const auto* row=data.rawdata.raw_image+size_t(yy)*(data.sizes.raw_pitch/2)+raw.left;
        for(int x=0;x<raw.w;x++)out[x]=(row[x]-black[x&1])/range[x&1];
        for(const Map& m:maps){
            const Gain& g=*m.gain;
            if(yy<g.top || yy>=g.bottom || (yy-g.top)%g.rp)continue;
            Tap t=tap(yy,raw.rh,g.h,g.oy,g.sy);
            const float* top=g.data.data()+size_t(t.lo)*g.w;
            const float* bottom=g.data.data()+size_t(t.hi)*g.w;
            size_t i=0;
            for(int x=m.start;x<m.end;x+=g.cp,i++){
                const Tap& u=m.x[i];float a=u.fraction,b=t.fraction;
                out[x]*=((1-a)*top[u.lo]+a*top[u.hi])*(1-b)+((1-a)*bottom[u.lo]+a*bottom[u.hi])*b;
            }
        }
    }
};
