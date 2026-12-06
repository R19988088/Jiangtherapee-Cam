#include <jni.h>
#include <android/bitmap.h>
#include <algorithm>
#include <cmath>
#include <thread>
#include <vector>
#include <cstdio>

static float clamp(float x,float hi){return std::max(0.f,std::min(hi,x));}
static float random01(float x,float y){float a=sinf(x*12.9898f+y*78.233f)*43758.5453f;return a-floorf(a);}
static void lookup(const float* lut,int n,const float* in,float* out,bool square,float domain){
 int q[3];float f[3];
 for(int c=0;c<3;c++){float p=clamp(in[c]/domain,1);if(square)p=sqrtf(p);p*=n-1;q[c]=std::min(n-2,int(p));f[c]=p-q[c];out[c]=0;}
 for(int r=0;r<2;r++)for(int g=0;g<2;g++)for(int b=0;b<2;b++){
  float w=(r?f[0]:1-f[0])*(g?f[1]:1-f[1])*(b?f[2]:1-f[2]);const float* v=lut+((q[0]+r)*n*n+(q[1]+g)*n+q[2]+b)*3;
  for(int c=0;c<3;c++)out[c]+=v[c]*w;
 }
}
template<class F>static void rows(int h,F fn){
 int threads=4;std::vector<std::thread> pool;for(int t=0;t<threads;t++)pool.emplace_back([&,t]{fn(h*t/threads,h*(t+1)/threads);});for(auto&t:pool)t.join();
}
extern "C" int jcam_m9_lut(const float* rgb,unsigned char* out,int h,int w,const float* lut,int n,float domain,int square){
 if(!rgb||!out||!lut||h<1||w<1||n<2||!(domain>0))return -1;
 rows(h,[&](int first,int last){for(int y=first;y<last;y++)for(int x=0;x<w;x++){size_t at=(size_t(y)*w+x)*3;float v[3];lookup(lut,n,rgb+at,v,square!=0,domain);for(int c=0;c<3;c++)out[at+c]=(unsigned char)clamp(v[c]*255.f+.5f,255);}});return 0;
}
// Match the reference float32 coordinate math and float64 bilinear weights.
extern "C" int jcam_m9_chrom(const float* rgb,float* out,int h,int w,const float* lut,int n){
 #pragma clang fp contract(off) reassociate(off)
 if(!rgb||!out||!lut||h<1||w<1||n<2)return -1;
 rows(h,[&](int first,int last){
  #pragma clang fp contract(off) reassociate(off)
  for(int y=first;y<last;y++)for(int x=0;x<w;x++){
   size_t at=(size_t(y)*w+x)*3;
   float r=std::max(rgb[at],0.f),g=std::max(rgb[at+1],0.f),b=std::max(rgb[at+2],0.f);
   float s=std::max((r+g)+b,1.e-7f);
   float ur=std::min(r/s,1.f)*float(n-1),ug=std::min(g/s,1.f)*float(n-1);
   int y0=std::min(int(ur),n-2),x0=std::min(int(ug),n-2);
   double fr=double(ur)-y0,fg=double(ug)-x0;
   double w00=(1-fr)*(1-fg),w01=(1-fr)*fg,w10=fr*(1-fg),w11=fr*fg;
   const float* corner=lut+(size_t(y0)*n+x0)*3;
   for(int c=0;c<3;c++)
    out[at+c]=float(std::max((w00*corner[c]+w01*corner[3+c]+w10*corner[3*n+c]+w11*corner[3*n+3+c])*s,0.0));
  }
 });
 return 0;
}

