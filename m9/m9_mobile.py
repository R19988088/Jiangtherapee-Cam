"""Android RAW front end around OffLineM9's unmodified AE/DCP/IPE tables.

LibRaw provides per-file integer data/levels. DNG gain maps are applied before
demosaic. The pointwise IPE chain uses a sqrt-spaced 49^3 LUT on four CPU threads.
The segmentation/style/Colorfix stages remain in JCam's public NPU runtime.
"""
from pathlib import Path
import os,sys,json,time,types,ctypes as ct,struct
import numpy as np,cv2
sys.modules.setdefault('rawpy',types.ModuleType('rawpy'))
from m9 import dcp,frontend as fe,tuning
from m9.leicafilter import LeicaFilter
from raw_core import Reader, expand_dng

def load_profile(path):
 import io,tifffile
 b=Path(path).read_bytes()
 if b[:4]==b'II\x52\x43':b=b'II\x2a\x00'+b[4:]
 elif b[:4]==b'MM\x43\x52':b=b'MM\x00\x2a'+b[4:]
 with tifffile.TiffFile(io.BytesIO(b))as f:tags={t.code:t.value for t in f.pages[0].tags.values()}
 return dcp.DCPProfile.from_tags(tags,name=str(path))
dcp.load_dcp=load_profile

def source_profile(tags,assets,settings):
 requested=settings.get('sourceDcp')
 if requested and (assets/'profiles'/requested).is_file():return str(assets/'profiles'/requested)
 model=' '.join(str(tags.get(k,''))for k in ['UniqueCameraModel','Model','LensModel']).lower()
 family='Xiaomi 17 Ultra'if any(s in model for s in ['xiaomi 17 ultra','25128pna','nezha'])else 'Xiaomi 14'if any(s in model for s in ['xiaomi 14','23127pn0','houji'])else None
 if not family:return None
 focal=fe._num(tags.get('FocalLength'));f35=fe._num(tags.get('FocalLengthIn35mmFilm'))or settings.get('lensEquivalent',0);lens=('Ultrawide'if f35<18 else'Telephoto'if f35>40 else'Wide')if f35 else('Ultrawide'if 0<focal<4 else'Telephoto'if focal>11 else'Wide');candidate=assets/'profiles'/(family+' Rear '+lens+' Camera Adobe Standard.dcp')
 return str(candidate)if candidate.is_file()else None

def gainmaps(tags):
 b=tags.get('OpcodeList2',b'');p=4
 if not b:return []
 maps=[]
 for i in range(struct.unpack_from('>I',b)[0]):
  op,ver,flags,n=struct.unpack_from('>4I',b,p);p+=16;v=b[p:p+n];p+=n
  if op!=9:continue
  if n<76:raise ValueError('Truncated gain map')
  area=struct.unpack_from('>8I',v);h,w=struct.unpack_from('>2I',v,32);coord=struct.unpack_from('>4d',v,40);planes=struct.unpack_from('>I',v,72)[0]
  if planes!=1 or n!=76+h*w*4 or area[6:]!=(2,2):raise ValueError('Unsupported gain map layout')
  maps.append((area,coord,np.frombuffer(v,'>f4',h*w,76).astype('f4').reshape(h,w)))
 return maps

