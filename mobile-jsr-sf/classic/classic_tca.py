import os
import time
import numpy as np
import cv2
from numba import njit, prange


@njit(cache=True, inline='always')
def _bicubic_patch(buf, x, y):

    h, w = buf.shape
    x = min(max(x, 1.0), float(w - 3))
    y = min(max(y, 1.0), float(h - 3))
    ix = int(np.floor(x))
    iy = int(np.floor(y))
    fx = x - float(ix)
    fy = y - float(iy)

    fx2 = fx * fx
    fx3 = fx2 * fx
    wx0 = -0.5 * fx + fx2 - 0.5 * fx3
    wx1 = 1.0 - 2.5 * fx2 + 1.5 * fx3
    wx2 = 0.5 * fx + 2.0 * fx2 - 1.5 * fx3
    wx3 = -0.5 * fx2 + 0.5 * fx3

    fy2 = fy * fy
    fy3 = fy2 * fy
    wy0 = -0.5 * fy + fy2 - 0.5 * fy3
    wy1 = 1.0 - 2.5 * fy2 + 1.5 * fy3
    wy2 = 0.5 * fy + 2.0 * fy2 - 1.5 * fy3
    wy3 = -0.5 * fy2 + 0.5 * fy3

    r0 = wx0 * buf[iy - 1, ix - 1] + wx1 * buf[iy - 1, ix] + wx2 * buf[iy - 1, ix + 1] + wx3 * buf[iy - 1, ix + 2]
    r1 = wx0 * buf[iy, ix - 1] + wx1 * buf[iy, ix] + wx2 * buf[iy, ix + 1] + wx3 * buf[iy, ix + 2]
    r2 = wx0 * buf[iy + 1, ix - 1] + wx1 * buf[iy + 1, ix] + wx2 * buf[iy + 1, ix + 1] + wx3 * buf[iy + 1, ix + 2]
    r3 = wx0 * buf[iy + 2, ix - 1] + wx1 * buf[iy + 2, ix] + wx2 * buf[iy + 2, ix + 1] + wx3 * buf[iy + 2, ix + 2]
    return wy0 * r0 + wy1 * r1 + wy2 * r2 + wy3 * r3


@njit(cache=True, inline='always')
def _sym_ncc_on_local(loc_g, loc_c, pad, patch, s_hr, ux, uy):

    hs = 0.5 * s_hr
    dx_s = hs * ux
    dy_s = hs * uy
    sg = 0.0
    sc = 0.0
    sgg = 0.0
    scc = 0.0
    sgc = 0.0
    for j in range(patch):
        by = float(pad + j)
        yg = by - dy_s
        yc = by + dy_s
        for i in range(patch):
            bx = float(pad + i)
            xg = bx - dx_s
            xc = bx + dx_s
            vg = _bicubic_patch(loc_g, xg, yg)
            vc = _bicubic_patch(loc_c, xc, yc)
            sg += vg
            sc += vc
            sgg += vg * vg
            scc += vc * vc
            sgc += vg * vc
    npix = float(patch * patch)
    mg = sg / npix
    mc = sc / npix
    vg_var = sgg - npix * mg * mg
    vc_var = scc - npix * mc * mc
    if vg_var <= 1e-6 or vc_var <= 1e-6:
        return -1.0
    return (sgc - npix * mg * mc) / np.sqrt(vg_var * vc_var)


