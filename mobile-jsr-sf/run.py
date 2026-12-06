"""Android integration for JSR v19.2.1 Classic 2x."""

from concurrent.futures import ThreadPoolExecutor
import ctypes as ct
import json
from math import sqrt
import os
from pathlib import Path
import struct
import subprocess
import sys
from time import monotonic
from types import ModuleType, SimpleNamespace

import cv2
import numpy as np
import tifffile

from raw_core import Reader


def registration_module(lib):
    # v19.2.1 imports Numba for desktop kernels. The Android path supplies the
    # active matcher and mesh generator below, and rejects any unported call.
    def desktop_only(fn=None, **kwargs):
        def decorate(fn):
            def unavailable(*args, **kwargs):
                raise RuntimeError('Desktop-only JSR kernel: ' + fn.__name__)
            return unavailable
        return decorate(fn) if fn is not None else decorate

    numba = ModuleType('numba')
    numba.njit, numba.prange = desktop_only, range
    cache = ModuleType('classic_precompiled')
    cache.enable = lambda namespace: None
    sys.modules['numba'] = numba
    sys.modules['classic_precompiled'] = cache
    os.environ['JSR_CLASSIC_DEVICE'] = 'cpu'  # OpenCV guide preparation only
    import stage1_bm_align as stage1

    ptr = ct.c_void_p
    i32 = ct.c_int
    native = ct.CDLL(str(lib / 'libJCamJsrMatch.so'))
    match = native.jsr_match_blocks
    match.argtypes = [ptr, ptr, i32, i32, ptr, i32, i32, i32, i32, ptr, ptr, ptr, ptr, ptr, ptr, ptr]
    match.restype = i32

    def blocks(ref, cur, history, pair_x, pair_y, geometry, controls):
        ny, nx = history.shape[:2]
        h, w = ref.shape
        result = tuple(np.empty((ny, nx), dtype) for dtype in ('f4', 'f4', 'i4', 'f4', 'i4'))
        status = match(ref.ctypes.data, cur.ctypes.data, h, w, history.ctypes.data, ny, nx, pair_x, pair_y,
                       geometry.ctypes.data, controls.ctypes.data, *(a.ctypes.data for a in result))
        if status != 0:
            raise RuntimeError('JSR block matching failed')
        return result

    def mesh(matrix, residual_x, residual_y, x0, y0, px, py, nx, ny, pitch, origin):
        y, x = np.indices((ny, nx), np.float64) * pitch + origin
        fy = np.clip((y - y0) / py, 0., residual_x.shape[0] - 1 - 1e-6)
        fx = np.clip((x - x0) / px, 0., residual_x.shape[1] - 1 - 1e-6)
        iy, ix = fy.astype(np.intp), fx.astype(np.intp)
        wy, wx = fy - iy, fx - ix
        denominator = matrix[2, 0] * x + matrix[2, 1] * y + matrix[2, 2]
        inverse = np.divide(1., denominator, out=np.ones_like(x), where=np.abs(denominator) > 1e-12)
        def apply(row, r):
            displacement = ((1-wy)*((1-wx)*r[iy, ix] + wx*r[iy, ix+1]) +
                            wy*((1-wx)*r[iy+1, ix] + wx*r[iy+1, ix+1]))
            return ((row[0]*x + row[1]*y + row[2])*inverse + displacement).astype(np.float32)
        return apply(matrix[0], residual_x), apply(matrix[1], residual_y)

    stage1.match_blocks = blocks
    stage1.generate_2x_warp_mesh_17e00 = mesh
    return stage1, native


