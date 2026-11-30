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

def linear_dng_pixels(tiff, cancelled):
    import tifffile
    src = tifffile.memmap(tiff, mode='r')
    height, width = src.shape[:2]
    target = Path('render.pixels')
    with target.open('wb') as stream:
        shifts = np.arange(9, -1, -1, dtype=np.int32)
        for top in range(0, height, 32):
            if cancelled(): raise InterruptedError()
            strip = src[top:top + 32].astype(np.float32) / 65535
            linear = np.where(strip <= .04045, strip / 12.92, ((strip + .055) / 1.055) ** 2.4)
            values = np.rint(linear * 1023).astype(np.uint16)
            bits = (values[..., None] >> shifts) & 1
            stream.write(np.packbits(bits.reshape(len(strip), -1), axis=1).tobytes())
    return target.name, width, height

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
    if path.suffix.lower()=='.dng':
        decompress=ct.CDLL(os.path.join(os.environ['JTL_LIB'],'libjtlbayer.so')).jtl_expand
        decompress.argtypes=[ct.c_char_p,ct.c_char_p];decompress.restype=ct.c_int
        expanded=path.with_name('sensor.dng');status=decompress(os.fsencode(path),os.fsencode(expanded))
        if status<0:raise ValueError('读取 DNG 压缩数据失败')
        if status:path=expanded
    key=os.environ.get("JTL_PREVIEW_CACHE")
    cached=read_cached(path,key)
    initial=os.environ.get('JTL_INITIAL_PROFILE','vivid')
    if initial not in eng.PROFILES:initial='vivid'
    models={initial:eng.Engine(initial)};pool=ThreadPoolExecutor(max_workers=1);warmup=[]
    def warm(orientation):warmup.append(pool.submit(models[initial].session,orientation))
    quick=first_look(path,warm) if cached is None else None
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
                file=eng.export(model,photo,grade,scan[2],Path.cwd(),lambda n,total:send('progress',id=serial,value=n*100//max(1,total)),cancel)
                jpeg=file.with_suffix('.jpg')
                if cmd.get('format')=='dng':
                    try:
                        pixels,w,h=linear_dng_pixels(file,cancel)
                        send('exported',id=serial,profile=mode,pixels=pixels,width=w,height=h)
                    finally:
                        file.unlink(missing_ok=True);jpeg.unlink(missing_ok=True)
                else:send('exported',id=serial,profile=mode,tiff=file.name,jpeg=jpeg.name)
                continue
            if mode not in renders or renders[mode][0]!=edge:
                send('analysis',id=serial,file=image('proxy-'+mode,scan[1]),source=image('pre-'+mode,scan[3]))
                if edge>512:
                    send('masks',id=serial,file=mask_sheet(photo,scan,cmd.get('anchor',[.5,.5]),cancel),count=len(inspection.MASK_CYCLE))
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