@njit(cache=True, parallel=True)
def _scan_radial_patches(gx_c, gy_c, gx_g, gy_g, pk_raw, py, px, h_1x, w_1x, sat_limit):
    nh, nw = gx_g.shape
    cx0 = 0.5 * float(w_1x - 1)
    cy0 = 0.5 * float(h_1x - 1)
    rmax = np.hypot(cx0, cy0)

    patch = 20
    half = patch // 2
    pad = 4
    win = patch + 2 * pad
    margin = half + pad + 2
    step = 32

    if nh <= 2 * margin or nw <= 2 * margin:
        empty = np.zeros(0, dtype=np.float64)
        return empty, empty, empty

    ny_grid = (nh - 2 * margin) // step + 1
    nx_grid = (nw - 2 * margin) // step + 1
    total = ny_grid * nx_grid

    out_r = np.zeros(total, dtype=np.float64)
    out_s1x = np.zeros(total, dtype=np.float64)
    out_w = np.zeros(total, dtype=np.float64)
    out_ok = np.zeros(total, dtype=np.uint8)

    for idx in prange(total):
        gy_i = idx // nx_grid
        gx_i = idx % nx_grid
        iy = margin + gy_i * step
        ix = margin + gx_i * step

        ry_1x = 2.0 * float(iy) + float(py)
        rx_1x = 2.0 * float(ix) + float(px)
        dy_1x = ry_1x - cy0
        dx_1x = rx_1x - cx0
        rad_1x = np.hypot(dx_1x, dy_1x)
        r_norm = rad_1x / rmax
        if r_norm < 0.18:
            continue

        ux = dx_1x / rad_1x
        uy = dy_1x / rad_1x
        max_pk = 0.0
        eg = 0.0
        etan = 0.0
        for dy in range(-half, half):
            yy = iy + dy
            for dx in range(-half, half):
                xx = ix + dx
                vpk = float(pk_raw[yy, xx])
                if vpk > max_pk:
                    max_pk = vpk
                gxg = float(gx_g[yy, xx])
                gyg = float(gy_g[yy, xx])
                gr = gxg * ux + gyg * uy
                gt = -gxg * uy + gyg * ux
                eg += gr * gr
                etan += gt * gt

        if max_pk > sat_limit:
            continue
        npix = float(patch * patch)
        eg /= npix
        etan /= npix
        if eg < 48.0 or eg < 0.5 * etan:
            continue


        loc_g = np.empty((win, win), dtype=np.float32)
        loc_c = np.empty((win, win), dtype=np.float32)
        y0_w = iy - half - pad
        x0_w = ix - half - pad
        ux_f = np.float32(ux)
        uy_f = np.float32(uy)
        for j in range(win):
            yy = y0_w + j
            for i in range(win):
                xx = x0_w + i
                loc_g[j, i] = gx_g[yy, xx] * ux_f + gy_g[yy, xx] * uy_f
                loc_c[j, i] = gx_c[yy, xx] * ux_f + gy_c[yy, xx] * uy_f


        nccs = np.empty(17, dtype=np.float64)
        best_si = -1
        best_ncc = -2.0
        for si in range(17):
            s_hr = -2.0 + 0.25 * float(si)
            v_ncc = _sym_ncc_on_local(loc_g, loc_c, pad, patch, s_hr, ux, uy)
            nccs[si] = v_ncc
            if v_ncc > best_ncc:
                best_ncc = v_ncc
                best_si = si

        if best_si <= 0 or best_si >= 16 or best_ncc < 0.90:
            continue

        ym1 = nccs[best_si - 1]
        y0 = nccs[best_si]
        yp1 = nccs[best_si + 1]
        denom = ym1 - 2.0 * y0 + yp1
        if denom >= -1e-7:
            continue
        d_si = min(max(0.5 * (ym1 - yp1) / denom, -0.75), 0.75)
        s_hr = -2.0 + 0.25 * (float(best_si) + d_si)


        fine_nccs = np.empty(5, dtype=np.float64)
        f_best = 2
        f_max = -2.0
        for fi in range(5):
            sf = s_hr + 0.04 * float(fi - 2)
            vn = _sym_ncc_on_local(loc_g, loc_c, pad, patch, sf, ux, uy)
            fine_nccs[fi] = vn
            if vn > f_max:
                f_max = vn
                f_best = fi

        if 0 < f_best < 4:
            fm1 = fine_nccs[f_best - 1]
            f0 = fine_nccs[f_best]
            fp1 = fine_nccs[f_best + 1]
            f_den = fm1 - 2.0 * f0 + fp1
            if f_den < -1e-9:
                d_fi = min(max(0.5 * (fm1 - fp1) / f_den, -0.75), 0.75)
                s_hr = s_hr + 0.04 * (float(f_best - 2) + d_fi)
            else:
                s_hr = s_hr + 0.04 * float(f_best - 2)
        else:
            s_hr = s_hr + 0.04 * float(f_best - 2)

        out_r[idx] = r_norm
        out_s1x[idx] = 2.0 * s_hr
        out_w[idx] = f_max * np.sqrt(eg)
        out_ok[idx] = 1

    mask = out_ok == 1
    return out_r[mask], out_s1x[mask], out_w[mask]


