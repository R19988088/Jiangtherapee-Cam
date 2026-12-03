from __future__ import annotations

from dataclasses import dataclass
from typing import Dict, List, Tuple

import numpy as np
from numba import njit, prange

from dsp_tables import RawFrameMeta, ClassicTables
from classic_homography import fit_matrix as solve_dlt_homography_4f3a0, fit_registration
from classic_projection_mesh import optical_profile
from classic_registration_plane import global_costs, registration_guides, registration_plane
from classic_residual import filter_residuals, reliable_matches


@dataclass
class FrameAlignmentResult:
    frame_idx: int
    is_ref: bool
    rejected: bool
    rough_dx_1x: float
    rough_dy_1x: float
    homography_2x_ref_to_src: np.ndarray
    subroi_dx_1x: np.ndarray
    subroi_dy_1x: np.ndarray
    subroi_residual_dx_2x: np.ndarray
    subroi_residual_dy_2x: np.ndarray
    subroi_valid: np.ndarray
    valid_block_count: int
    inlier_block_count: int
    rms_homography_err_1x: float
    mesh_src_x_2x: np.ndarray
    mesh_src_y_2x: np.ndarray


@dataclass
class Stage1AlignmentOutput:
    ref_idx: int
    grid_nx: int
    grid_ny: int
    grid_pitch_2x: int
    grid_origin_2x: int
    frames: List[FrameAlignmentResult]
    valid_frame_count: int


@njit(parallel=True, cache=True)
def build_vst_halfres_luma(
    raw_u16: np.ndarray,
    ob_r_12b: int,
    ob_gr_12b: int,
    ob_gb_12b: int,
    ob_b_12b: int,
    wb_r_q8: int,
    wb_b_q8: int,
    wb_gr_q8: int,
    wb_gb_q8: int,
    vst_table_4096: np.ndarray,
) -> np.ndarray:


    H2 = raw_u16.shape[0] // 2
    W2 = raw_u16.shape[1] // 2
    y_half = np.empty((H2, W2), dtype=np.int16)

    for y in prange(H2):
        y0 = 2 * y
        y1 = y0 + 1
        for x in range(W2):
            x0 = 2 * x
            x1 = x0 + 1
            r12 = (int(raw_u16[y0, x0]) >> 2) - ob_r_12b
            gr12 = (int(raw_u16[y0, x1]) >> 2) - ob_gr_12b
            gb12 = (int(raw_u16[y1, x0]) >> 2) - ob_gb_12b
            b12 = (int(raw_u16[y1, x1]) >> 2) - ob_b_12b

            gr12 = (gr12 * wb_gr_q8) >> 8
            gb12 = (gb12 * wb_gb_q8) >> 8
            r_wb = (r12 * wb_r_q8) >> 8
            b_wb = (b12 * wb_b_q8) >> 8

            if r_wb < 0:
                r_wb = 0
            elif r_wb > 4095:
                r_wb = 4095
            if gr12 < 0:
                gr12 = 0
            elif gr12 > 4095:
                gr12 = 4095
            if gb12 < 0:
                gb12 = 0
            elif gb12 > 4095:
                gb12 = 4095
            if b_wb < 0:
                b_wb = 0
            elif b_wb > 4095:
                b_wb = 4095

            vr = int(vst_table_4096[r_wb])
            vgr = int(vst_table_4096[gr12])
            vgb = int(vst_table_4096[gb12])
            vb = int(vst_table_4096[b_wb])
            y_half[y, x] = (vr + vgr + vgb + vb + 2) >> 2
    return y_half


@njit(parallel=True, cache=True)
def box_downsample_2x2(src: np.ndarray) -> np.ndarray:

    H2 = src.shape[0] // 2
    W2 = src.shape[1] // 2
    dst = np.empty((H2, W2), dtype=np.int16)
    for y in prange(H2):
        y0 = 2 * y
        for x in range(W2):
            x0 = 2 * x
            dst[y, x] = (int(src[y0, x0]) + int(src[y0, x0 + 1]) + int(src[y0 + 1, x0]) + int(src[y0 + 1, x0 + 1]) + 2) >> 2
    return dst


@njit(cache=True)
def compute_sad_surface(
    ref_img: np.ndarray,
    src_img: np.ndarray,
    xs: int,
    ys: int,
    w: int,
    h: int,
    thin_x: int,
    thin_y: int,
    center_dx: int,
    center_dy: int,
    radius: int,
    step: int,
) -> np.ndarray:


    H, W = ref_img.shape
    n_pt = radius // step
    dim = 2 * n_pt + 1
    surf = np.full((dim, dim), 0x3FFFFFFF, dtype=np.int64)

    for j in range(dim):
        dy = center_dy + (j - n_pt) * step

        y_start = ys
        y_end = ys + h
        if y_start + dy < 0 or y_end + dy > H or y_start < 0 or y_end > H:
            continue
        for i in range(dim):
            dx = center_dx + (i - n_pt) * step
            x_start = xs
            x_end = xs + w
            if x_start + dx < 0 or x_end + dx > W or x_start < 0 or x_end > W:
                continue
            acc = np.int64(0)
            for ry in range(y_start, y_end, thin_y):
                sy = ry + dy
                for rx in range(x_start, x_end, thin_x):
                    d = int(ref_img[ry, rx]) - int(src_img[sy, rx + dx])
                    acc += d if d >= 0 else -d
            surf[j, i] = acc
    return surf