def camera_rgb(path,tags):
 with Reader(Path(path))as raw:
  if raw.raw_pattern is None:raise ValueError('Bayer RAW required')
  pattern=raw.raw_pattern.copy();colors=np.array([[chr(raw.color_desc[int(c)])for c in row]for row in pattern]);source=raw.raw_image_visible
  if source is None:raise ValueError('No integer RAW plane')
  h,w=source.shape;white=float(raw.white_level);black=raw.black_level_per_channel;top,left=raw.sizes.top_margin,raw.sizes.left_margin;flip=raw.sizes.flip
  out=np.empty((h,w),'f4');actual_black=[]
  # Prefer per-file floating DNG black levels over integer rounded LibRaw fields.
  bl=fe._rationals(tags.get('BlackLevel',(0,1)))
  repeat=tags.get('BlackLevelRepeatDim',(1,1))
  for y in range(2):
   for x in range(2):
    c=int(pattern[y,x]);b=float(bl[((y+top)%repeat[0])*repeat[1]+((x+left)%repeat[1])])if len(bl)>=repeat[0]*repeat[1]else float(black[c]);actual_black.append(b)
    if not white>b:raise ValueError('Invalid per-file RAW range')
    out[y::2,x::2]=np.maximum((source[y::2,x::2].astype('f4')-b)/(white-b),0)
 maps=gainmaps(tags)
 for area,(sy,sx,oy,ox),table in maps:
  a,l,b,r,plane,planes,rp,cp=area;y=(a-top)%2;x=(l-left)%2;site=out[y::2,x::2];sh,sw=site.shape
  yy=(np.arange(sh,dtype='f4')*2+y+top+.5)/(h+2*top);xx=(np.arange(sw,dtype='f4')*2+x+left+.5)/(w+2*left)
  mx=np.broadcast_to(((xx-ox)/sx)[None,:],(sh,sw)).copy();my=np.broadcast_to(((yy-oy)/sy)[:,None],(sh,sw)).copy()
  site*=cv2.remap(table,mx,my,cv2.INTER_LINEAR,borderMode=cv2.BORDER_REPLICATE)
 scale=max(1.,float(out.max()));integer=np.clip(out*(65535/scale)+.5,0,65535).astype('u2');del out
 name=''.join(colors.ravel());codes={'RGGB':cv2.COLOR_BayerBG2RGB_EA,'BGGR':cv2.COLOR_BayerRG2RGB_EA,'GRBG':cv2.COLOR_BayerGB2RGB_EA,'GBRG':cv2.COLOR_BayerGR2RGB_EA}
 if name not in codes:raise ValueError('Unsupported CFA '+name)
 rgb=cv2.cvtColor(integer,codes[name]).astype('f4')*(scale/65535);del integer
 return rgb,dict(white=white,black=actual_black,cfa=name,gainMaps=len(maps),flip=flip)

def _apply_chrom_native(rgb, lut, library):
    rgb = np.ascontiguousarray(rgb, dtype='f4')
    ptr = ct.POINTER(ct.c_float)
    fn = library.jcam_m9_chrom
    fn.argtypes = [ptr, ptr, ct.c_int, ct.c_int, ptr, ct.c_int]
    fn.restype = ct.c_int
    # Each pixel is fully read before any of its channels is overwritten.
    data = rgb.ctypes.data_as(ptr)
    if fn(data, data, rgb.shape[0], rgb.shape[1], lut.ctypes.data_as(ptr), lut.shape[0]):
        raise ValueError('DCP chromaticity conversion failed')
    return rgb


