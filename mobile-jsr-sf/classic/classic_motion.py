import cv2
import numpy as np


GREEN_LPF = np.array([[1,3,3,1],[3,41,41,3],[3,41,41,3],[1,3,3,1]],np.float32)
GREEN_HPF = np.array([[-1,2,-1],[-2,4,-2],[-1,2,-1]],np.float32)
GREEN_CROSS = np.array([[0,1,0],[1,4,1],[0,1,0]],np.float32)
GREEN_NEIGHBORS = np.array([[0,1,0],[1,0,1],[0,1,0]],np.float32)
GREEN_DETAIL = np.array([[-1,-2,-1],[-2,12,-2],[-1,-2,-1]],np.float32)


def green_parameters(desc,ch='G'):
    limits=[desc[f'hheld_lpf_p_clip{n}_{ch}_{side}'] for n in (1,2,3) for side in ('min','max')]
    return [*limits,desc['hheld_lpf_p_gain_'+ch],desc['hheld_lpf_p_core_'+ch]]


def raw_reference_sites(raw,settings,direct=False):
    black,gain,inverse,scale,low,high=settings
    def code(y,x,c):
        if direct:
            return raw[y::2,x::2].astype(np.int32)
        v=raw[y::2,x::2].astype(np.float32)*scale[c]+np.float32(black[c])
        return (np.floor(v*4+.5).astype(np.int32)>>4)<<2
    red,top,bottom,blue=code(0,0,0),code(0,1,1),code(1,0,1),code(1,1,2)
    peak=(red-black[0])*gain[0]>>8
    peak=np.maximum(peak,(np.maximum(top,bottom)-black[1])*gain[1]>>8)
    peak=np.maximum(peak,(blue-black[2])*gain[2]>>8)
    def correct(samples,c):
        recovered=np.clip((peak*inverse[c]>>11)+black[c],low,high)
        return np.where(samples<=low,samples,recovered)
    return [correct(red,0),correct(top,1),correct(bottom,1),correct(blue,2)]


def green_sites(sites):
    red,top,bottom,blue=sites
    shape=tuple(2*n for n in red.shape)
    green=np.zeros(shape,np.float32)
    green[::2,1::2],green[1::2,::2]=top,bottom
    colour=np.zeros(shape,np.float32)
    colour[::2,::2]=np.minimum(red,16383)
    colour[1::2,1::2]=np.minimum(blue,16383)
    return green,colour

def green_base(sparse):
    total=cv2.filter2D(sparse,-1,GREEN_LPF,anchor=(2,1),borderType=cv2.BORDER_REPLICATE)
    return ((total.astype(np.uint32)*682)>>16).astype(np.int32)


def green_detail(base,parameters,high):
    inner=np.minimum(base,16383).astype(np.float32)
    def direction(k):
        return np.clip(cv2.filter2D(inner,-1,k,borderType=cv2.BORDER_REPLICATE),-16383,16383).astype(np.int32)
    h,v=direction(GREEN_HPF),direction(GREEN_HPF.T)
    signal=np.where(abs(h)>abs(v),h,v)*parameters[6]>>7
    signal=signal.astype(np.int16).astype(np.int32)
    signal=np.sign(signal)*np.maximum(abs(signal)-parameters[7],0)
    for low,upper in ((parameters[0],parameters[1]),(parameters[2],parameters[3])):
        left=low+(np.clip(signal-low,-32768,32767)>>1)
        right=upper+(np.clip(signal-upper,-32768,32767)>>1)
        signal=np.clip(signal,left,right)
    return np.clip(base+np.clip(signal,parameters[4],parameters[5]),0,high)


def directional_green_base(green,colour):
    rim=cv2.BORDER_REPLICATE
    taps=np.array([[1,0,-2,0,1]],np.float32)
    pair=np.array([[1,0,1]],np.float32)
    def direction(kernel,image):
        return (cv2.filter2D(image,-1,kernel,borderType=rim).astype(np.int32)+1)>>1
    gx,gy=abs(direction(taps,colour)),abs(direction(taps.T,colour))
    horizontal,vertical=direction(pair,green),direction(pair.T,green)
    cross=(cv2.filter2D(green,-1,GREEN_NEIGHBORS,borderType=rim).astype(np.int32)+2)>>2
    centre=green+np.where(gx<gy,horizontal,np.where(gx>gy,vertical,cross))
    base=(cv2.filter2D(centre.astype(np.float32),-1,GREEN_CROSS,borderType=rim).astype(np.int32)+4)>>3
    return base