def parabolic_subpixel_16162(s_m1: float, s_0: float, s_p1: float) -> Tuple[float, float]:


    curv = (s_m1 + s_p1) - 2.0 * s_0
    if curv <= 1e-6:
        return 0.0, 0.0
    delta = (s_m1 - s_p1) / (2.0 * curv)
    if delta < -0.5:
        delta = -0.5
    elif delta > 0.5:
        delta = 0.5
    return float(delta), float(curv)


def near_min_centroid_19d40(surf: np.ndarray, near_rate: int = 4) -> Tuple[float, float, int]:


    min_val = int(np.min(surf))
    if min_val >= 0x3FFFFFFF:
        c = surf.shape[0] // 2
        return float(c), float(c), 999

    th = min_val + max(1, (min_val * near_rate) >> 6)
    ys, xs = np.where(surf <= th)
    count = int(len(xs))
    if count == 0:
        c = surf.shape[0] // 2
        return float(c), float(c), 999

    span = max(float(np.max(xs) - np.min(xs)), float(np.max(ys) - np.min(ys)))
    weights = 1.0 / (1.0 + (surf[ys, xs].astype(np.float64) - float(min_val)))
    wsum = float(np.sum(weights))
    cx = float(np.sum(xs * weights) / wsum)
    cy = float(np.sum(ys * weights) / wsum)
    return cx, cy, int(round(span))


@njit
def extrema(surface, bx, by):
    h, w = surface.shape
    count = 0
    first, second = 0xffffffff, 0xffffffff
    left, right, top, bottom = bx, bx, by, by
    for y in range(1, h-1):
        for x in range(1, w-1):
            value = surface[y,x]
            minimum = True
            for yy in range(y-1, y+2):
                for xx in range(x-1, x+2):
                    if surface[yy,xx] < value:
                        minimum = False
            if minimum:
                count += 1
                if value < first:
                    second, first = first, value
                else:
                    second = min(second, value)
                left, right = min(left,x), max(right,x)
                top, bottom = min(top,y), max(bottom,y)
    ratio = np.float32(0)
    if first != 0 and second != 0xffffffff:
        ratio = np.float32(second) / np.float32(first)
    bounds = (bx-left+1, by-top+1, right-bx+1, bottom-by+1) if count else (0,0,0,0)
    return count, ratio, bounds, max(right-left,bottom-top) if count else 99