def tca_estimator(native):
    import classic_tca

    scan = native.jsr_tca_patches
    scan.argtypes = [ct.c_void_p]*5 + [ct.c_int]*4 + [ct.c_double] + [ct.c_void_p]*3
    scan.restype = None

    def patches(*args):
        *images, py, px, h, w, limit = args
        images = [np.ascontiguousarray(image, np.float32) for image in images]
        count = ((h//2-32)//32+1) * ((w//2-32)//32+1)
        out = [np.zeros(count, dtype=np.float64) for _ in range(3)]
        scan(*(a.ctypes.data for a in images), py, px, h, w, limit, *(a.ctypes.data for a in out))
        good = out[2] > 0
        return tuple(a[good] for a in out)

    classic_tca._scan_radial_patches = patches
    return classic_tca.estimate_radial_tca


def read_frame(path, target, reference_codes=None):
    with Reader(path) as raw:
        pixels = raw.raw_image_visible
        if pixels is None or pixels.shape != target.shape:
            raise ValueError('RAW 的 Bayer 格式或有效尺寸不一致')
        phases = raw.raw_pattern
        if phases is None or phases.shape != (2, 2):
            raise ValueError('JSR-SF 需要 2×2 Bayer 原片')
        cfa = tuple(chr(raw.color_desc[int(i)]) for i in phases.flat)
        if ''.join(cfa) not in ('RGGB', 'BGGR', 'GRBG', 'GBRG'):
            raise ValueError(f'JSR-SF 不支持此 CFA 排列（{"".join(cfa)}）')
        black = np.take(raw.black_level_per_channel, phases).ravel()
        white = raw.camera_white_level_per_channel or [raw.white_level] * 4
        white = np.take(white, phases).ravel()
        white = np.where(white > black, white, raw.white_level)
        span = white - black
        if min(span) <= 0 or max(white) > 65535:
            raise ValueError('RAW 黑白电平无效')
        wb = np.asarray(raw.camera_whitebalance, np.float64)
        if not np.isfinite(wb[:3]).all() or min(wb[:3]) <= 0:
            raise ValueError('RAW 白平衡无效')
        wb = np.array([wb[i] if i < wb.size and wb[i] > 0 else wb[1] for i in phases.flat]) / wb[1]
        peak = copy_sensor(pixels, target, sensor_luts(black, span), span)
        if reference_codes is not None:
            shift = max(0, int(max(white)).bit_length() - 14)
            # The native motion kernels read this reference in red-first coordinates.
            ry, rx = divmod(cfa.index('R'), 2)
            canonical = pixels[::1-2*ry, ::1-2*rx]
            for y in range(0, canonical.shape[0], 128):
                (np.minimum(canonical[y:y+128] >> shift, 16383) & 0xfffc).astype('<u2').tofile(reference_codes)
    with tifffile.TiffFile(path) as container:
        tags = container.pages[0].tags
        orientation = int(tags[274].value) if 274 in tags else 1
    return SimpleNamespace(cfa=cfa, black=black, white=white, span=span, wb=wb, peak=peak, orientation=orientation)


def sensor_luts(black, span):
    ramp = np.arange(65536, dtype=np.int32)
    return [np.clip(ramp - level, 0, length).astype(np.uint16) for level, length in zip(black, span)]


def copy_sensor(pixels, target, luts, span):
    peak = 0.
    for i, lut in enumerate(luts):
        y, x = divmod(i, 2)
        plane = pixels[y::2, x::2]
        target[y::2, x::2] = lut[plane]
        peak = max(peak, float(lut[int(plane.max())]) / span[i])
    return peak


def measured_ptc(iso, white):
    # Geometric interpolation between the measured read-noise endpoints.
    stops = np.log2(iso / 50.)
    fullwell = 43900. * 50. / iso
    read_e = 20. * 0.25 ** float(np.clip(stops / 5., 0., 1.))
    codes_per_e = (white / 4.) / fullwell
    return fullwell, read_e, codes_per_e, (codes_per_e * read_e)**2


def vst_curve(shot, read, peak):
    offset = sqrt(read)
    scale = peak / (sqrt(shot * 4095. + read) - offset)
    lut = np.rint(scale * (np.sqrt(shot * np.arange(4096) + read) - offset)).astype(np.int32)
    return lut, scale


def prepare_guides(path, metas, tables, d, valid, shot, read, vst_scale, w, h, gx, gy):
    root = np.minimum(np.arange(256)*16, tables.vst_table_4096[-1]) / vst_scale + sqrt(read)
    linear = (root**2 - read) / shot
    slope = vst_scale * shot / (2. * root)
    energy = np.square(tables.k_gauss5x5 / 256.).sum()
    wb = np.stack([m.wb for m in metas])
    cfa = metas[0].cfa
    r, b = cfa.index('R'), cfa.index('B')
    g0, g1 = (i for i, color in enumerate(cfa) if color == 'G')
    def variance_by_color(phase):
        rgb = np.stack((phase[:, r], phase[:, g0]+phase[:, g1], phase[:, b]), axis=1)
        return (rgb + rgb[0])[:, None, :]
    variance = variance_by_color(shot * wb) * linear[None, :, None] + variance_by_color(read * wb**2)
    noise = np.rint(np.minimum(np.sqrt(variance*energy) * slope[None, :, None], 8192.)*256)
    still, move = int(d['hheld_still_th']), int(d['hheld_move_th'])
    params = [
        still, move, 4 + max(1, move-still).bit_length(), d['hheld_still_max'],
        d['hheld_blend_gain'], d['hheld_blend_offset'], d['hheld_blend_min'], d['hheld_blend_max'],
        d.get('lmdet_diff_gain_Y', 96), d.get('hheld_gain_uv_diff', 1024), d.get('lmdet_edge_core_th_Y', 50),
        d.get('lmdet_edge_gain_Y', 48), d.get('lmdet_diffG_core_th', 150), d.get('lmdet_diffG_gain', 128),
        d.get('synhires_mvdet_low_th', 0), d.get('synhires_mvdet_high_th', 256),
        d.get('minY_alpha', 64), d['hheld_flag_max'],
    ]
    rank = min(3, max(0, min(int(d.get('lmdet_mvdet_minframe_th', 4)), max(1, sum(valid[1:]))) - 1))
    channels = r | (b << 2) | (g0 << 4) | (g1 << 6)
    with path.open('wb') as f:
        for i, m in enumerate(metas):
            f.write(struct.pack('<8I4f4I', w//2, h//2, len(metas), i, gx, gy, channels, rank, *m.wb, 0, 0, 0, 0))
        np.concatenate((tables.vst_table_4096, tables.k_gauss5x5.ravel(), tables.k_wbm_3x3.ravel(),
                        params, noise.ravel())).astype('<i4').tofile(f)


def make_fixture(fixture, paths, spec, lib):
    stage, native = registration_module(lib)
    from classic_sharp import input_codes, motion_ratios

    with Reader(paths[0]) as raw:
        h, w = raw.raw_image_visible.shape
        top, left = raw.sizes.top_margin, raw.sizes.left_margin
    if min(w, h) < 256 or (w | h) & 1 or h * w > (128 << 20) // 10:
        raise ValueError('JSR-SF 原片尺寸超出当前计算范围')
    n = len(paths)
    gx, gy = 2 * w // 64 + 2, 2 * h // 64 + 2
    offset = 96 + (352 + n) * 4 + n * gx * gy * 8
    frames = np.memmap(fixture, dtype='<u2', mode='w+', offset=offset, shape=(n, h, w))
    advanced = spec.get('advancedArtifact', False)
    if advanced:
        with fixture.with_name('reference.u16').open('wb') as reference_codes:
            ref = read_frame(paths[0], frames[0], reference_codes)
    else:
        ref = read_frame(paths[0], frames[0])
    ref.source_crop = (top, left, h, w)
    if spec['direct']:
        sw, sh = int(spec['sensorWidth']), int(spec['sensorHeight'])
        if left + w > sw or top + h > sh:
            raise ValueError('相机 RAW 缓冲区尺寸与参考 DNG 不一致')
        inputs = np.memmap(fixture.with_name('camera.raw'), dtype='<u2', mode='r', shape=(n-1, sh, sw))
        luts = sensor_luts(ref.black, ref.span)
        for supplied, target in zip(inputs, frames[1:]):
            copy_sensor(supplied[top:top+h, left:left+w], target, luts, ref.span)
        del inputs
        metas = [ref] * n
    else:
        metas = [ref, *(read_frame(p, target) for p, target in zip(paths[1:], frames[1:]))]
        if any(m.cfa != ref.cfa for m in metas[1:]):
            raise ValueError('连拍原片的 Bayer 排列不一致')
    print(f'JSR_CFA {"".join(ref.cfa)}', flush=True)
    work_white = int(min(16383, min(ref.span)))
    for pixels, meta in zip(frames, metas):
        for i in np.flatnonzero(meta.span != work_white):
            y, x = divmod(int(i), 2)
            length = int(meta.span[i])
            lut = np.rint(np.arange(length + 1) * (work_white / length)).astype(np.uint16)
            pixels[y::2, x::2] = lut[pixels[y::2, x::2]]
    print(f'JSR_STAGE prepare={monotonic() - started:.3f} direct={spec["direct"]}', flush=True)
    parameters = registration_parameters(w, h, int(spec['iso']), work_white)
    tables, d, _, _, shot, read, _, guide_scale = parameters
    a = monotonic()
    alignment, times, coeffs, tca_report, aligned = align_frames(
        stage, native, frames, metas, parameters, bool(spec.get('tca')), work_white, int(spec['iso']))
    print('JSR_TCA ' + json.dumps(tca_report), flush=True)
    valid = [not f.rejected for f in alignment.frames]
    required = min(n, max(1, d['rel_OKframenum_th']))
    if sum(valid) < required:
        raise ValueError(f'配准通过 {sum(valid)}/{n} 帧，至少需要 {required} 帧')
    y, x = np.indices((gy, gx), dtype=np.float32) * 64
    mesh = np.stack([np.stack((f.mesh_src_x_2x - x, f.mesh_src_y_2x - y), axis=-1)
                     for f in alignment.frames]).astype('<f4')
    print(f'JSR_STAGE alignment={aligned-a:.3f} accepted={sum(valid)}/{n} '
          + ' '.join(f'{name}={value:.3f}' for name, value in times.items()), flush=True)
    del frames
    gain = (int(max(ref.white)) - ref.black) / work_white
    lut = tables.get_gauss_lut(d['syn16_sigma'])
    red, blue, green = (ref.cfa.index(color) for color in 'RBG')
    green_parity = (green >> 1) ^ (green & 1)
    cfa_info = red | (blue << 2) | (green_parity << 4)
    uniform = struct.pack('<10IfI12f', w, h, n, 0, gx, gy, 0, 0, 0, 0,
                          float(np.flatnonzero(lut)[-1] + 1), cfa_info,
                          work_white, work_white, work_white, 0., *ref.black, *gain)
    table = np.zeros(352 + n, '<i4')
    table[:256], table[352:] = lut, valid
    if coeffs is not None:
        table[312:318] = coeffs.view(np.int32)
    if advanced:
        from classic_gpu import motion_table
        prepare_guides(fixture.with_name('guides.bin'), metas, tables, d, valid,
                       shot, read, guide_scale, w, h, gx, gy)
        if d['hheld_bs_sw']:
            motion_table(table, d)
            table[301] = len(table)
    for i, phase in enumerate(('RB', 'G')):
        start = 256 + 24*i
        clip, post = (d[key + '.' + phase] for key in ('hheld_Ghpf_clip', 'hheld_Ghpf_clip_post'))
        table[start+1:start+9] = [d['hheld_Ghpf_gain.'+phase], d['hheld_Ghpf_coreth.'+phase], -clip, clip,
                                  d['hheld_post_ap_gain.'+phase], d['hheld_Gpost_coreth.'+phase], -post, post]
    ob, wb, inverse, scale, lo, hi = input_codes(dict(cfa=ref.cfa, black=ref.black, white=ref.white,
                                                    wb=ref.wb, working_white=work_white), d)
    table[304:311] = [*motion_ratios(wb), d['hheld_RGBG_core1'], d['hheld_RGBG_shiftr'],
                          d['hheld_rawbuf_h_gain.RB'], d['hheld_rawbuf_coreth.RB'], d['hheld_rawbuf_h_clip.RB']]
    table[320:335] = [*ob, *wb, *inverse, *scale.view(np.int32), lo, hi, 4]
    table[336:339] = [d['hheld_rawbuf_h_gain.G'], d['hheld_rawbuf_coreth.G'], d['hheld_rawbuf_h_clip.G']]
    with fixture.open('r+b') as f:
        f.write(uniform)
        table.tofile(f)
        mesh.tofile(f)
        if f.tell() != offset:
            raise RuntimeError('JSR mesh dimensions differ')
    return (2*h, 2*w), ref


def registration_parameters(w, h, iso, work_white):
    from dsp_tables import ClassicTables

    tables = ClassicTables()
    d = tables.build_descriptor(iso_speed=iso)
    fullwell, read_e, shot, read = measured_ptc(iso, work_white)
    peak = int(tables.vst_table_4096[-1])
    tables.vst_table_4096, guide_scale = vst_curve(shot, read, peak)
    for k in ('bm_ref_roi_xs', 'bm_ref_roi_w', 'bm_subroi_w', 'bm_subpitch_w',
              'bm_ref_roi_ys', 'bm_ref_roi_h', 'bm_subroi_h', 'bm_subpitch_h'):
        scale = w / 6008 if k.endswith(('xs', '_w')) else h / 4008
        d[k] = max(4, 2 * round(d[k] * scale / 2))
    return tables, d, fullwell, read_e, shot, read, peak, guide_scale


def align_frames(stage, native, frames, metas, parameters, tca, work_white, iso, *, load_codes=None):
    tables, d, fullwell, read_e, shot, read, peak, _ = parameters
    n = len(frames)
    h, w = frames[0].shape
    cv2.setNumThreads(2)
    reg_metas = [SimpleNamespace(ob_rggb_14b=(0,)*4,
                  wb_rggb_q8=tuple(256 if color == 'G' else round(256*gain)
                                   for color, gain in zip(m.cfa, m.wb))) for m in metas]
    times = dict(plane=0., coarse=0., blocks=0.)
    plane, coarse, match = stage.registration_plane, stage.global_costs, stage.match_blocks
    native_plane = native.jsr_registration_plane
    native_plane.argtypes = [ct.c_void_p, ct.c_int, ct.c_int, ct.c_void_p, ct.c_void_p, ct.c_void_p]
    native_plane.restype = None
    # The matcher looks up half the summed WB-corrected 2x2 Bayer codes.
    # Propagate the independent site variances for a locally neutral patch.
    gains = np.asarray(reg_metas[0].wb_rggb_q8, dtype=np.float64) / 256.
    reg_shot = shot * gains.sum() / 8.
    reg_read = read * (gains @ gains) / 4.
    vst, _ = vst_curve(reg_shot, reg_read, peak)
    print(f'JSR_PTC iso={iso} fullwell_e={fullwell:.4f} read_e={read_e:.4f} '
          f'work_white={work_white} shot={shot:.7g} read_var={read:.7g} '
          f'reg_shot={reg_shot:.7g} reg_read_var={reg_read:.7g}', flush=True)

    def timed(name, fn):
        def run(*args):
            began = monotonic()
            result = fn(*args)
            times[name] += monotonic()-began
            return result
        return run

    def encode_plane(i):
        codes = frames[i] if load_codes is None else load_codes(i)
        dense = np.empty((h, w), np.int16)
        gains = np.asarray(reg_metas[i].wb_rggb_q8, dtype=np.int32)
        native_plane(codes.ctypes.data, h, w, gains.ctypes.data, vst.ctypes.data, dense.ctypes.data)
        return dense

    make_plane = timed('plane', encode_plane)

    with ThreadPoolExecutor(max_workers=2) as workers:
        if tca:
            fit = tca_estimator(native)
            ref = metas[0]
            tca_task = workers.submit(fit, frames[0], dict(cfa=ref.cfa, wb=ref.wb, span=ref.span,
                                                           working_white=work_white), tables, True)
        else:
            tca_task = None
        next_index = 0
        next_plane = workers.submit(make_plane, 0)

        def take_plane(*args):
            nonlocal next_index, next_plane
            result = next_plane.result()
            next_index += 1
            if next_index < n:
                next_plane = workers.submit(make_plane, next_index)
            return result

        stage.registration_plane = take_plane
        stage.global_costs = timed('coarse', coarse)
        stage.match_blocks = timed('blocks', match)
        try:
            alignment = stage.run_stage1_alignment(frames, reg_metas, tables, d)
        finally:
            stage.registration_plane, stage.global_costs, stage.match_blocks = plane, coarse, match
        aligned = monotonic()
        coeffs, tca_report = tca_task.result() if tca_task else (None, {'status': 'off'})
    return alignment, times, coeffs, tca_report, aligned


if __name__ == '__main__':
    started = monotonic()
    lib = Path(os.environ['JTL_LIB'])
    job = Path(sys.argv[1])
    spec = json.loads((job / 'job.json').read_text('utf8'))
    paths = [str(job / f'{i:02d}.dng') for i in range(10)]
    fixture, pixels = job / 'frames.bin', job / 'merged.u16'
    engine = [lib / 'libJCamJsrSf.so', fixture, Path(__file__).with_name('classic.wgsl'), pixels]
    advanced = spec.get('advancedArtifact', False)
    if advanced:
        engine.extend([Path(__file__).with_name('classic_guides.wgsl'), job / 'guides.bin',
                       job / 'reference.u16', job / 'artifact.u16'])
    engine.append('--wait-input')
    with subprocess.Popen(engine, stdin=subprocess.PIPE) as gpu:
        try:
            shape, reference = make_fixture(fixture, paths, spec, lib)
            gpu.stdin.write(b'1')
            gpu.stdin.close()
            from dng import export, prepare_export
            lut, gain = prepare_export(job, paths[0], shape, reference)
            gpu.wait(timeout=140)
            if gpu.returncode:
                raise subprocess.CalledProcessError(gpu.returncode, engine)
        finally:
            if gpu.poll() is None:
                gpu.kill()
    fixture.unlink()
    export(job, shape, reference, spec, lut, gain)
    print(f'JSR_STAGE complete={monotonic()-started:.3f}', flush=True)
