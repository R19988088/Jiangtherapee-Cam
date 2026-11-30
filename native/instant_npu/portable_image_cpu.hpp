#pragma once
#include <algorithm>
#include <cstdint>
#include <cstdio>
#include <cstring>
#include <vector>
namespace leicaimg {
inline uint8_t clip(int x){return uint8_t(std::max(0,std::min(255,x)));}
inline bool read(const char*path,std::vector<uint8_t>& v,size_t n){v.resize(n);FILE*f=fopen(path,"rb");if(!f)return false;bool ok=fread(v.data(),1,n,f)==n&&fgetc(f)==EOF;fclose(f);return ok;}
inline bool write(const char*path,const std::vector<uint8_t>&v){FILE*f=fopen(path,"wb");if(!f)return false;bool ok=fwrite(v.data(),1,v.size(),f)==v.size();if(fclose(f))ok=false;return ok;}
inline std::vector<uint8_t> decode(const std::vector<uint8_t>&nv,int width,int height){
 std::vector<uint8_t> rgb(size_t(width)*height*3);size_t n=size_t(width)*height;
 for(int y=0;y<height;y++)for(int x=0;x<width;x++){
  int yy=nv[size_t(y)*width+x];size_t uv=n+size_t(y/2)*width+(x&~1);int u=nv[uv]-128,v=nv[uv+1]-128;size_t o=(size_t(y)*width+x)*3;
  rgb[o]=clip(yy+((180*v+116)>>7));rgb[o+1]=clip(yy+((-91*v-44*u+102)>>7));rgb[o+2]=clip(yy+((227*u+120)>>7));
 }return rgb;
}
inline std::vector<uint8_t> encode(const std::vector<uint8_t>&rgb,int width,int height){
 size_t n=size_t(width)*height;std::vector<uint8_t>nv(n*3/2);
 for(size_t i=0;i<n;i++){int r=rgb[i*3],g=rgb[i*3+1],b=rgb[i*3+2];nv[i]=clip((77*r+150*g+29*b+128)>>8);}
 for(int y=0;y<height;y+=2)for(int x=0;x<width;x+=2){
  size_t p=(size_t(y)*width+x)*3;int r=rgb[p],g=rgb[p+1],b=rgb[p+2];size_t o=n+size_t(y/2)*width+x;
  // Positive half-scale term saturates at 32767 before the signed terms.
  // This is observable only on certain exact half-code cases with B/R==255.
  nv[o]=clip((-43*r-85*g+128*b+32896-int(b==255))>>8);
  nv[o+1]=clip((128*r-107*g-21*b+32896-int(r==255))>>8);
 }return nv;
}
inline void colorfix_input(std::vector<uint8_t>&input,const std::vector<uint8_t>&rgb,const std::vector<uint8_t>&style,unsigned tile){
 std::fill(input.begin(),input.end(),0);int x0=int(tile%8)*512-16,y0=int(tile/8)*512-16;
 for(int y=0;y<544;y++)for(int x=0;x<544;x++){
  int xx=x0+x,yy=y0+y;if(xx<0||xx>=4096||yy<0||yy>=3072)continue;
  size_t d=(size_t(y)*544+x)*6,s=(size_t(yy/4+48)*1120+xx/4+48)*3,r=(size_t(yy)*4096+xx)*3;
  memcpy(input.data()+d,style.data()+s,3);memcpy(input.data()+d+3,rgb.data()+r,3);
 }
}
inline void colorfix_stitch(std::vector<uint8_t>&rgb,const std::vector<uint8_t>&tile,unsigned index){
 unsigned x=(index%8)*512,y=(index/8)*512;
 for(unsigned row=0;row<512;row++)memcpy(rgb.data()+((size_t(y+row)*4096+x)*3),tile.data()+((size_t(row+16)*544+16)*3),512*3);
}
}