def prepare(path,outdir,assetdir,settings):
 started=time.monotonic();outdir=Path(outdir);assets=Path(assetdir);tags,code=dcp.read_dng_tags(path);source=source_profile(tags,assets,settings);target=str(assets/'profiles/Xiaomi 17 Ultra Rear Wide Camera Adobe Standard.dcp')
 src=dcp.load_dcp(source)if source else dcp.DCPProfile.from_tags(code,name=str(tags.get('Model','DNG')))
 dst=dcp.load_dcp(target);neutral=fe._rationals(tags['AsShotNeutral']);cct=float(settings.get('sceneCct')or src.cct_from_neutral(neutral));cct=float(np.clip(cct,1500,20000))
 expanded=outdir/'sensor.dng'
 try:
  rgb,rawmeta=camera_rgb(expand_dng(Path(path),expanded),tags)
 finally:
  expanded.unlink(missing_ok=True)
 rgb*=np.array(1/src.n50(),'f4')
 lib=ct.CDLL(os.path.join(os.environ['JTL_LIB'],'libJCamM9.so'))
 if source!=target:
  rgb=dcp.convert_camera(rgb,src,dst,cct,src_path=source,dst_path=target,
                         apply_chrom=lambda pixels,lut:_apply_chrom_native(pixels,lut,lib),
                         chrom_cache=assets/'chrom-lut.bin')
 if not settings.get('lock5000K',True):rgb*=np.array(dst.n50()/dst.n_at(cct),'f4')
 exposure=fe._num(tags.get('ExposureTime'));iso=fe._num(tags.get('ISOSpeedRatings'));fnumber=fe._num(tags.get('FNumber'))
 ev100=float(np.log2(fnumber*fnumber/exposure)-np.log2(iso/100))if exposure>0 and iso>0 and fnumber>0 else 0
 lux=float(settings.get('sceneLux')or(fe.lux_index_from_ev(ev100)if ev100 else 300))
 # Meter on at most 0.8MP; preserve the upstream 16x16 weighted/histogram algorithm.
 meter_rgb=cv2.resize(rgb,(1024,768),interpolation=cv2.INTER_AREA)if rgb.shape[0]*rgb.shape[1]>800000 else rgb
 ae=fe.meter(meter_rgb,lux,'main',zoom=1);cond=dict(drc=ae.adrc_gain,lux=lux,cct=cct)
 hue,sat=tuning.tdl_tables('m9',flag=0,**cond);gamma=tuning.gamma_lut('m9',**cond);cv=tuning.cv_params('m9',flag=0,**cond);cc=tuning.cc_matrix('m9',flag=0,**cond).T;gtm=fe.tmc_lut(ae.adrc_gain,lux,tag='m9')
 # No fitted matrix. The cube samples the upstream pointwise equations.
 n=49;domain=max(1.,float(np.percentile(rgb[::8,::8],99.99)));axis=np.linspace(0,1,n,dtype='f4')**2*domain;grid=np.stack(np.meshgrid(axis,axis,axis,indexing='ij'),-1).reshape(n,n*n,3)
 lut=np.ascontiguousarray(fe.ipe_run(grid,np.float32(ae.exp_short),ae.adrc_gain,gtm,cc,hue,sat,gamma,cv),'f4')
 fn=lib.jcam_m9_lut;ptr=ct.POINTER(ct.c_float);u8ptr=ct.POINTER(ct.c_ubyte);fn.argtypes=[ptr,u8ptr,ct.c_int,ct.c_int,ptr,ct.c_int,ct.c_float,ct.c_int];fn.restype=ct.c_int
 rgb=np.ascontiguousarray(rgb,'f4');sample=np.ascontiguousarray(rgb[::max(1,rgb.shape[0]//64),::max(1,rgb.shape[1]//64)]);reference=fe.ipe_run(sample,np.float32(ae.exp_short),ae.adrc_gain,gtm,cc,hue,sat,gamma,cv);approx=np.empty(sample.shape,'u1');assert fn(sample.ctypes.data_as(ptr),approx.ctypes.data_as(u8ptr),sample.shape[0],sample.shape[1],lut.ctypes.data_as(ptr),n,domain,1)==0
 diff=np.abs(approx.astype('f4')-np.clip(reference*255+.5,0,255).astype('u1'));parity=dict(mean=float(diff.mean()),p99=float(np.percentile(diff,99)),maximum=float(diff.max()),samples=sample.shape[0]*sample.shape[1]);
 if parity['mean']>3:raise ValueError('IPE cube parity failed')
 image=np.empty(rgb.shape,'u1');assert fn(rgb.ctypes.data_as(ptr),image.ctypes.data_as(u8ptr),rgb.shape[0],rgb.shape[1],lut.ctypes.data_as(ptr),n,domain,1)==0;del rgb
 flip=rawmeta['flip']
 if flip==6:image=cv2.rotate(image,cv2.ROTATE_90_CLOCKWISE)
 elif flip==5:image=cv2.rotate(image,cv2.ROTATE_90_COUNTERCLOCKWISE)
 elif flip==3:image=cv2.rotate(image,cv2.ROTATE_180)
 image.tofile(outdir/'front.rgb');lf=LeicaFilter();cube=lf.snapshot.lut('common',lux,cct)[...,::-1].astype('f4')/255;cube.astype('<f4').tofile(outdir/'snapshot-lut.f32')
 preview=lf.preview.lut('common',lux,cct)[...,::-1];strip=preview.transpose(1,2,0,3).reshape(17,289,3);cv2.imwrite(str(outdir/'preview-lut.png'),strip[...,::-1])
 from dataclasses import asdict
 report=dict(upstreamCommit='89bb0617cddd2b5c4f54cdae9948f8f65cb8790c',width=image.shape[1],height=image.shape[0],raw=rawmeta,sourceDcp=source,targetDcp=target,sceneCct=cct,sceneLux=lux,sceneTriggers='capture metadata when available; upstream estimate otherwise',ae=asdict(ae),lock5000K=settings.get('lock5000K',True),snapshotShading=lf.snapshot.shading_params(1,lux,cct).tolist(),frontSeconds=time.monotonic()-started,ipeLutSize=n,ipeLutDomain=domain,ipeParity=parity,fitApplied=False,singleFrame=True,scope='Single-frame edge-aware demosaic, original main static CC; original MFNR/dynamic AI Matrix B absent')
 (outdir/'front.json').write_text(json.dumps(report,ensure_ascii=False),encoding='utf8');print(json.dumps({'event':'prepared','seconds':report['frontSeconds'],'width':image.shape[1],'height':image.shape[0]}),flush=True)

if __name__=='__main__':
 cv2.setNumThreads(4)
 prepare(sys.argv[1],sys.argv[2],sys.argv[3],json.loads(Path(sys.argv[4]).read_text()))