def _fit_radial_polynomial(pts_r, pts_s1x, pts_w, rmax, min_patches=24, deadzone_1x=0.035, max_shift_1x=4.0):


    if len(pts_r) < min_patches:
        return np.zeros(3, dtype=np.float32)

    r2 = pts_r * pts_r
    rad_px = pts_r * rmax
    A = np.column_stack([rad_px, rad_px * r2, rad_px * r2 * r2])
    y = pts_s1x


    w = pts_w / (np.mean(pts_w) + 1e-9)
    edges = (0.18, 0.40, 0.60, 0.78, 1.01)
    bin_w = np.ones_like(w)
    nonempty_bins = 0
    for lo, hi in zip(edges[:-1], edges[1:]):
        m = (pts_r >= lo) & (pts_r < hi)
        cnt = int(np.sum(m))
        if cnt >= 8:
            nonempty_bins += 1
            bin_w[m] = 1.0 / np.sqrt(float(cnt))
    if nonempty_bins >= 2:
        w = w * (bin_w / (np.mean(bin_w) + 1e-9))

    n_outer = int(np.sum(pts_r >= 0.75))
    outer_damp = 0.015 if n_outer >= 20 else (0.25 if n_outer >= 5 else 2.0)
    reg = np.diag([1e-4, 2e-3, outer_damp]) * (len(pts_r) * rmax * rmax * 0.1)

    coef = np.zeros(3, dtype=np.float64)
    for _ in range(10):
        res = y - A @ coef
        mad = float(np.median(np.abs(res))) * 1.4826
        delta_h = max(0.06, 1.5 * mad)
        abs_r = np.abs(res)
        huber = np.where(abs_r <= delta_h, 1.0, delta_h / np.maximum(abs_r, 1e-9))
        ww = w * huber
        coef = np.linalg.solve(A.T @ (A * ww[:, None]) + reg, A.T @ (ww * y))


    r_grid = np.linspace(0.0, 1.0, 65, dtype=np.float64)
    s_grid_1x = (coef[0] + coef[1] * (r_grid ** 2) + coef[2] * (r_grid ** 4)) * (r_grid * rmax)
    peak_abs_1x = float(np.max(np.abs(s_grid_1x)))
    if peak_abs_1x < deadzone_1x:
        return np.zeros(3, dtype=np.float32)
    if peak_abs_1x > max_shift_1x:
        coef *= max_shift_1x / peak_abs_1x
    return coef.astype(np.float32)


def parse_tca_spec(spec=None):

    if spec is None:
        spec = os.environ.get('JSR_CLASSIC_TCA', 'off')
    if isinstance(spec, bool):
        return ('auto', None) if spec else ('off', np.zeros(6, dtype=np.float32))
    if isinstance(spec, (list, tuple, np.ndarray)):
        arr = np.asarray(spec, dtype=np.float32).ravel()
        if arr.size != 6 or not np.all(np.isfinite(arr)):
            raise ValueError('手动倍率色散系数必须为 6 个有限浮点数 [kr0,kr1,kr2,kb0,kb1,kb2]')
        return ('manual', arr)
    text = str(spec).strip()
    low = text.lower()
    if low in ('auto', 'on', 'true', '1'):
        return ('auto', None)
    if low in ('', 'off', 'none', 'false', '0'):
        return ('off', np.zeros(6, dtype=np.float32))
    parts = [float(x.strip()) for x in text.split(',')]
    arr = np.asarray(parts, dtype=np.float32)
    if arr.size != 6 or not np.all(np.isfinite(arr)):
        raise ValueError('手动倍率色散参数格式无效：' + text)
    return ('manual', arr)


