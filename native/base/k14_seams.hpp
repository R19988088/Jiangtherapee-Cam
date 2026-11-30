#pragma once

// Preserve eight output columns or rows surrounding each cut. The neighbouring
// tile evaluates these same sensor coordinates independently before publication.
struct SeamStrip {
    std::vector<float> samples;
    bool inspect(const float* tile,int stride,int x,int y,int width,int height,bool compare){
        const size_t count=size_t(width)*height*3;
        if(!compare)samples.resize(count);
        if(samples.size()!=count)return false;
        size_t pos=0;
        for(int c=0;c<3;c++)for(int j=0;j<height;j++){
            const float* src=tile+(c*stride+y+j)*stride+x;
            if(compare){
                for(int i=0;i<width;i++)if(!(std::abs(src[i]-samples[pos+i])<1e-4f))return false;
            }else std::memcpy(samples.data()+pos,src,width*sizeof(float));
            pos+=width;
        }
        return true;
    }
};
