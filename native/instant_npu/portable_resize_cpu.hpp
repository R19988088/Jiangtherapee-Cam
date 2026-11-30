#pragma once
#include "portable_image_cpu.hpp"
#include <array>
#include <cmath>
namespace leicaimg {
struct CubicAxis{std::array<int,4> index;std::array<float,4> weight;};
inline float cubic(float x){float xx=x*x,xxx=xx*x;return x<=1.f?1.f-2.25f*xx+1.25f*xxx:3.f+(-6.f*x)-(-3.75f*xx)+(-.75f*xxx);}
inline std::vector<CubicAxis> axis(int source,int target){
 std::vector<CubicAxis> result(target);float scale=float(source)/float(target);
 for(int p=0;p<target;p++){
  float coordinate=(float(p)+.5f)*scale-.5f;int start=int(std::floor(coordinate))-1;
  float x=coordinate-float(start);auto&v=result[p];v.weight[0]=cubic(x);v.weight[1]=cubic(x-1.f);v.weight[2]=cubic(2.f-x);v.weight[3]=1.f-v.weight[0]-v.weight[1]-v.weight[2];
  for(int k=0;k<4;k++)v.index[k]=std::max(0,std::min(source-1,start+k));
 }return result;
}
inline std::vector<uint8_t> segmentation_input(const std::vector<uint8_t>&rgb){
 auto horizontal=axis(4096,768),vertical=axis(3072,768);std::vector<uint8_t> result(768u*768u*3u);
 for(int y=0;y<768;y++)for(int x=0;x<768;x++)for(int ch=0;ch<3;ch++){
  float temp[4];auto&a=horizontal[x];auto&b=vertical[y];
  for(int row=0;row<4;row++){
   float value=float(rgb[(size_t(b.index[row])*4096+a.index[0])*3+2-ch])*a.weight[0];
   for(int k=1;k<4;k++)value+=float(rgb[(size_t(b.index[row])*4096+a.index[k])*3+2-ch])*a.weight[k];
   temp[row]=value;
  }
  float value=temp[0]*b.weight[0];for(int k=1;k<4;k++)value+=temp[k]*b.weight[k];
  result[(size_t(y)*768+x)*3+ch]=uint8_t(std::max(0.f,std::min(255.f,value)));
 }return result;
}
inline int reflect(int i,int n){if(i<0)return -i-1;if(i>=n)return 2*n-i-1;return i;}
inline std::vector<uint8_t> style_input(const std::vector<uint8_t>&rgb,const std::vector<uint8_t>&mask){
 std::vector<uint8_t> small(1024u*768u*3u),expanded(1024u*768u),result(1120u*864u*4u);
 for(int y=0;y<768;y++)for(int x=0;x<1024;x++)for(int ch=0;ch<3;ch++){
  unsigned sum=0;for(int ry=0;ry<4;ry++)for(int rx=0;rx<4;rx++)sum+=rgb[(size_t(y*4+ry)*4096+x*4+rx)*3+ch];
  unsigned q=sum>>4,r=sum&15;if(r>8||(r==8&&(q&1)))q++;small[(size_t(y)*1024+x)*3+ch]=uint8_t(q);
 }
 for(int y=0;y<768;y++)for(int group=0;group<256;group++){
  unsigned a=mask[size_t(y)*768+group*3],b=mask[size_t(y)*768+group*3+1],c=mask[size_t(y)*768+group*3+2];size_t d=size_t(y)*1024+group*4;
  expanded[d]=a;expanded[d+1]=(a+2*b+1)/3;expanded[d+2]=(2*b+c+1)/3;expanded[d+3]=c;
 }
 for(int y=0;y<864;y++)for(int x=0;x<1120;x++){
  size_t src=(size_t(reflect(y-48,768))*1024+reflect(x-48,1024))*3,d=(size_t(y)*1120+x)*4;
  memcpy(result.data()+d,small.data()+src,3);result[d+3]=(y>=48&&y<816&&x>=48&&x<1072)?expanded[size_t(y-48)*1024+x-48]:0;
 }return result;
}
}