def estimate_radial_tca(frame0, meta0, tables, spec=None):


    mode, explicit = parse_tca_spec(spec)
    h, w = frame0.shape
    rmax = float(np.hypot(0.5 * float(w - 1), 0.5 * float(h - 1)))
    radii_chk = np.array([0.4, 0.6, 0.8, 1.0], dtype=np.float64)

    def summarize(coeffs, dt_s, nr, nb, status):
        kr = coeffs[:3].astype(np.float64)
        kb = coeffs[3:].astype(np.float64)
        r_px = (kr[0] + kr[1] * radii_chk ** 2 + kr[2] * radii_chk ** 4) * (radii_chk * rmax)
        b_px = (kb[0] + kb[1] * radii_chk ** 2 + kb[2] * radii_chk ** 4) * (radii_chk * rmax)
        r_dense = np.linspace(0.0, 1.0, 65, dtype=np.float64)
        rd = (kr[0] + kr[1] * r_dense ** 2 + kr[2] * r_dense ** 4) * (r_dense * rmax)
        bd = (kb[0] + kb[1] * r_dense ** 2 + kb[2] * r_dense ** 4) * (r_dense * rmax)
        return dict(
            mode=mode,
            status=status,
            active=bool(np.any(coeffs != 0.0)),
            tca_s=round(dt_s, 4),
            r_patches=int(nr),
            b_patches=int(nb),
            coeffs=[float(x) for x in coeffs],
            r_shift_1x_px=[round(float(x), 4) for x in r_px],
            b_shift_1x_px=[round(float(x), 4) for x in b_px],
            max_rb_sep_2x_px=round(float(2.0 * np.max(np.abs(rd - bd))), 3),
        )

    if mode != 'auto':
        return explicit, summarize(explicit, 0.0, 0, 0, mode)

    if min(h, w) < 256:
        z = np.zeros(6, dtype=np.float32)
        return z, summarize(z, 0.0, 0, 0, 'image_too_small')

    t0 = time.perf_counter()
    cfa = meta0['cfa']
    wb = meta0['wb']
    r_idx = cfa.index('R')
    b_idx = cfa.index('B')
    g_indices = [i for i, ch in enumerate(cfa) if ch == 'G']
    wb_r = float(wb[r_idx])
    wb_b = float(wb[b_idx])
    wb_g = 0.5 * (float(wb[g_indices[0]]) + float(wb[g_indices[1]]))
    work_white = float(meta0.get('working_white', min(16383, int(np.min(meta0['span'])))))
    sat_limit = 0.90 * work_white

    f = frame0.astype(np.float32)
    fp = np.pad(f, ((1, 1), (1, 1)), mode='reflect')
    vst = tables.vst_table_4096
    k5 = tables.k_gauss5x5.astype(np.float32) / 256.0
    k_match = np.array([[0, 1, 0], [1, 12, 1], [0, 1, 0]], dtype=np.float32) / 16.0

    def solve_one(c_idx, wb_c):
        py, px = c_idx >> 1, c_idx & 1
        ys = slice(1 + py, 1 + h, 2)
        xs = slice(1 + px, 1 + w, 2)
        c_raw = fp[ys, xs]
        g_raw = 0.25 * (
            fp[slice(py, h, 2), xs]
            + fp[slice(2 + py, 2 + h, 2), xs]
            + fp[ys, slice(px, w, 2)]
            + fp[ys, slice(2 + px, 2 + w, 2)]
        )
        pk_raw = np.maximum(c_raw, g_raw)
        c_vst = vst[np.clip(np.rint(c_raw * (wb_c * 0.25)), 0, 4095).astype(np.uint16)].astype(np.float32)
        g_vst = vst[np.clip(np.rint(g_raw * (wb_g * 0.25)), 0, 4095).astype(np.uint16)].astype(np.float32)
        c_sm = cv2.filter2D(cv2.filter2D(c_vst, -1, k5, borderType=cv2.BORDER_REFLECT_101), -1, k_match, borderType=cv2.BORDER_REFLECT_101)
        g_sm = cv2.filter2D(g_vst, -1, k5, borderType=cv2.BORDER_REFLECT_101)
        gx_g = cv2.Sobel(g_sm, cv2.CV_32F, 1, 0, ksize=3) * 0.125
        gy_g = cv2.Sobel(g_sm, cv2.CV_32F, 0, 1, ksize=3) * 0.125
        gx_c = cv2.Sobel(c_sm, cv2.CV_32F, 1, 0, ksize=3) * 0.125
        gy_c = cv2.Sobel(c_sm, cv2.CV_32F, 0, 1, ksize=3) * 0.125
        pr, ps, pw = _scan_radial_patches(gx_c, gy_c, gx_g, gy_g, pk_raw, py, px, h, w, sat_limit)
        coef = _fit_radial_polynomial(pr, ps, pw, rmax)
        return coef, len(pr)

    kr, nr = solve_one(r_idx, wb_r)
    kb, nb = solve_one(b_idx, wb_b)
    coeffs = np.concatenate([kr, kb]).astype(np.float32)
    dt = time.perf_counter() - t0
    status = 'ok' if (nr >= 24 and nb >= 24) else 'fallback_low_patches'
    return coeffs, summarize(coeffs, dt, nr, nb, status)


from classic_precompiled import enable as _enable_precompiled
_enable_precompiled(globals())