static void error(JNIEnv*e,const char*s){e->ThrowNew(e->FindClass("java/io/IOException"),s);}
extern "C" JNIEXPORT void JNICALL Java_com_prismraw_camera_InstantM9_loadRgb(JNIEnv* e,jclass,jstring path,jobject bitmap){
 AndroidBitmapInfo info{};void*data=nullptr;if(AndroidBitmap_getInfo(e,bitmap,&info)||info.format!=ANDROID_BITMAP_FORMAT_RGBA_8888||AndroidBitmap_lockPixels(e,bitmap,&data)){error(e,"RAW front bitmap unavailable");return;}
 const char*p=e->GetStringUTFChars(path,nullptr);FILE*f=fopen(p,"rb");e->ReleaseStringUTFChars(path,p);bool ok=f;
 if(f){std::vector<unsigned char>row(size_t(info.width)*3);for(unsigned y=0;y<info.height;y++){
  if(fread(row.data(),1,row.size(),f)!=row.size()){ok=false;break;}auto*out=(unsigned char*)data+size_t(y)*info.stride;
  for(unsigned x=0;x<info.width;x++){out[x*4]=row[x*3];out[x*4+1]=row[x*3+1];out[x*4+2]=row[x*3+2];out[x*4+3]=255;}
 }if(fgetc(f)!=EOF)ok=false;fclose(f);}AndroidBitmap_unlockPixels(e,bitmap);if(!ok)error(e,"RAW front size mismatch");
}
extern "C" JNIEXPORT void JNICALL Java_com_prismraw_camera_InstantM9_post(JNIEnv*e,jclass,jobject bitmap,jfloatArray cube,jfloatArray shading){
 if(e->GetArrayLength(cube)!=17*17*17*3||e->GetArrayLength(shading)!=8){error(e,"Leica parameter shape mismatch");return;}
 std::vector<float>lut(17*17*17*3);float p[8];e->GetFloatArrayRegion(cube,0,lut.size(),lut.data());e->GetFloatArrayRegion(shading,0,8,p);
 AndroidBitmapInfo info{};void*data=nullptr;if(AndroidBitmap_getInfo(e,bitmap,&info)||info.format!=ANDROID_BITMAP_FORMAT_RGBA_8888||AndroidBitmap_lockPixels(e,bitmap,&data)){error(e,"Leica bitmap unavailable");return;}
 // The vignette is smooth; evaluate geometry at 512x384, and its luminance
 // preservation at 4096 samples. Avoid scalar sin/exp in the 12MP pixel loop.
 const int gw=512,gh=384;std::vector<float>geometry(gw*gh),preserveLut(4096);int base[256];float fract[256];
 for(int i=0;i<256;i++){float q=i*(16.f/255);base[i]=std::min(15,int(q));fract[i]=q-base[i];}
 for(int i=0;i<4096;i++){float L=i/4095.f;preserveLut[i]=p[6]/(1+expf(p[4]*(-L+p[5])))+p[7];}
 for(int y=0;y<gh;y++)for(int x=0;x<gw;x++){float ux=((x+.5f)/gw-.5f)*info.width/info.height,uy=(y+.5f)/gh-.5f;float dist=sqrtf(ux*ux+uy*uy)+.04f*random01(ux-.5f,uy-.5f)*p[2];float s=clamp((dist-p[0])/(p[1]-p[0]),1);geometry[y*gw+x]=s*s*(3-2*s);}
 rows(info.height,[&](int first,int last){for(int y=first;y<last;y++){auto*row=(unsigned char*)data+size_t(y)*info.stride;float gy=clamp((y+.5f)*gh/info.height-.5f,gh-1);int y0=std::min(gh-2,int(gy));float fy=gy-y0;
 for(unsigned x=0;x<info.width;x++){
  auto*dst=row+x*4;int r=base[dst[0]],g=base[dst[1]],b=base[dst[2]];float fr=fract[dst[0]],fg=fract[dst[1]],fb=fract[dst[2]],v[3]={0,0,0};
  for(int dr=0;dr<2;dr++)for(int dg=0;dg<2;dg++)for(int db=0;db<2;db++){float weight=(dr?fr:1-fr)*(dg?fg:1-fg)*(db?fb:1-fb);const float*val=lut.data()+((r+dr)*17*17+(g+dg)*17+b+db)*3;v[0]+=val[0]*weight;v[1]+=val[1]*weight;v[2]+=val[2]*weight;}
  float gx=clamp((x+.5f)*gw/info.width-.5f,gw-1);int x0=std::min(gw-2,int(gx));float fx=gx-x0;float a=geometry[y0*gw+x0],b2=geometry[y0*gw+x0+1],c=geometry[(y0+1)*gw+x0],d=geometry[(y0+1)*gw+x0+1];float vig=(a+(b2-a)*fx)*(1-fy)+(c+(d-c)*fx)*fy;
  float L=.499f*v[0]+.387f*v[1]+.114f*v[2],Y=.299f*v[0]+.587f*v[1]+.114f*v[2];float preserve=preserveLut[int(clamp(L*4095.f,4095))];vig=((1-preserve)*vig+preserve)*p[3];float delta=Y*(vig-1);
  for(int c=0;c<3;c++)dst[c]=(unsigned char)clamp((v[c]+delta)*255.f+.5f,255);
 }}});AndroidBitmap_unlockPixels(e,bitmap);
}
