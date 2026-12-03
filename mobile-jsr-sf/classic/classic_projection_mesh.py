import numpy as np


def residual_axis(points, origin, pitch, count):
    start = 2*origin+pitch
    stride = 2*pitch
    idx = (points-start)//stride
    lo = np.clip(idx,0,count-1)
    hi = np.clip(idx+1,0,count-1)
    weight = (points-start-lo*stride).astype('f4') / np.float32(stride)
    return lo, hi, weight


def residual(grid, x, y, desc):
    iy,jy,fy = residual_axis(y,desc['bm_ref_roi_ys'],desc['bm_subpitch_h'],grid.shape[0])
    ix,jx,fx = residual_axis(x,desc['bm_ref_roi_xs'],desc['bm_subpitch_w'],grid.shape[1])
    a,b = np.float32(1)-fx,np.float32(1)-fy
    return ((a*b)*grid[iy,ix]+(fx*b)*grid[iy,jx])+((a*fy)*grid[jy,ix]+(fx*fy)*grid[jy,jx])


def radial_factor(radius2, profile):
    unit, c0, c2, c4, c6, _, _ = profile
    z = radius2/np.float32(unit*unit)
    z2 = z*z
    return (((c2*z+c4*z2)+c6*(z2*z))+np.float32(1))/(c0+np.float32(1))


def optical_profile(desc):
    fields = ('G0','G2','G4','G6','center_x','center_y')
    if desc.get('dist_DCpix',0)>0 and all('dist_'+k in desc for k in fields):
        return (int(desc['dist_DCpix']), *(np.float32(desc['dist_'+k])/np.float32(32768)
                for k in fields[:4]), np.float32(desc['dist_center_x']), np.float32(desc['dist_center_y']))


def forward_optics(x, y, profile):
    if profile is None:
        return x,y
    cx,cy = profile[-2:]
    ax,ay = x-cx,y-cy
    factor = radial_factor(ax*ax+ay*ay,profile)
    return cx+ax*factor,cy+ay*factor


def project_points(x, y, h):
    h = np.asarray(h,np.float32)
    den = (h[2,0]*x+h[2,1]*y)+h[2,2]
    if np.any(np.abs(den)<np.float32(1e-10)):
        raise ValueError('配准变换在投影块内出现奇点')
    inv = np.float32(1)/den
    sx = ((h[0,0]*x+h[0,1]*y)+h[0,2])*inv
    sy = ((h[1,0]*x+h[1,1]*y)+h[1,2])*inv
    return sx,sy


def reverse_optics(sx, sy, profile):
    if profile is None:
        return sx,sy
    unit, _, _, _, _, cx, cy = profile
    i = np.arange(unit+100,dtype='f4')
    factors = radial_factor(i*i,profile)
    knots = (i*i)*(factors*factors)
    gains = np.float32(1)/factors
    knots[0] = gains[0] = 0
    if np.any(np.diff(knots)<=0):
        raise ValueError('畸变标定的反向半径表无效')
    ax,ay = sx-cx,sy-cy
    r2 = ax*ax+ay*ay
    ix = np.clip(np.searchsorted(knots,r2,side='right')-1,0,len(knots)-2)
    factor = gains[ix]+((gains[ix+1]-gains[ix])*(r2-knots[ix]))/(knots[ix+1]-knots[ix])
    return cx+ax*factor,cy+ay*factor


def transform(x, y, h, profile=None):
    x,y = forward_optics(x,y,profile)
    return reverse_optics(*project_points(x,y,h),profile)


def displacement_field(alignment, w, h, red, desc, *, floating=False):
    nx,ny = (2*w-16)//64,(2*h-16)//64
    y,x = np.indices((ny,nx),dtype=np.int32)*64+40
    if red & 1:
        x = 2*w-1-x
    if red & 2:
        y = 2*h-1-y
    # Non-RGGB orientations are expressed in the input's physical coordinates.
    xx,yy = x.astype('f4')*np.float32(.5),y.astype('f4')*np.float32(.5)
    profile = optical_profile(desc)
    result = np.zeros((len(alignment.frames),ny,nx,2),np.float32 if floating else np.int32)
    for f,frame in enumerate(alignment.frames):
        if frame.is_ref or frame.rejected:
            continue
        mat = frame.homography_2x_ref_to_src.copy()
        mat[:2,2] *= .5
        mat[2,:2] *= 2
        sx,sy = transform(xx,yy,mat,profile)
        for axis,(pos,warped,raw,flip) in enumerate(((xx,sx,frame.subroi_residual_dx_2x,red&1),
                                                    (yy,sy,frame.subroi_residual_dy_2x,red&2))):
            native_res = residual(raw*np.float32(-.5),x,y,desc)
            move = ((pos-warped)+native_res)*np.float32(2)
            value = -move if flip else move
            result[f,:,:,axis] = value if floating else (value*np.float32(32768)).astype(np.int32)
    return result
