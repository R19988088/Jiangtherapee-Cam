#pragma once
#include <jxl/decode.h>
#include <jxl/encode.h>
#include <sys/stat.h>
#include <unistd.h>
#include <cstring>
#include <algorithm>
#include <array>
#include <memory>
#include <vector>
#include <cstdint>
#include <stdexcept>
#include <cerrno>

namespace jxldng {
using Bytes=std::vector<uint8_t>;
inline void check(bool ok,const char* msg){if(!ok)throw std::runtime_error(msg);}
inline uint16_t u16(const uint8_t* p){return p[0]|uint16_t(p[1])<<8;}
inline uint32_t u32(const uint8_t* p){return u16(p)|uint32_t(u16(p+2))<<16;}
inline void put32(uint8_t* p,uint32_t v){for(unsigned i=0;i<4;i++)p[i]=uint8_t(v>>(8*i));}
inline void readAt(int fd,uint8_t* dest,size_t n,size_t offset){
 while(n){ssize_t k=pread(fd,dest,n,offset);if(k<0&&errno==EINTR)continue;check(k>0,"DNG read failed");dest+=k;n-=k;offset+=k;}
}
inline size_t fileSize(int fd){struct stat st{};check(fstat(fd,&st)==0 && st.st_size>=8 && st.st_size<=256*1024*1024,"Unsupported DNG size");return st.st_size;}
inline Bytes readFile(int fd){Bytes b(fileSize(fd));readAt(fd,b.data(),b.size(),0);return b;}
inline bool compressed(int fd){
 uint8_t h[8];if(pread(fd,h,8,0)!=8||memcmp(h,"II*\0",4))return false;
 uint32_t pos=u32(h+4);if(pos>8*1024*1024)return false;
 uint8_t n[2];if(pread(fd,n,2,pos)!=2)return false;
 unsigned count=u16(n);if(count>1024)return false;Bytes entries(count*12);readAt(fd,entries.data(),entries.size(),pos+2);
 for(unsigned i=0;i<count;i++){const uint8_t* e=entries.data()+12*i;if(u16(e)==259)return u16(e+8)==52546;}
 return false;
}
struct Layout {
 Bytes& b;uint32_t ifd,width,height,tw,th,cols,rows,offsetTag,countTag;uint16_t count;bool tiled;
 size_t prefix;std::vector<uint32_t> offsets,counts;
 uint8_t* entry(unsigned tag) const{
  for(unsigned i=0;i<count;i++){auto* e=b.data()+ifd+2+i*12;if(u16(e)==tag)return e;}
  return nullptr;
 }
 uint32_t scalar(unsigned tag) const{
  auto* e=entry(tag);check(e&&u32(e+4)==1&&(u16(e+2)==3||u16(e+2)==4),"Missing DNG scalar");
  return u16(e+2)==3?u16(e+8):u32(e+8);
 }
 uint8_t* array(unsigned tag,size_t n) const{
  auto* e=entry(tag);check(e&&u16(e+2)==4&&u32(e+4)==n,"Unsupported DNG block table");
  if(n==1)return e+8;
  size_t pos=u32(e+8);check(pos<=prefix&&4*n<=prefix-pos,"DNG block table outside metadata");return b.data()+pos;
 }
 Layout(Bytes& file):b(file),prefix(file.size()){
  check(b.size()>=8&&!memcmp(b.data(),"II*\0",4),"Unsupported DNG byte order");
  ifd=u32(b.data()+4);check(ifd<=b.size()-2,"DNG IFD outside file");count=u16(b.data()+ifd);
  check(count<1024&&size_t(ifd)+6+12*count<=b.size(),"Invalid DNG directory");
  check(!u32(b.data()+ifd+2+12*count)&&!entry(330),"Multi-image DNG template");
  check(scalar(262)==32803&&scalar(258)==16&&scalar(277)==1,"Expected 16-bit integer CFA");
  check(!entry(317)||scalar(317)==1,"Unsupported TIFF predictor");
  width=scalar(256);height=scalar(257);
  check(width&&height&&width<=12000&&height<=12000&&uint64_t(width)*height<=32000000,"Unsupported CFA size");
  tiled=entry(324)!=nullptr;tw=tiled?scalar(322):width;th=tiled?scalar(323):std::min(height,scalar(278));
  check(tw&&th&&tw<=16384&&th<=16384&&uint64_t(tw)*th<=32000000,"Invalid block dimensions");
  cols=(width+tw-1)/tw;rows=(height+th-1)/th;size_t blocks=size_t(rows)*cols;check(blocks<=65536,"Too many blocks");
  offsetTag=tiled?324:273;countTag=tiled?325:279;
  auto* off=array(offsetTag,blocks);auto* sizes=array(countTag,blocks);
  for(size_t i=0;i<blocks;i++){offsets.push_back(u32(off+4*i));counts.push_back(u32(sizes+4*i));}
  prefix=*std::min_element(offsets.begin(),offsets.end());check(prefix<=b.size()&&prefix>=size_t(ifd)+6+12*count,"Invalid DNG prefix");
  // Android DngCreator writes metadata first, followed by a contiguous set of strips or tiles.
  std::vector<std::pair<uint32_t,uint32_t>> spans;for(size_t i=0;i<blocks;i++)spans.emplace_back(offsets[i],counts[i]);
  std::sort(spans.begin(),spans.end());size_t end=prefix;
  for(auto span:spans){check(span.first>=end&&span.first-end<=3&&span.second&&span.first<=b.size()&&span.second<=b.size()-span.first,"Unsupported DNG payload order");end=size_t(span.first)+span.second;}
  check(b.size()-end<=3,"Trailing DNG metadata");array(offsetTag,blocks);array(countTag,blocks);
  for(unsigned i=0;i<count;i++){
   auto* e=b.data()+ifd+2+i*12;unsigned type=u16(e+2);
   constexpr unsigned bytes[]={0,1,1,2,4,8,1,1,2,4,8,4,8,4};
   check(type>0&&type<14,"Unknown TIFF field type");uint64_t len=uint64_t(bytes[type])*u32(e+4);
   if(len>4){uint32_t p=u32(e+8);check(p<=prefix&&len<=prefix-p,"Metadata outside prefix");}
  }
 }
 unsigned blockHeight(unsigned i)const{return tiled?th:std::min(th,height-i/cols*th);}
};
constexpr JxlPixelFormat pixels{1,JXL_TYPE_UINT16,JXL_LITTLE_ENDIAN,0};
inline Bytes encode(const std::vector<uint16_t>& samples,unsigned w,unsigned h){
 std::unique_ptr<JxlEncoder,decltype(&JxlEncoderDestroy)> enc(JxlEncoderCreate(nullptr),JxlEncoderDestroy);
 check(bool(enc),"JPEG XL allocation failed");JxlBasicInfo info;JxlEncoderInitBasicInfo(&info);
 info.xsize=w;info.ysize=h;info.bits_per_sample=16;info.num_color_channels=1;info.uses_original_profile=JXL_TRUE;
 check(JxlEncoderSetBasicInfo(enc.get(),&info)==JXL_ENC_SUCCESS,"JPEG XL basic info");
 JxlColorEncoding color;JxlColorEncodingSetToLinearSRGB(&color,JXL_TRUE);
 check(JxlEncoderSetColorEncoding(enc.get(),&color)==JXL_ENC_SUCCESS,"JPEG XL grayscale");
 auto* frame=JxlEncoderFrameSettingsCreate(enc.get(),nullptr);
 check(frame&&JxlEncoderSetFrameLossless(frame,JXL_TRUE)==JXL_ENC_SUCCESS&&JxlEncoderFrameSettingsSetOption(frame,JXL_ENC_FRAME_SETTING_EFFORT,3)==JXL_ENC_SUCCESS,"JPEG XL lossless setup");
 check(JxlEncoderAddImageFrame(frame,&pixels,samples.data(),samples.size()*2)==JXL_ENC_SUCCESS,"JPEG XL frame");
 JxlEncoderCloseInput(enc.get());Bytes out(samples.size()*2+65536);uint8_t* next=out.data();size_t left=out.size();
 for(;;){auto status=JxlEncoderProcessOutput(enc.get(),&next,&left);if(status==JXL_ENC_SUCCESS)break;
  check(status==JXL_ENC_NEED_MORE_OUTPUT&&out.size()<128*1024*1024,"JPEG XL encode failed");
  size_t used=next-out.data();out.resize(out.size()*2);next=out.data()+used;left=out.size()-used;
 }
 out.resize(next-out.data());return out;
}
inline std::vector<uint16_t> decode(const uint8_t* data,size_t length,unsigned w,unsigned h){
 std::unique_ptr<JxlDecoder,decltype(&JxlDecoderDestroy)> dec(JxlDecoderCreate(nullptr),JxlDecoderDestroy);
 check(bool(dec)&&JxlDecoderSubscribeEvents(dec.get(),JXL_DEC_BASIC_INFO|JXL_DEC_FULL_IMAGE)==JXL_DEC_SUCCESS,"JPEG XL decoder setup");
 check(JxlDecoderSetInput(dec.get(),data,length)==JXL_DEC_SUCCESS,"JPEG XL input");JxlDecoderCloseInput(dec.get());
 std::vector<uint16_t> result;bool completed=false;
 for(;;){auto state=JxlDecoderProcessInput(dec.get());
  if(state==JXL_DEC_BASIC_INFO){JxlBasicInfo info{};check(JxlDecoderGetBasicInfo(dec.get(),&info)==JXL_DEC_SUCCESS&&info.xsize==w&&info.ysize==h&&info.bits_per_sample==16&&!info.exponent_bits_per_sample&&info.num_color_channels==1&&!info.num_extra_channels&&!info.have_animation&&info.orientation==JXL_ORIENT_IDENTITY,"JPEG XL CFA header mismatch");}
  else if(state==JXL_DEC_NEED_IMAGE_OUT_BUFFER){result.resize(size_t(w)*h);check(JxlDecoderSetImageOutBuffer(dec.get(),&pixels,result.data(),result.size()*2)==JXL_DEC_SUCCESS,"JPEG XL output buffer");}
  else if(state==JXL_DEC_FULL_IMAGE)completed=true;
  else if(state==JXL_DEC_SUCCESS){check(completed,"Incomplete JPEG XL tile");return result;}
  else throw std::runtime_error("Invalid JPEG XL CFA payload");
 }
}
inline Bytes pack(int fd,const uint8_t* raw,size_t capacity,unsigned stride,unsigned width,unsigned height){
 Bytes b=readFile(fd);Layout d(b);
 check(d.width==width&&d.height==height&&stride>=2*width&&capacity>=size_t(stride)*(height-1)+2*width,"Sensor/DNG size mismatch");
 for(int tag:{50706,50707}){auto* e=d.entry(tag);check(e&&u16(e+2)==1&&u32(e+4)==4,"Missing DNG version");put32(e+8,0x0701);}
 auto* codec=d.entry(259);put32(codec+8,52546);
 Bytes output(b.begin(),b.begin()+d.prefix);
 size_t off=d.array(d.offsetTag,d.offsets.size())-b.data(),counts=d.array(d.countTag,d.offsets.size())-b.data();
 for(unsigned i=0;i<d.offsets.size();i++){
  unsigned x=i%d.cols*d.tw,y=i/d.cols*d.th,bh=d.blockHeight(i),actualW=std::min(d.tw,width-x);
  std::vector<uint16_t> tile(size_t(d.tw)*bh);
  for(unsigned row=0;row<std::min(bh,height-y);row++)memcpy(tile.data()+size_t(row)*d.tw,raw+size_t(y+row)*stride+2*x,2*actualW);
  Bytes encoded=encode(tile,d.tw,bh);
  if(output.size()%2)output.push_back(0);
  put32(output.data()+off+4*i,output.size());put32(output.data()+counts+4*i,encoded.size());
  output.insert(output.end(),encoded.begin(),encoded.end());
 }
 return output;
}
// Present an equivalent uncompressed TIFF directory to LibRaw, which lacks a built-in JXL decoder.
// Out-of-line metadata retain their byte offsets, including calibration and opcode lists.
inline Bytes unpack(int fd){
 Bytes file=readFile(fd);Layout d(file);check(d.scalar(259)==52546,"Expected JPEG XL DNG");
 Bytes out(file.begin(),file.begin()+d.prefix);if(out.size()%2)out.push_back(0);
 size_t newDir=out.size();put32(out.data()+4,newDir);
 using Entry=std::array<uint8_t,12>;std::vector<Entry> entries;
 for(unsigned i=0;i<d.count;i++){
  const uint8_t* e=file.data()+d.ifd+2+12*i;unsigned tag=u16(e);
  if(tag==273||tag==278||tag==279||(tag>=322&&tag<=325))continue;
  Entry v;memcpy(v.data(),e,12);if(tag==259)put32(v.data()+8,1);entries.push_back(v);
 }
 size_t start=newDir+2+12*(entries.size()+3)+4;
 for(auto pair:{std::make_pair(273u,uint32_t(start)),std::make_pair(278u,d.height),std::make_pair(279u,2*d.width*d.height)}){
  Entry e{};e[0]=uint8_t(pair.first);e[1]=uint8_t(pair.first>>8);e[2]=4;e[4]=1;put32(e.data()+8,pair.second);entries.push_back(e);
 }
 std::sort(entries.begin(),entries.end(),[](const Entry&a,const Entry&b){return u16(a.data())<u16(b.data());});
 out.resize(start+size_t(d.width)*d.height*2);out[newDir]=uint8_t(entries.size());out[newDir+1]=uint8_t(entries.size()>>8);
 memcpy(out.data()+newDir+2,entries.data(),entries.size()*12);
 for(unsigned i=0;i<d.offsets.size();i++){
  unsigned x=i%d.cols*d.tw,y=i/d.cols*d.th,bh=d.blockHeight(i);auto tile=decode(file.data()+d.offsets[i],d.counts[i],d.tw,bh);
  for(unsigned row=0;row<std::min(bh,d.height-y);row++)
    memcpy(out.data()+start+2*(size_t(y+row)*d.width+x),tile.data()+size_t(row)*d.tw,2*std::min(d.tw,d.width-x));
 }
 return out;
}
}