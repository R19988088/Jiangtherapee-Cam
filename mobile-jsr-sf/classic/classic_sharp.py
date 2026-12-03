import cv2
import numpy as np

BORDER = cv2.BORDER_REPLICATE
LAP12 = np.array([[-1,-2,-1],[-2,12,-2],[-1,-2,-1]], np.float32)
LAP8 = np.array([[-1,-1,-1],[-1,8,-1],[-1,-1,-1]], np.float32)
GAUSS = np.array([[1,2,1],[2,4,2],[1,2,1]], np.float32)

def core(v,gain,shift,dead):
    v=np.floor(v*(gain*(2.**-shift)))
    return np.sign(v)*np.maximum(np.abs(v)-dead,0)

def clipped(v,d,gain,dead,clip,ch):
    lim=d[clip+'.'+ch]
    scaled=(v.astype(np.int32)*d[gain+'.'+ch])>>7
    scaled=scaled.astype(np.int16).astype(np.int32)
    value=np.sign(scaled)*np.maximum(np.abs(scaled)-d[dead+'.'+ch],0)
    return np.clip(value,-lim,lim).astype(np.float32)

def input_codes(meta, desc):
    cfa=np.asarray(meta['cfa'])
    black=np.asarray(meta['black'],np.float64).ravel()
    wb=np.asarray(meta['wb'],np.float64).ravel()
    white=int(np.max(meta['white']))
    unit=2.**(14-white.bit_length())
    ob=np.array([4*int(np.floor(black[cfa==ch].mean()*unit*.25)) for ch in 'RGB'],np.int32)
    gain=np.array([int(np.clip(np.floor(256*wb[cfa==ch].mean()+.5),256,2047)) for ch in 'RGB'],np.int32)
    scale=((min(16383.,white*unit)-ob)/meta['working_white']).astype(np.float32)
    if not np.all(scale>0):
        raise ValueError('RAW 黑白电平无法转换到重建工作范围')
    return ob,gain,524288//gain,scale,int(desc['hheld_SaturationClip_L']),int(desc['hheld_SaturationClip_H'])