@njit
def match_confidence(surface, bx, by):
    h, w = surface.shape
    count, _, _, span = extrema(surface, bx, by)
    center = int(surface[by,bx])
    previous_min = center
    previous_rise = 0
    curvature = 0
    for radius in range(1, min(5,(w-1)//2,(h-1)//2)+1):
        ring_min = 0xffffffff
        for y in range(max(0,by-radius), min(h,by+radius+1)):
            for x in range(max(0,bx-radius), min(w,bx+radius+1)):
                if max(abs(x-bx),abs(y-by)) == radius:
                    ring_min = min(ring_min, int(surface[y,x]))
        rise = np.int32(ring_min-previous_min)
        if radius > 1:
            curvature = np.int32(curvature + max(0,np.int32(rise-previous_rise)))
        previous_min, previous_rise = ring_min, rise
    ratio = np.float32(curvature) / np.float32(np.int32(max(center,100)))
    return count, np.float32(100)*ratio, span


@njit
def search_window(samples, current, x0, y0, tx, ty, thin_x, thin_y, bounds, points, step_q8):
    left, top, right, bottom = bounds
    origin_x, origin_y = left*points, top*points
    surface = np.empty(((top+bottom)*points+1,(left+right)*points+1),np.int64)
    source_h, source_w = current.shape
    sample_h, sample_w = samples.shape
    best = np.int64(0x100000000)
    peak_x, peak_y = 0, 0
    for row in range(1+2*max(top,bottom)*points):
        ky = (row+1)//2 * (1 if row%2==0 else -1)
        if ky < -origin_y or ky > bottom*points:
            continue
        iy, fy = divmod((y0+ty)*256-ky*step_q8, 256)
        for col in range(1+2*max(left,right)*points):
            kx = (col+1)//2 * (1 if col%2==0 else -1)
            if kx < -origin_x or kx > right*points:
                continue
            ix, fx = divmod((x0+tx)*256-kx*step_q8, 256)
            sad = np.int64(0)
            inside = (iy>=0 and ix>=0 and iy+(sample_h-1)*thin_y+1<source_h
                      and ix+(sample_w-1)*thin_x+1<source_w)
            for y in range(sample_h):
                sy = iy+y*thin_y
                sy0 = sy if inside else max(0,min(source_h-1,sy))
                sy1 = sy+1 if inside else max(0,min(source_h-1,sy+1))
                for x in range(sample_w):
                    sx = ix+x*thin_x
                    sx0 = sx if inside else max(0,min(source_w-1,sx))
                    value = int(current[sy0,sx0])
                    if fx or fy:
                        sx1 = sx+1 if inside else max(0,min(source_w-1,sx+1))
                        a = ((value*(256-fy) + int(current[sy1,sx0])*fy + 16)>>5) & 65535
                        b = ((int(current[sy0,sx1])*(256-fy) + int(current[sy1,sx1])*fy + 16)>>5) & 65535
                        value = (a*(256-fx)+b*fx+1024)>>11
                    sad += abs(int(samples[y,x])-value)
            sad &= 0xffffffff
            surface[origin_y+ky,origin_x+kx] = sad
            if sad < best:
                best, peak_x, peak_y = sad, kx, ky
    return surface, peak_x, peak_y


@njit
def expand_window(bounds, x, y, points):
    l,t,r,b = bounds
    return (l+int(x==-l*points),t+int(y==-t*points),
            r+int(x==r*points),b+int(y==b*points))


@njit
def near_center(surface, peak_x, peak_y, ox, oy, rate):
    value = int(surface[oy+peak_y,ox+peak_x])
    limit = (value + max(10, ((value*rate)&0xffffffff)>>10)) & 0xffffffff
    total, count, xx, yy = 0, 0, 0, 0
    for y in range(surface.shape[0]):
        for x in range(surface.shape[1]):
            v = int(surface[y,x])
            total += v
            if v<=limit:
                count += 1
                xx += x
                yy += y
    if not total & 0xffffffff or not count:
        return np.float32(0), np.float32(0)
    return (np.float32(xx)/np.float32(count)-np.float32(ox),
            np.float32(yy)/np.float32(count)-np.float32(oy))


@njit
def search_block(samples, current, x, y, tx, ty, thin_x, thin_y, controls):
    ir, ip, fr, fp, retries, clip, ratio_th, count_th, size_th, near = controls
    bounds = (1,1,1,1)
    for attempt in range(retries+1):
        surface, ix, iy = search_window(samples,current,x,y,tx,ty,thin_x,thin_y,bounds,ip,(ir//ip)*256)
        next_bounds = expand_window(bounds,ix,iy,ip)
        if bounds==next_bounds or attempt==retries:
            break
        bounds = next_bounds
    hx, hy = tx-ix*(ir//ip), ty-iy*(ir//ip)
    n, ratio, extent, _ = extrema(surface,bounds[0]*ip+ix,bounds[1]*ip+iy)
    if ratio > np.float32(ratio_th)/np.float32(16):
        extent = (1,1,1,1)
    width = max(extent)
    if (n<=0 or n>count_th or width>size_th) and ratio<=np.float32(ratio_th)/np.float32(16):
        return hx,hy,np.float32(hx),np.float32(hy),-99,np.float32(width*100),-1
    l,t,r,b = extent
    bounds = (min(clip,max(1,l)),min(clip,max(1,t)),min(clip,max(1,r)),min(clip,max(1,b)))
    for attempt in range(2):
        surface, sx, sy = search_window(samples,current,x,y,hx,hy,thin_x,thin_y,bounds,fp,(fr//fp)*4)
        next_bounds = expand_window(bounds,sx,sy,fp)
        if bounds==next_bounds or attempt==1:
            break
        bounds = next_bounds
    ox, oy = bounds[0]*fp, bounds[1]*fp
    cx,cy = near_center(surface,sx,sy,ox,oy,near)
    count,score,spread = match_confidence(surface,ox+sx,oy+sy)
    scale = np.float32(fr//fp)/np.float32(64)
    dx = (np.float32(hx)-np.float32(sx)*scale) + ((np.float32(ix)+np.float32(sx)*np.float32(.125))-(np.float32(ix)+cx*np.float32(.125)))
    dy = (np.float32(hy)-np.float32(sy)*scale) + ((np.float32(iy)+np.float32(sy)*np.float32(.125))-(np.float32(iy)+cy*np.float32(.125)))
    return hx,hy,dx,dy,count,score,spread


@njit(parallel=True,cache=True)
def match_blocks(reference,current,history,pair_x,pair_y,geometry,controls):
    x0,y0,w,h,px,py,thin_x,thin_y=geometry
    ny,nx,_=history.shape
    dx=np.empty((ny,nx),np.float32)
    dy=np.empty_like(dx)
    counts=np.empty((ny,nx),np.int32)
    score=np.empty_like(dx)
    span=np.empty_like(counts)
    height,width=reference.shape
    for index in prange(nx*ny):
        by,bx=divmod(np.int64(index),nx)
        x,y=x0+bx*px,y0+by*py
        samples=np.empty((max(1,h//thin_y),max(1,w//thin_x)),np.int16)
        for sy in range(samples.shape[0]):
            for sx in range(samples.shape[1]):
                samples[sy,sx]=reference[min(height-1,y+sy*thin_y),min(width-1,x+sx*thin_x)]
        tx,ty=history[by,bx,0]+pair_x,history[by,bx,1]+pair_y
        hx,hy,fx,fy,n,confidence,spread=search_block(samples,current,x,y,tx,ty,thin_x,thin_y,controls)
        history[by,bx,0],history[by,bx,1]=hx,hy
        dx[by,bx],dy[by,bx]=fx,fy
        counts[by,bx],score[by,bx],span[by,bx]=n,confidence,spread
    return dx,dy,counts,score,span


@njit(parallel=True, cache=True)
def match_all_192_subrois_halfres(
    ref_half: np.ndarray,
    src_half: np.ndarray,
    rough_dx_h: int,
    rough_dy_h: int,
    xs_h: int,
    ys_h: int,
    pitch_w_h: int,
    pitch_h_h: int,
    roi_w_h: int,
    roi_h_h: int,
    thin_x: int,
    thin_y: int,
    nx: int,
    ny: int,
    sub1_range: int,
    sub2_range: int,
    sub2_step: int,
    sub3_range: int,
    sad2rate_th: int,
    near_rate: int,
    sub3_dist_th: int,
) -> Tuple[np.ndarray, np.ndarray, np.ndarray, np.ndarray, np.ndarray, np.ndarray]:


    H, W = ref_half.shape
    dx_1x_out = np.zeros((ny, nx), dtype=np.float32)
    dy_1x_out = np.zeros((ny, nx), dtype=np.float32)
    valid_out = np.zeros((ny, nx), dtype=np.uint8)
    minima = np.zeros((ny, nx), dtype=np.int32)
    confidence = np.zeros((ny, nx), dtype=np.float32)
    spread = np.zeros((ny, nx), dtype=np.int32)

    for idx in prange(ny * nx):
        by = idx // nx
        bx = idx % nx
        rx0 = xs_h + bx * pitch_w_h
        ry0 = ys_h + by * pitch_h_h

        if rx0 + roi_w_h > W - 8:
            rx0 = W - 8 - roi_w_h
        if ry0 + roi_h_h > H - 8:
            ry0 = H - 8 - roi_h_h


        gx_acc = np.int64(0)
        gy_acc = np.int64(0)
        g_cnt = 0
        for yy in range(ry0, ry0 + roi_h_h - 2, thin_y):
            for xx in range(rx0, rx0 + roi_w_h - 2, thin_x):
                c0 = int(ref_half[yy, xx])
                dx0 = int(ref_half[yy, xx + 2]) - c0
                dy0 = int(ref_half[yy + 2, xx]) - c0
                gx_acc += dx0 if dx0 >= 0 else -dx0
                gy_acc += dy0 if dy0 >= 0 else -dy0
                g_cnt += 1
        if g_cnt == 0:
            continue
        mean_gx = float(gx_acc) / float(g_cnt)
        mean_gy = float(gy_acc) / float(g_cnt)
        has_2d_texture = (mean_gx >= 3.2) and (mean_gy >= 3.2)
        if not has_2d_texture:
            continue

        cdx = rough_dx_h
        cdy = rough_dy_h
        dim1 = 2 * sub1_range + 1
        best_ix = sub1_range
        best_iy = sub1_range
        surf1 = np.empty((dim1, dim1), dtype=np.int64)
        sub1_ok = False


        for _retry in range(5):
            min_sad = np.int64(0x3FFFFFFF)
            second_sad = np.int64(0x3FFFFFFF)
            best_ix = -1
            best_iy = -1
            for j in range(dim1):
                dy = cdy + (j - sub1_range)
                if ry0 + dy < 0 or ry0 + roi_h_h + dy > H:
                    for i in range(dim1):
                        surf1[j, i] = 0x3FFFFFFF
                    continue
                for i in range(dim1):
                    dx = cdx + (i - sub1_range)
                    if rx0 + dx < 0 or rx0 + roi_w_h + dx > W:
                        surf1[j, i] = 0x3FFFFFFF
                        continue
                    acc = np.int64(0)
                    for yy in range(ry0, ry0 + roi_h_h, thin_y):
                        syy = yy + dy
                        for xx in range(rx0, rx0 + roi_w_h, thin_x):
                            d = int(ref_half[yy, xx]) - int(src_half[syy, xx + dx])
                            acc += d if d >= 0 else -d
                    surf1[j, i] = acc
                    if acc < min_sad:
                        second_sad = min_sad
                        min_sad = acc
                        best_ix = i
                        best_iy = j
                    elif acc < second_sad:
                        second_sad = acc

            if best_ix < 0:
                break
            if 0 < best_ix < dim1 - 1 and 0 < best_iy < dim1 - 1:
                sub1_ok = True
                break

            cdx += best_ix - sub1_range
            cdy += best_iy - sub1_range


        if sub1_ok:
            s0 = float(surf1[best_iy, best_ix])
            sx_m1 = float(surf1[best_iy, best_ix - 1])
            sx_p1 = float(surf1[best_iy, best_ix + 1])
            sy_m1 = float(surf1[best_iy - 1, best_ix])
            sy_p1 = float(surf1[best_iy + 1, best_ix])
            curv_x = sx_m1 + sx_p1 - 2.0 * s0
            curv_y = sy_m1 + sy_p1 - 2.0 * s0


            ring1_min = 1e30
            for dj in range(-1, 2):
                for di in range(-1, 2):
                    if dj == 0 and di == 0:
                        continue
                    v_ij = float(surf1[best_iy + dj, best_ix + di])
                    if v_ij < ring1_min:
                        ring1_min = v_ij
            ring2_min = ring1_min
            if 1 < best_ix < dim1 - 2 and 1 < best_iy < dim1 - 2:
                ring2_min = 1e30
                for dj in range(-2, 3):
                    for di in range(-2, 3):
                        if -1 <= dj <= 1 and -1 <= di <= 1:
                            continue
                        v_ij = float(surf1[best_iy + dj, best_ix + di])
                        if v_ij < ring2_min:
                            ring2_min = v_ij

            n_samp = ((roi_w_h + thin_x - 1) // thin_x) * ((roi_h_h + thin_y - 1) // thin_y)
            min_rise = max(float(n_samp) * 1.0, s0 * (float(sad2rate_th) / 2048.0))
            if (
                curv_x >= float(n_samp) * 1.2
                and curv_y >= float(n_samp) * 1.2
                and (ring2_min - s0) >= min_rise
                and s0 < float(n_samp) * 600.0
            ):

                den_x = max(sx_m1, sx_p1) - s0
                den_y = max(sy_m1, sy_p1) - s0
                ddx = 0.5 * (sx_m1 - sx_p1) / max(den_x, 1.0)
                ddy = 0.5 * (sy_m1 - sy_p1) / max(den_y, 1.0)
                if ddx < -0.5:
                    ddx = -0.5
                elif ddx > 0.5:
                    ddx = 0.5
                if ddy < -0.5:
                    ddy = -0.5
                elif ddy > 0.5:
                    ddy = 0.5
                dx_h = float(cdx + (best_ix - sub1_range)) + ddx
                dy_h = float(cdy + (best_iy - sub1_range)) + ddy
                dx_1x_out[by, bx] = np.float32(2.0 * dx_h)
                dy_1x_out[by, bx] = np.float32(2.0 * dy_h)
                valid_out[by, bx] = 1
                minima[by,bx], confidence[by,bx], spread[by,bx] = match_confidence(surf1,best_ix,best_iy)
                continue


            if s0 < float(n_samp) * 32.0:
                continue


        n2 = sub2_range // sub2_step
        dim2 = 2 * n2 + 1
        min_s2 = np.int64(0x3FFFFFFF)
        b2x = n2
        b2y = n2
        for j in range(dim2):
            dy = rough_dy_h + (j - n2) * sub2_step
            if ry0 + dy < 0 or ry0 + roi_h_h + dy > H:
                continue
            for i in range(dim2):
                dx = rough_dx_h + (i - n2) * sub2_step
                if rx0 + dx < 0 or rx0 + roi_w_h + dx > W:
                    continue
                acc = np.int64(0)
                for yy in range(ry0, ry0 + roi_h_h, thin_y):
                    syy = yy + dy
                    for xx in range(rx0, rx0 + roi_w_h, thin_x):
                        d = int(ref_half[yy, xx]) - int(src_half[syy, xx + dx])
                        acc += d if d >= 0 else -d
                if acc < min_s2:
                    min_s2 = acc
                    b2x = i
                    b2y = j

        c3x = rough_dx_h + (b2x - n2) * sub2_step
        c3y = rough_dy_h + (b2y - n2) * sub2_step
        dim3 = 2 * sub3_range + 1
        surf3 = np.full((dim3, dim3), 0x3FFFFFFF, dtype=np.int64)
        min_s3 = np.int64(0x3FFFFFFF)
        b3x = -1
        b3y = -1
        for j in range(dim3):
            dy = c3y + (j - sub3_range)
            if ry0 + dy < 0 or ry0 + roi_h_h + dy > H:
                continue
            for i in range(dim3):
                dx = c3x + (i - sub3_range)
                if rx0 + dx < 0 or rx0 + roi_w_h + dx > W:
                    continue
                acc = np.int64(0)
                for yy in range(ry0, ry0 + roi_h_h, thin_y):
                    syy = yy + dy
                    for xx in range(rx0, rx0 + roi_w_h, thin_x):
                        d = int(ref_half[yy, xx]) - int(src_half[syy, xx + dx])
                        acc += d if d >= 0 else -d
                surf3[j, i] = acc
                if acc < min_s3:
                    min_s3 = acc
                    b3x = i
                    b3y = j

        if 0 < b3x < dim3 - 1 and 0 < b3y < dim3 - 1 and min_s3 < 0x3FFFFFFF:

            th3 = min_s3 + max(np.int64(1), (min_s3 * near_rate) >> 6)
            min_ix, max_ix = dim3, -1
            min_iy, max_iy = dim3, -1
            wsum = 0.0
            wx = 0.0
            wy = 0.0
            for j in range(dim3):
                for i in range(dim3):
                    if surf3[j, i] <= th3:
                        if i < min_ix:
                            min_ix = i
                        if i > max_ix:
                            max_ix = i
                        if j < min_iy:
                            min_iy = j
                        if j > max_iy:
                            max_iy = j
                        w_ij = 1.0 / (1.0 + float(surf3[j, i] - min_s3))
                        wsum += w_ij
                        wx += float(i) * w_ij
                        wy += float(j) * w_ij
            span = max(max_ix - min_ix, max_iy - min_iy)
            n_samp = ((roi_w_h + thin_x - 1) // thin_x) * ((roi_h_h + thin_y - 1) // thin_y)
            if span <= sub3_dist_th and wsum > 0.0 and float(min_s3) < float(n_samp) * 700.0:
                s0 = float(surf3[b3y, b3x])
                sx_m1 = float(surf3[b3y, b3x - 1])
                sx_p1 = float(surf3[b3y, b3x + 1])
                sy_m1 = float(surf3[b3y - 1, b3x])
                sy_p1 = float(surf3[b3y + 1, b3x])
                curv_x = sx_m1 + sx_p1 - 2.0 * s0
                curv_y = sy_m1 + sy_p1 - 2.0 * s0
                if curv_x > 1e-3 and curv_y > 1e-3:
                    ddx = max(-0.5, min(0.5, (sx_m1 - sx_p1) / (2.0 * curv_x)))
                    ddy = max(-0.5, min(0.5, (sy_m1 - sy_p1) / (2.0 * curv_y)))
                    dx_h = float(c3x + (b3x - sub3_range)) + ddx
                    dy_h = float(c3y + (b3y - sub3_range)) + ddy
                else:
                    dx_h = float(c3x) + (wx / wsum - float(sub3_range))
                    dy_h = float(c3y) + (wy / wsum - float(sub3_range))
                dx_1x_out[by, bx] = np.float32(2.0 * dx_h)
                dy_1x_out[by, bx] = np.float32(2.0 * dy_h)
                valid_out[by, bx] = 1
                minima[by,bx], confidence[by,bx], spread[by,bx] = match_confidence(surf3,b3x,b3y)

    return dx_1x_out, dy_1x_out, valid_out, minima, confidence, spread


def fit_homography_with_dsp_outlier_gate(
    centers_1x: np.ndarray,
    dx_1x: np.ndarray,
    dy_1x: np.ndarray,
    valid_mask: np.ndarray,
    threshold_hundredths: int,
    profile=None,
):
    centers = centers_1x.reshape(-1, 2).astype(np.float32)
    measured = centers + np.column_stack((dx_1x.ravel(), dy_1x.ravel()))
    fit = fit_registration(centers, measured, valid_mask.astype(bool).ravel(),
                           threshold_hundredths, profile)
    if fit is None:
        return (np.eye(3), np.zeros_like(valid_mask, dtype=bool), 999.0, centers_1x.copy(),
                np.full(valid_mask.shape, np.inf, np.float32))
    warp, keep, predicted, square_error = fit
    error = predicted[keep].astype(np.float64) - measured[keep]
    rms = float(np.sqrt(np.mean(np.sum(error*error, axis=1))))
    return (warp, keep.reshape(valid_mask.shape), rms, predicted.reshape(centers_1x.shape),
            square_error.reshape(valid_mask.shape))


def regularize_16x12_residuals(centers, dx, dy, valid, minima, score, predicted, square_error, desc):
    observed = centers.astype(np.float32) + np.stack((dx,dy), axis=-1)
    residual = predicted - observed
    rx, ry = filter_residuals(residual[:,:,0], residual[:,:,1], square_error,
                              valid.astype(bool), minima, score, desc)
    return -2*rx, -2*ry


@njit(parallel=True, cache=True)
def generate_2x_warp_mesh_17e00(
    H_2x: np.ndarray,
    res_dx_2x: np.ndarray,
    res_dy_2x: np.ndarray,
    subroi_x0_2x: float,
    subroi_y0_2x: float,
    subroi_pitch_x_2x: float,
    subroi_pitch_y_2x: float,
    grid_nx: int,
    grid_ny: int,
    grid_pitch_2x: int,
    grid_origin_2x: int,
) -> Tuple[np.ndarray, np.ndarray]:


    mesh_x = np.empty((grid_ny, grid_nx), dtype=np.float32)
    mesh_y = np.empty((grid_ny, grid_nx), dtype=np.float32)
    ny, nx = res_dx_2x.shape

    h00, h01, h02 = H_2x[0, 0], H_2x[0, 1], H_2x[0, 2]
    h10, h11, h12 = H_2x[1, 0], H_2x[1, 1], H_2x[1, 2]
    h20, h21, h22 = H_2x[2, 0], H_2x[2, 1], H_2x[2, 2]

    for gy in prange(grid_ny):
        y2 = float(grid_origin_2x + gy * grid_pitch_2x)
        fy = (y2 - subroi_y0_2x) / subroi_pitch_y_2x
        if fy < 0.0:
            fy = 0.0
        elif fy > float(ny - 1) - 1e-6:
            fy = float(ny - 1) - 1e-6
        iy = int(fy)
        wy = fy - float(iy)
        iy1 = iy + 1 if iy + 1 < ny else ny - 1

        for gx in range(grid_nx):
            x2 = float(grid_origin_2x + gx * grid_pitch_2x)
            denom = h20 * x2 + h21 * y2 + h22
            inv_d = 1.0 / denom if abs(denom) > 1e-12 else 1.0
            sx = (h00 * x2 + h01 * y2 + h02) * inv_d
            sy = (h10 * x2 + h11 * y2 + h12) * inv_d

            fx = (x2 - subroi_x0_2x) / subroi_pitch_x_2x
            if fx < 0.0:
                fx = 0.0
            elif fx > float(nx - 1) - 1e-6:
                fx = float(nx - 1) - 1e-6
            ix = int(fx)
            wx = fx - float(ix)
            ix1 = ix + 1 if ix + 1 < nx else nx - 1

            rdx = (
                (1.0 - wy) * ((1.0 - wx) * float(res_dx_2x[iy, ix]) + wx * float(res_dx_2x[iy, ix1])) +
                wy * ((1.0 - wx) * float(res_dx_2x[iy1, ix]) + wx * float(res_dx_2x[iy1, ix1]))
            )
            rdy = (
                (1.0 - wy) * ((1.0 - wx) * float(res_dy_2x[iy, ix]) + wx * float(res_dy_2x[iy, ix1])) +
                wy * ((1.0 - wx) * float(res_dy_2x[iy1, ix]) + wx * float(res_dy_2x[iy1, ix1]))
            )

            mesh_x[gy, gx] = np.float32(sx + rdx)
            mesh_y[gy, gx] = np.float32(sy + rdy)

    return mesh_x, mesh_y


def run_stage1_alignment(
    bayer_frames: List[np.ndarray],
    metas: List[RawFrameMeta],
    tables: ClassicTables,
    desc: Dict[str, int],
    ref_idx: int = 0,
    motion_guides=None,
) -> Stage1AlignmentOutput:


    n_frames = len(bayer_frames)
    H_1x, W_1x = bayer_frames[ref_idx].shape
    H_2x, W_2x = H_1x * 2, W_1x * 2


    grid_pitch_2x = 64
    grid_origin_2x = 0
    grid_nx = (W_2x // grid_pitch_2x) + 2
    grid_ny = (H_2x // grid_pitch_2x) + 2


    def pyramid(f):
        m = metas[f]
        dense = registration_plane(
            bayer_frames[f], tuple(x >> 2 for x in m.ob_rggb_14b),
            m.wb_rggb_q8, tables.vst_table_4096,
        )
        half, eighth = registration_guides(dense, desc['bm_ref_roi_xs'], desc['bm_ref_roi_ys'])
        if motion_guides is not None:
            motion_guides[f] = half
        return half, eighth, dense

    ref_half, ref_eighth, ref_local = pyramid(ref_idx)
    del ref_half


    nx = int(desc["bm_subroi_Nx"])
    ny = int(desc["bm_subroi_Ny"])
    xs_1x = int(desc["bm_ref_roi_xs"])
    ys_1x = int(desc["bm_ref_roi_ys"])
    ref_w_1x = int(desc["bm_ref_roi_w"])
    ref_h_1x = int(desc["bm_ref_roi_h"])
    roi_w_1x = int(desc["bm_subroi_w"])
    roi_h_1x = int(desc["bm_subroi_h"])
    pitch_w_1x = int(desc["bm_subpitch_w"])
    pitch_h_1x = int(desc["bm_subpitch_h"])
    geometry = np.array([xs_1x,ys_1x,roi_w_1x,roi_h_1x,pitch_w_1x,pitch_h_1x,
                         desc['bm_sub_thin_rate_x'],desc['bm_sub_thin_rate_y']],np.int64)
    controls = np.array([desc[name] for name in (
        'bm_BM_SUB1_SEARCH_RANGE','bm_BM_SUB1_SEARCH_PT_NUM','bm_BM_SUB2_SEARCH_RANGE',
        'bm_BM_SUB2_SEARCH_PT_NUM','bm_retry_max','bm_sub2_search_clip','bm_sub1_sad2rate_th',
        'bm_sub1_num_th','bm_sub1_slen_th','rel_sadmin_near_rate')],np.int64)

    grid_y, grid_x = np.indices((ny, nx))
    centers_1x = np.stack((xs_1x + grid_x*pitch_w_1x + roi_w_1x*0.5,
                           ys_1x + grid_y*pitch_h_1x + roi_h_1x*0.5), axis=-1)
    profile = optical_profile(desc)

    subroi_x0_2x = float(centers_1x[0, 0, 0] * 2.0)
    subroi_y0_2x = float(centers_1x[0, 0, 1] * 2.0)
    subroi_pitch_x_2x = float(pitch_w_1x * 2.0)
    subroi_pitch_y_2x = float(pitch_h_1x * 2.0)


    S_2x = np.diag([2.0, 2.0, 1.0])
    S_2x_inv = np.diag([0.5, 0.5, 1.0])

    results: List[FrameAlignmentResult] = []
    valid_frames = 0

    history = np.zeros((ny,nx,2),np.int64)
    previous_eighth = ref_eighth
    cumulative_x, cumulative_y = 0, 0
    camera_sequence = ref_idx==0 and n_frames==int(desc['bm_total_num'])
    large_steps = 0
    weak_frames = 0
    too_few_matches = False
    order = [*range(ref_idx,n_frames), *range(ref_idx-1,-1,-1)]
    for f in order:
        if f == ref_idx-1:
            previous_eighth = ref_eighth
            history.fill(0)
            cumulative_x, cumulative_y = 0, 0
        if f == ref_idx:
            H_id = np.eye(3, dtype=np.float64)
            zero_sub = np.zeros((ny, nx), dtype=np.float32)
            all_valid = np.ones((ny, nx), dtype=bool)
            mx, my = generate_2x_warp_mesh_17e00(
                H_id, zero_sub, zero_sub,
                subroi_x0_2x, subroi_y0_2x, subroi_pitch_x_2x, subroi_pitch_y_2x,
                grid_nx, grid_ny, grid_pitch_2x, grid_origin_2x,
            )
            results.append(FrameAlignmentResult(
                frame_idx=f,
                is_ref=True,
                rejected=False,
                rough_dx_1x=0.0,
                rough_dy_1x=0.0,
                homography_2x_ref_to_src=H_id,
                subroi_dx_1x=zero_sub,
                subroi_dy_1x=zero_sub,
                subroi_residual_dx_2x=zero_sub,
                subroi_residual_dy_2x=zero_sub,
                subroi_valid=all_valid,
                valid_block_count=ny * nx,
                inlier_block_count=ny * nx,
                rms_homography_err_1x=0.0,
                mesh_src_x_2x=mx,
                mesh_src_y_2x=my,
            ))
            valid_frames += 1
            continue

        cur_half, cur_eighth, cur_local = pyramid(f)

        costs = global_costs(previous_eighth,cur_half,xs_1x,ys_1x,ref_w_1x,ref_h_1x)
        peak_y,peak_x = divmod(int(costs.argmin()),costs.shape[1])
        pair_x,pair_y = 2*(peak_x-15),2*(peak_y-15)
        if camera_sequence and max(abs(pair_x),abs(pair_y))>desc['errorth_vmaxvalue_th']:
            large_steps += 1
            if large_steps>desc['errorth_vmax_num']:
                raise ValueError(f'连续拍摄期间有 {large_steps} 次相邻帧位移超过 {desc["errorth_vmaxvalue_th"]} 像素，无法完成配准')
        previous_eighth = cur_eighth
        cumulative_x += pair_x
        cumulative_y += pair_y
        if too_few_matches:
            del cur_local,cur_half
            continue
        dx_1x,dy_1x,minima,score,spread = match_blocks(
            ref_local,cur_local,history,pair_x,pair_y,geometry,controls)
        del cur_local,cur_half
        vmask = reliable_matches(minima,spread,score,desc)
        valid_cnt = int(np.sum(vmask))
        if camera_sequence and valid_cnt<=desc['rel_OKblocknum_th']:
            weak_frames += 1
            if weak_frames>n_frames-desc['rel_OKframenum_th']-1:
                too_few_matches = True
                continue
        ok_block_th = max(4, 1 + int(desc.get("rel_OKblocknum_th", 1)))
        if valid_cnt < ok_block_th:

            H_id = np.eye(3, dtype=np.float64)
            zero_sub = np.zeros((ny, nx), dtype=np.float32)
            mx, my = generate_2x_warp_mesh_17e00(
                H_id, zero_sub, zero_sub,
                subroi_x0_2x, subroi_y0_2x, subroi_pitch_x_2x, subroi_pitch_y_2x,
                grid_nx, grid_ny, grid_pitch_2x, grid_origin_2x,
            )
            results.append(FrameAlignmentResult(
                frame_idx=f,
                is_ref=False,
                rejected=True,
                rough_dx_1x=float(cumulative_x),
                rough_dy_1x=float(cumulative_y),
                homography_2x_ref_to_src=H_id,
                subroi_dx_1x=dx_1x,
                subroi_dy_1x=dy_1x,
                subroi_residual_dx_2x=zero_sub,
                subroi_residual_dy_2x=zero_sub,
                subroi_valid=vmask.astype(bool),
                valid_block_count=valid_cnt,
                inlier_block_count=0,
                rms_homography_err_1x=999.0,
                mesh_src_x_2x=mx,
                mesh_src_y_2x=my,
            ))
            continue


        H_1x_mat, inliers, rms_err, predicted, square_error = fit_homography_with_dsp_outlier_gate(
            centers_1x, dx_1x, dy_1x, vmask, int(desc.get("rel_diff_max_th", 100)), profile,
        )
        inlier_cnt = int(np.sum(inliers))
        rejected = inlier_cnt < 4


        H_2x_mat = S_2x @ H_1x_mat @ S_2x_inv


        res_dx_2x, res_dy_2x = regularize_16x12_residuals(
            centers_1x, dx_1x, dy_1x, vmask, minima, score, predicted, square_error, desc,
        )
        mx, my = generate_2x_warp_mesh_17e00(
            H_2x_mat, res_dx_2x, res_dy_2x,
            subroi_x0_2x, subroi_y0_2x, subroi_pitch_x_2x, subroi_pitch_y_2x,
            grid_nx, grid_ny, grid_pitch_2x, grid_origin_2x,
        )

        if not rejected:
            valid_frames += 1

        results.append(FrameAlignmentResult(
            frame_idx=f,
            is_ref=False,
            rejected=rejected,
            rough_dx_1x=float(cumulative_x),
            rough_dy_1x=float(cumulative_y),
            homography_2x_ref_to_src=H_2x_mat,
            subroi_dx_1x=dx_1x,
            subroi_dy_1x=dy_1x,
            subroi_residual_dx_2x=res_dx_2x,
            subroi_residual_dy_2x=res_dy_2x,
            subroi_valid=vmask.astype(bool),
            valid_block_count=valid_cnt,
            inlier_block_count=inlier_cnt,
            rms_homography_err_1x=rms_err,
            mesh_src_x_2x=mx,
            mesh_src_y_2x=my,
        ))

    if too_few_matches:
        raise ValueError(f'已有 {weak_frames} 张照片缺少足够的有效匹配块，无法完成配准')
    return Stage1AlignmentOutput(
        ref_idx=ref_idx,
        grid_nx=grid_nx,
        grid_ny=grid_ny,
        grid_pitch_2x=grid_pitch_2x,
        grid_origin_2x=grid_origin_2x,
        frames=sorted(results,key=lambda result: result.frame_idx),
        valid_frame_count=valid_frames,
    )


from classic_precompiled import enable as _enable_precompiled
_enable_precompiled(globals())
