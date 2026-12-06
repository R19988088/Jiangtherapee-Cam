from pathlib import Path
import os, sys, json, ctypes as ct, gc, time
import numpy as np
from PIL import Image
import engine as eng
import darkroom, sensor, inspection

# Only the demosaic call changes. White balance, CFA, crop, recovery, transform and grading follow JTL.
def demosaic(signal,pattern,gain,cancelled,core=384,progress=None,speed=None):
    lib=ct.CDLL(os.path.join(os.environ['JTL_LIB'],'libjtlbayer.so'))
    ptr=np.ctypeslib.ndpointer(dtype='float32',flags='C_CONTIGUOUS')
    lib.jtl_demosaic.argtypes=[ct.c_char_p,ptr,ct.c_int,ct.c_int,ct.c_int,ct.c_int,ptr];lib.jtl_demosaic.restype=ct.c_char_p
    y,x=np.argwhere(pattern==0)[0];h,w=signal.shape;rgb=np.empty((h,w,3),'f')
    msg=lib.jtl_demosaic(os.fsencode(eng.ASSETS),np.ascontiguousarray(signal),w,h,int(x),int(y),rgb)
    if msg:raise RuntimeError(msg.decode())
    np.maximum(rgb,0,out=rgb);np.power(rgb,2.2,out=rgb);rgb*=gain
    return rgb
sensor.demosaic=demosaic

from threading import Lock
from concurrent.futures import ThreadPoolExecutor
from fast_preview import first_look, read_cached, save_cached
output_lock=Lock()
def send(kind,**v):
    with output_lock:print(json.dumps(dict(event=kind,**v),ensure_ascii=True),flush=True)
def image(name,a):
    target=Path(name+'.png');temp=target.with_suffix('.tmp');Image.fromarray(a).save(temp,format='PNG',compress_level=1);temp.replace(target);return target.name

def linear_dng_pixels(src, cancelled):
    height, width = src.shape[:2]
    target = Path('render.pixels')
    temporary = target.with_suffix('.partial')
    codes = np.arange(65536, dtype=np.float32) / 65535
    table = np.rint(eng.decode(codes) * 1023).astype(np.uint16)
    samples = width * 3
    groups = samples // 4
    row_bytes = (samples * 10 + 7) // 8
    try:
        with temporary.open('wb') as stream:
            for top in range(0, height, 32):
                if cancelled(): raise InterruptedError()
                band = table[src[top:top + 32]].reshape(-1, samples)
                packed = np.empty((len(band), row_bytes), np.uint8)
                pixels = band[:, :groups * 4].reshape(len(band), groups, 4)
                octets = packed[:, :groups * 5].reshape(len(band), groups, 5)
                octets[..., 0] = pixels[..., 0] >> 2
                octets[..., 1] = (pixels[..., 0] << 6) | (pixels[..., 1] >> 4)
                octets[..., 2] = (pixels[..., 1] << 4) | (pixels[..., 2] >> 6)
                octets[..., 3] = (pixels[..., 2] << 2) | (pixels[..., 3] >> 8)
                octets[..., 4] = pixels[..., 3]
                if samples % 4:
                    remainder = band[:, groups * 4:]
                    bits = (remainder[..., None] >> np.arange(9, -1, -1)) & 1
                    packed[:, groups * 5:] = np.packbits(bits.reshape(len(band), -1), axis=1)
                stream.write(packed.tobytes())
        if cancelled(): raise InterruptedError()
        temporary.replace(target)
        return target.name, width, height
    finally:
        temporary.unlink(missing_ok=True)

def mask_sheet(photo,scan,anchor,cancel):
    frames=[]
    for layer,variant in inspection.MASK_CYCLE:
        if cancel():raise InterruptedError()
        frames.append(eng.fit_edge(inspection.draw_layer(photo,scan,layer,variant,anchor),192))
    return image('masks',np.vstack(frames))

def curve_tables(grade):
    axis=np.linspace(0,1,161,dtype='f');indices=(eng.decode(axis)*65536).astype('i').clip(0,65535)
    return [axis.tolist() if pts==darkroom.KNOTS else eng.encode(darkroom.curve(pts)[0][indices].astype('f')/65536).tolist() for pts in grade.curves]

