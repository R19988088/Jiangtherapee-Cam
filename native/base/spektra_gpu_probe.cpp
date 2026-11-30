#include "spektra.h"
#include <vector>
#include <cstdio>
#include <cmath>
#include <chrono>
#include <algorithm>
int main(int argc,char**argv){
 if(argc!=2)return 2;spk_engine*e=nullptr;if(spk_engine_create(argv[1],&e)!=SPK_OK)return 3;
 const char*stocks[]={"kodak_portra_400","kodak_gold_200","kodak_ektar_100","fujifilm_pro_400h"};
 int failed=0;
 for(int stock=0;stock<4;stock++)for(int scan=0;scan<2;scan++)for(int spatial=0;spatial<2;spatial++){
  int n=512;std::vector<float>x(n*n*3);for(int y=0;y<n;y++)for(int xx=0;xx<n;xx++){size_t i=(y*n+xx)*3;x[i]=.001f+xx/511.f*1.2f;x[i+1]=.001f+y/511.f;x[i+2]=((xx/32+y/32)%2)?1.5f:.02f;}
  spk_params p;spk_default_params(&p);p.film_profile=stocks[stock];p.print_profile="kodak_portra_endura";p.auto_exposure=0;p.scan_film=scan;p.output_color_space=SPK_CS_PROPHOTO;p.output_cctf_encoding=0;p.disable_buffer_memos=1;p.grain_active=spatial;p.halation_active=spatial;p.grain_particle_area_um2*=.35f;p.halation_halation_amount*=.5f;p.halation_scatter_amount*=.5f;
  spk_image in{x.data(),n,n,SPK_CS_PROPHOTO};std::vector<float>reference;double ms[2]{};double peak=0,mae=0,rmse=0;
  for(int gpu=0;gpu<2;gpu++){
   p.gpu_export=gpu;spk_image out{};auto start=std::chrono::steady_clock::now();auto code=spk_simulate(e,&in,&p,&out);ms[gpu]=std::chrono::duration<double,std::milli>(std::chrono::steady_clock::now()-start).count();
   if(code){fprintf(stderr,"%s\n",spk_last_error_message());return 4;}
   if(!gpu)reference.assign(out.data,out.data+n*n*3);else for(size_t i=0;i<reference.size();i++){double d=std::abs(out.data[i]-reference[i]);if(!std::isfinite(d))return 5;peak=std::max(peak,d);mae+=d;rmse+=d*d;}spk_image_free(&out);
  }
  mae/=reference.size();rmse=std::sqrt(rmse/reference.size());if(peak>(spatial?.0005:.000003))failed++;
  printf("{\"stock\":\"%s\",\"scan\":%d,\"spatial\":%d,\"cpuMs\":%.3f,\"gpuMs\":%.3f,\"max\":%.9g,\"mae\":%.9g,\"rmse\":%.9g,\"scanState\":%d,\"scanFrames\":%llu,\"printFrames\":%llu,\"halationFrames\":%llu}\n",stocks[stock],scan,spatial,ms[0],ms[1],peak,mae,rmse,spk_gpu_scan_state(),(unsigned long long)spk_gpu_scan_frames(),(unsigned long long)spk_gpu_print_frames(),(unsigned long long)spk_gpu_halation_frames());fflush(stdout);
 }
 spk_engine_destroy(e);return failed?6:0;
}