def detail_a(base,desc,ch,high):
    rim=cv2.BORDER_REPLICATE
    inner=np.minimum(base,16383).astype(np.float32)
    lap=(cv2.filter2D(inner,-1,GREEN_DETAIL,borderType=rim).astype(np.int32)+8)>>4
    gain=desc['hheld_lpf_bufa_p_gain_' + ch]
    dead=desc['hheld_lpf_bufa_p_core_' + ch]
    signal=(lap*gain>>7).astype(np.int16).astype(np.int32)
    signal=np.sign(signal)*np.maximum(abs(signal)-dead,0)
    return np.clip(base+np.clip(signal,desc['hheld_lpf_bufa_p_clip_'+ch+'_min'],desc['hheld_lpf_bufa_p_clip_'+ch+'_max']),0,high)


CHROMA_LPF = np.outer([1,3,3,1],[1,3,3,1]).astype(np.float32)
CHROMA_AVERAGE = np.ones((2,2),np.float32)


def chroma_channels(sites,settings,desc):
    from classic_merge import blend_chroma_candidates
    black,gain,_,_,_,high=settings
    offset=black>>2
    rim=cv2.BORDER_REPLICATE
    alpha=desc['hheld_bs_alpha']
    planes=[]
    for index,source in enumerate(sites):
        y,x=divmod(index,2)
        c=y+x
        source=source.astype(np.float32)
        small=cv2.boxFilter(source,-1,(5,5),normalize=False,borderType=rim)
        ring=cv2.boxFilter(source,-1,(7,7),normalize=False,borderType=rim)-small
        edge=ring.astype(np.uint32)*2730>>16
        centre=small.astype(np.uint32)*2621>>16
        smooth=(edge*alpha+centre*(8-alpha))>>3
        cap=high if c==1 else 16383+offset[c]
        def lift(data):
            sparse=np.zeros(tuple(n*2 for n in data.shape),np.float32)
            sparse[y::2,x::2]=data
            z=cv2.filter2D(sparse,-1,CHROMA_LPF,anchor=(2,1),borderType=rim)
            return np.clip(z.astype(np.int32)>>4,offset[c],cap)-offset[c]
        planes.append((lift(source),lift(smooth)))
    def signed(a):
        return a.astype(np.int16).astype(np.int32)
    for c,index in ((0,0),(2,3)):
        ratio=256*gain[1]//gain[c]
        def neutral(g):
            return np.clip(g*ratio>>8,0,16383)
        u,v=neutral(planes[1][0]),neutral(planes[2][0])
        delta=signed(planes[index][0]-((u+v)>>1))
        threshold=abs(u-v)*desc['hheld_bs_gain']>>5
        def candidate(g):
            base=signed(planes[index][1]-neutral(g))
            err=signed(delta-base)
            return signed(base+np.sign(err)*np.minimum(abs(err),2*np.maximum(abs(err)-threshold,0)))
        yield c,ratio,blend_chroma_candidates(candidate(planes[1][1]),candidate(planes[2][1])).astype(np.int32)


def reference_planes(raw,settings,desc,direct=False):
    sites=raw_reference_sites(raw,settings,direct)
    green,colour=green_sites(sites)
    a=directional_green_base(green,colour)
    b=green_base(green)
    high=settings[5]
    yield 1,detail_a(a,desc,'G',high),green_detail(b,green_parameters(desc,'G'),high)
    offset=settings[0]>>2
    for c,ratio,chroma in chroma_channels(sites,settings,desc):
        avg=cv2.filter2D(chroma.astype(np.float32),-1,CHROMA_AVERAGE,anchor=(0,1),borderType=cv2.BORDER_REPLICATE).astype(np.int32)>>2
        def compose(luma,colour):
            weighted=((luma-offset[1])*ratio)>>8
            return np.clip(weighted+(colour+offset[c]).astype(np.int16).astype(np.int32),0,high)
        yield c,detail_a(compose(a,avg),desc,'RB',high),green_detail(compose(b,chroma),green_parameters(desc,'RB'),high)


def write_motion_phases(motion,raw,red,first,settings,desc,reference_codes=None):
    h,w=raw.shape
    if h<82 or w<128 or not desc['hheld_bs_sw']:
        return
    dy,dx=(-1 if red&2 else 1),(-1 if red&1 else 1)
    canonical=motion[:,::dy,::dx]
    rows=canonical.shape[1]//2
    start=h-(first//2+rows) if red&2 else first//2
    y0,y1=max(3,start),min(h-2,start+rows)
    if y1<=y0:
        return
    coords=np.arange(y0,y1)
    top=max(0,(int(np.clip(y0,8,h-10))-14)&~1)
    end=min(h,(int(np.clip(y1-1,9,h-10))+16)&~1)
    source=raw if reference_codes is None else reference_codes
    for c,a,b in reference_planes(source[::dy,::dx][top:end],settings,desc,reference_codes is not None):
        for phase,values in enumerate((a,b)):
            yy=np.clip(coords,9-phase,h-10)
            xx=np.clip(np.arange(3,w-2),9,w-10+phase)
            field=canonical[c,phase::2,1-phase::2]
            field[y0-start:y1-start,3:w-2]=(values[yy[:,None]-top,xx]-settings[0][c])/settings[3][c]