def worker(path):
    path=Path(path).resolve()
    linear = path.suffix.lower() == '.dng' and eng.linear_dng.is_linear(path)
    if path.suffix.lower()=='.dng' and not linear:
        path=eng.raw_core.expand_dng(path,path.with_name('sensor.dng'))
    key=os.environ.get("JTL_PREVIEW_CACHE")
    cached=read_cached(path,key)
    initial=os.environ.get('JTL_INITIAL_PROFILE','vivid')
    if initial not in eng.PROFILES:initial='vivid'
    models={initial:eng.Engine(initial)};pool=ThreadPoolExecutor(max_workers=1);warmup=[]
    def warm(orientation):warmup.append(pool.submit(models[initial].session,orientation))
    quick=first_look(path,warm) if cached is None and not linear else None
    photo=cached or quick or eng.load(path)
    send('source',file=image('source',eng.display(photo.proxy[photo.crop])),method=photo.method,iso=photo.iso,quick=quick is not None)
    scans={};renders={};cancel=lambda:Path('cancel').exists();exact=None
    def refine():
        result=eng.load(path)
        save_cached(result,key)
        send('refined')
        return result
    for line in sys.stdin:
        try:
            cmd=json.loads(line);serial=int(cmd['id']);mode=cmd['profile'];assert mode in eng.PROFILES
            if quick is not None and exact is None and cmd.get("op") in ("exact","export"):exact=pool.submit(refine)
            if quick is not None and exact is not None and (exact.done() or cmd.get('op') in ('export','exact')):
                photo=exact.result();quick=None;scans.clear();renders.clear()
            if warmup:
                warmup.pop().result()
            if mode not in models:models[mode]=eng.Engine(mode)
            model=models[mode]
            values=cmd.get('grade',{}).copy()
            if 'curves' in values:values['curves']=tuple(tuple(map(int,q)) for q in values['curves'])
            grade=darkroom.Grade(**values);edge=int(cmd.get('edge',512));action=cmd.get('op','preview');scan=scans.get(mode)
            if scan is None or scan[0]!=grade:
                scan=model.analyze_preview(photo,grade);scans[mode]=scan;renders.pop(mode,None)
            if cancel():raise InterruptedError()
            if action=='motion':
                send('motion',id=serial,file=mask_sheet(photo,scan,cmd.get('anchor',[.5,.5]),cancel),count=len(inspection.MASK_CYCLE));continue
            if action=='scope':
                kind=cmd['layer'];index=int(cmd.get('variant',0));anchor=cmd.get('anchor',[.5,.5]);arr=inspection.draw_layer(photo,scan,kind,index,anchor)
                detail={}
                if kind=='routing':
                    table=scan[4]['routing_'+str(index)][0];row=min(table.shape[0]-1,int(anchor[1]*table.shape[0]));col=min(table.shape[1]-1,int(anchor[0]*table.shape[1]));detail={'text':f'语义 {row+1} · 图像 {col+1} · 权重 {table[row,col]:.4f}'}
                send('layer',id=serial,file=image('layer-'+str(serial%2),arr),**detail);continue
            if action=='export':
                progress=lambda n,total:send('progress',id=serial,value=n*100//max(1,total))
                if cmd.get('format')=='dng':
                    pixels,w,h=eng.export(model,photo,grade,scan[2],Path.cwd(),progress,cancel,
                                          consume=linear_dng_pixels)
                    send('exported',id=serial,profile=mode,pixels=pixels,width=w,height=h)
                else:
                    file=eng.export(model,photo,grade,scan[2],Path.cwd(),progress,cancel)
                    send('exported',id=serial,profile=mode,tiff=file.name,jpeg=file.with_suffix('.jpg').name)
                continue
            if mode not in renders or renders[mode][0]!=edge:
                send('analysis',id=serial,file=image('proxy-'+mode,scan[1]),source=image('pre-'+mode,scan[3]))
                scan,edge,view,base=model.render_preview(photo,scan,edge,cancel);scans[mode]=scan
                renders[mode]=(edge,image('view-'+mode,view),image('input-'+mode,base));
            send('view',id=serial,file=renders[mode][1],source=renders[mode][2],tables=curve_tables(grade),quick=quick is not None);
            if quick is not None and exact is None:exact=pool.submit(refine)
        except InterruptedError:send('cancelled',id=serial)
        except Exception as e:send('error',id=serial,text=str(e))
    pool.shutdown(wait=True)
    models.clear()
    ct.CDLL(os.path.join(os.environ['JTL_LIB'],'libjtlbayer.so')).jtl_release_bayer()
if __name__=='__main__':
    try:worker(sys.argv[1])
    except Exception as e:send('error',id=0,text=str(e));sys.exit(1)
