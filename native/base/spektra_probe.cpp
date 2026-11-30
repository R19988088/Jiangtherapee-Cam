#include "spektra.h"
#include <vector>
#include <cstdio>
#include <cmath>
#include <chrono>
int main(int argc,char**argv){
 if(argc!=2)return 2;spk_engine*e=nullptr;spk_status s=spk_engine_create(argv[1],&e);
 if(s){fprintf(stderr,"create: %s\n",spk_last_error_message());return 3;}
 spk_params p;spk_default_params(&p);p.film_profile="kodak_portra_400";p.print_profile="kodak_portra_endura";p.auto_exposure=0;p.grain_active=0;p.halation_active=0;p.output_color_space=SPK_CS_PROPHOTO;p.output_cctf_encoding=0;
 const int n=96;std::vector<float>x(n*n*3);for(int y=0;y<n;y++)for(int xx=0;xx<n;xx++){size_t i=(y*n+xx)*3;x[i]=.005f+xx/95.f*.7f;x[i+1]=.005f+y/95.f*.7f;x[i+2]=.18f;}
 spk_image in{x.data(),n,n,SPK_CS_PROPHOTO};bool valid=true;
 for(int pass=0;pass<2;pass++){
  p.scan_film=pass;spk_image out{};auto start=std::chrono::steady_clock::now();s=spk_simulate(e,&in,&p,&out);double ms=std::chrono::duration<double,std::milli>(std::chrono::steady_clock::now()-start).count();
  if(s){fprintf(stderr,"render: %s\n",spk_last_error_message());spk_engine_destroy(e);return 4;}
  double sum=0;float low=1e9f,high=-1e9f;for(int i=0;i<out.width*out.height*3;i++){float v=out.data[i];valid&=std::isfinite(v);sum+=v;low=fminf(low,v);high=fmaxf(high,v);}
  printf("{\"route\":\"%s\",\"width\":%d,\"height\":%d,\"ms\":%.4f,\"finite\":%s,\"min\":%.8g,\"max\":%.8g,\"mean\":%.8g}\n",pass?"scan_film":"negative_print_scan",out.width,out.height,ms,valid?"true":"false",low,high,sum/(out.width*out.height*3));fflush(stdout);spk_image_free(&out);
 }
 spk_engine_destroy(e);return valid?0:5;
}