def motion_ratios(gain):
    red, green, blue = map(int, gain)
    return (256 * green // red, 256 * green // blue)


def deposit_phase(plane, settings):
    ob,gain,inverse,scale,lo,hi=settings
    words=np.clip(np.floor((plane*scale[:,None,None]+ob.astype(np.float32)[:,None,None])*.25+.5),0,65535).astype(np.int32)
    native=(words<<2)&65535
    source=np.pad(native,((0,0),(1,1),(1,1)),mode='edge')
    r=source[0,:-1,:-1]
    top=source[1,:-1,1:]
    bottom=source[1,1:,:-1]
    b=source[2,1:,1:]
    def scaled(v,c):
        return ((v-ob[c]).astype(np.int16).astype(np.int32)*gain[c])>>8
    peak=np.maximum(scaled(r,0),np.maximum(scaled(np.maximum(top,bottom),1),scaled(b,2)))
    def correct(v,c):
        restored=np.clip(((peak*inverse[c])>>11)+ob[c],lo,hi)
        return np.where(v<=lo,v,restored)
    red=correct(r,0)[1:,1:]
    green=correct(top,1)[1:,:-1]+correct(bottom,1)[:-1,1:]
    blue=correct(b,2)[:-1,:-1]
    return np.stack((red,green,blue)).astype(np.float32)


def filter_phase(base,motion,weight,desc,green):
    ch='G' if green else 'RB'
    native_max=32767 if green else 16383
    ceiling=96000 if green else 48000
    def rounded_filter(plane,taps):
        return np.floor((cv2.filter2D(plane,-1,taps,borderType=BORDER)+8)*.0625)
    low=rounded_filter(base,GAUSS)
    high=clipped(rounded_filter(np.clip(base,0,native_max),LAP8),desc,
                 'hheld_Ghpf_gain','hheld_Ghpf_coreth','hheld_Ghpf_clip',ch)
    mid=np.clip(low+high,0,ceiling)
    post=clipped(rounded_filter(np.clip(mid,0,native_max),LAP12),desc,
                 'hheld_post_ap_gain','hheld_Gpost_coreth','hheld_Ghpf_clip_post',ch)
    static=(mid+post).astype(np.int32)
    moving=motion.astype(np.int32)*(2 if green else 1)
    return np.clip((static*weight+moving*(256-weight))>>8,0,ceiling).astype(np.float32)

def shifted(a,dy,dx):
    h,w=a.shape
    return a[np.clip(np.arange(h)+dy,0,h-1)[:,None],np.clip(np.arange(w)+dx,0,w-1)]

def finish_rb_planes(horizontal, vertical, delta, desc, white):
    horizontal = np.floor(horizontal)
    vertical = np.floor(vertical)
    hc = np.clip(horizontal, 0, 16383)
    vc = np.clip(vertical, 0, 16383)
    lap_h = 2 * hc - shifted(hc, 0, -1) - shifted(hc, 0, 1)
    lap_v = 2 * vc - shifted(vc, -1, 0) - shifted(vc, 1, 0)
    high = lap_h + shifted(lap_h, delta, 0) + lap_v + shifted(lap_v, 0, delta)
    h = np.floor((horizontal + shifted(horizontal, delta, 0) + 2) * .25)
    v = np.floor((vertical + shifted(vertical, 0, delta) + 2) * .25)
    limit = desc['hheld_rawbuf_h_clip.RB']
    detail = core(high, desc['hheld_rawbuf_h_gain.RB'], 12, desc['hheld_rawbuf_coreth.RB'])
    return np.minimum(np.clip(h + v + np.clip(detail, -limit, limit), 1, 16383), white)


def finish_green_phase(base, opposite, dy, dx, own_carry, desc, white):
    base = np.floor(base)
    opposite = np.floor(opposite)
    filtered = cv2.filter2D(np.clip(base, 0, 32767), -1, LAP12, borderType=BORDER)
    high = core(np.floor((filtered + 1) * .5), desc['hheld_rawbuf_h_gain.G'],
                12, desc['hheld_rawbuf_coreth.G'])
    limit = desc['hheld_rawbuf_h_clip.G']
    own = np.floor((base + 1) * .5)
    cross = np.floor((opposite + shifted(opposite, 0, dx) + shifted(opposite, dy, 0)
                      + shifted(opposite, dy, dx) + 4) * .125)
    high_word = np.floor((own + cross + np.clip(high, -limit, limit) + 1) * .5)
    carry = own if own_carry else cross
    packed = np.minimum(np.clip(high_word, 1, 16383) + np.remainder(carry, 4) * .25, white)
    return packed, high_word


def output_bands(height, limit, red_row):
    rows = limit // 144 * 144
    if rows == 0:
        yield from ((y, min(height, y+limit)) for y in range(0, height, limit))
        return
    first = height % 144 if red_row else 0
    if first:
        yield 0, first
    for y in range(first, height, rows):
        yield y, min(height, y+rows)


def finish_rb_carry(a, b, green_word, first_row, height, vertical, inset):
    rows, width = a.shape
    y = np.arange(first_row, first_row+rows)[:,None]
    x = np.arange(width)
    def bounds(coord, length, step):
        start=np.where((coord>=inset)&(coord<length-inset),inset,0)
        origin=start+(coord-start)//step*step
        return origin,np.minimum(length-start-origin,step)+2
    ty,th=bounds(y,height,72)
    tx,tw=bounds(x,width,108)
    halfword = 2 * ((y-ty+1)*110 + (x-tx+1))
    hy, hx = np.divmod(halfword, 110)
    touched = (hy<th) & (hx<tw)
    inner = touched & (hy>0) & (hy<th-1) & (hx>0) & (hx<tw-1)
    iy = np.clip(ty+hy-1-first_row, 0, rows-1)
    ix = np.clip(tx+hx-1, 0, width-1)
    next_value = a[np.minimum(iy+1,rows-1),ix] if vertical else a[iy,np.maximum(ix-1,0)]
    predictor = np.floor((np.floor(a[iy,ix])+np.floor(next_value)+2)*.25)
    border = np.clip(np.floor(b[iy,ix]), 0, 16383)
    return np.remainder(np.where(inner,predictor,np.where(touched,border,green_word)),4)*.25


def final_mosaic(sr,bs,alpha,desc,cfa,settings,*,first=0,image_height=None,phase_inset=4):
    by,bx=divmod(cfa.index('R'),2)
    sy,sx=(-1 if by else 1),(-1 if bx else 1)
    rows=sr.shape[1]
    height=rows if image_height is None else image_height
    native_first=(height-first-rows if by else first)//2
    sr=sr[:,::sy,::sx]
    bs=bs[:,::sy,::sx]
    alpha=alpha[::sy,::sx]
    planes=[]
    ob,_,_,scale,_,_=settings
    for sl in (np.s_[::2,1::2],np.s_[1::2,::2]):
        base=deposit_phase(sr[(slice(None),)+sl],settings)
        weight=np.floor(alpha[sl]*256+.5).astype(np.int32)
        lanes=[]
        for c in range(3):
            motion=np.floor(bs[c][sl]*scale[c]+np.float32(ob[c])+.5)
            lanes.append(filter_phase(base[c],motion,weight,desc,c==1))
        planes.append(lanes)
    packed=assemble_mosaic(planes,desc,16383.75,native_first,height//2,phase_inset)
    for y,x in np.ndindex(2,2):
        c=((0,1),(1,2))[y][x]
        packed[y::2,x::2]=(packed[y::2,x::2]-ob[c])/scale[c]
    return packed[::sy,::sx]


def assemble_mosaic(planes,desc,white,native_first,height,phase_inset=0):
    a,b=planes
    ga,gb=a[1],b[1]
    out=np.empty((2*ga.shape[0],2*ga.shape[1]),np.float32)
    out[::2,1::2],_=finish_green_phase(ga,gb,-1,1,True,desc,white)
    out[1::2,::2],gb_word=finish_green_phase(gb,ga,1,-1,False,desc,white)
    for c,sl,delta in ((2,np.s_[1::2,1::2],1),(0,np.s_[::2,::2],-1)):
        h,v=(a[c],b[c]) if delta==1 else (b[c],a[c])
        high=finish_rb_planes(h,v,delta,desc,white)
        carry=finish_rb_carry(a[c],b[c],gb_word,native_first,height,delta==1,phase_inset)
        out[sl]=np.minimum(high+carry,white)
    return out
