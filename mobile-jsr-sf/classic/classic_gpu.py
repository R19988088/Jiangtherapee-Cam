import struct, time
from pathlib import Path
import numpy as np


def layout_for(ad, n, h, w, advanced):
    cap = min(ad.limits['max-storage-buffer-binding-size'], ad.limits['max-buffer-size'])
    W2 = 2 * w
    cells = (w // 2) * (h // 2)
    rawbytes = n * h * w * 2
    maskbytes = cells * 8 if advanced else 4
    halo = 24
    stripe = min(256, ((cap // (16 * W2)) - 2 * halo) // 2 * 2)
    if stripe >= 144:
        stripe = 144
    elif 2*h > stripe:
        halo += 74
        stripe = min(144, ((cap // (16 * W2)) - 2 * halo) // 2 * 2)
    if stripe < 16 or max(rawbytes, maskbytes) > cap:
        raise RuntimeError('该组图像超过适配器单缓冲区上限')
    cap_req = max(rawbytes, maskbytes, 16 * W2 * (stripe + 2 * halo), 16 * cells if advanced else 0)
    return stripe, halo, maskbytes, cap_req


REFERENCE_PASSES=('motion_sites','motion_smooth','motion_chroma','motion_bases','motion_finish')


def motion_table(table,desc):
    from classic_motion import green_parameters
    for ch,lo,sharp in [('G',265,274),('RB',289,297)]:
        table[lo:lo+8]=green_parameters(desc,ch)
        table[sharp:sharp+4]=[desc['hheld_lpf_bufa_p_'+key] for key in
                              ('gain_'+ch,'core_'+ch,'clip_'+ch+'_min','clip_'+ch+'_max')]
    table[278:280]=[desc['hheld_bs_alpha'],desc['hheld_bs_gain']]


def prepare_device(shape, advanced):
    import wgpu
    ad = wgpu.gpu.request_adapter_sync(power_preference='high-performance')
    if str(ad.info['adapter_type']).lower() == 'cpu':
        raise RuntimeError('WGPU 适配器为软件渲染')
    _, _, _, size = layout_for(ad, *shape, advanced)
    return ad, ad.request_device_sync(
        required_limits={
            'max-storage-buffer-binding-size': size,
            'max-buffer-size': size,
            'max-storage-buffers-per-shader-stage': 10,
        }
    )


def render(a, m, mx, my, valid, t, lut, d, advanced, out, progress, prepared, noise, tca_coeffs=None, alignment=None,reference_codes=None,motion_map=None):
    import wgpu
    U = wgpu.BufferUsage
    ad, dev = prepared.result() if prepared is not None else prepare_device(a.shape, advanced)
    n, h, w = a.shape
    W2, H2 = 2 * w, 2 * h
    import classic_projection as projection
    from classic_sharp import input_codes, motion_ratios
    settings = input_codes(m[0],d)
    red = m[0]['cfa'].index('R')
    blocks = projection.enabled(valid,h,w,tca_coeffs)
    cells = (w // 2) * (h // 2)
    stripe, halo, maskbytes, _ = layout_for(ad, n, h, w, advanced)
    B = stripe + 2 * halo
    native_motion = advanced and w>=128 and h>=82 and d['hheld_bs_sw']
    native_bytes=2*w*min(h,B//2+28) if native_motion and reference_codes is not None else 0
    plan_size = 0
    if blocks:
        delta = projection.projection_displacements(mx,my,w,h,red,alignment,d)
        _,ny,nx,_ = delta.shape
        plan_size = min(ny,(B+63)//64+2)*nx*8*(18+20*n)*4
        from classic_projection_edges import prepare
        edge_map,patches = prepare(a,valid,delta,lut,settings,red)
    edge_bytes = edge_map.nbytes+2*patches.nbytes if blocks else 0
    rawbytes = a.nbytes

    mem = (
        rawbytes
        + maskbytes
        + mx.nbytes * 2
        + max((80 * B + 4 * stripe) * W2, (40 * cells + 32768) if advanced else 0)
        + plan_size + edge_bytes + native_bytes + 8192
    )
    buffers = []

    def buf(size, usage, data=None):
        size = (int(size) + 3) // 4 * 4
        b = dev.create_buffer(size=size, usage=usage)
        buffers.append(b)
        if data is not None:
            dev.queue.write_buffer(b, 0, data)
        return b

    try:
        if mem > 3_400_000_000:
            raise RuntimeError('该组 GPU 工作集超出 4 GB 规划余量')
        uni = buf(96, U.UNIFORM | U.COPY_DST)
        raw = buf(rawbytes, U.STORAGE | U.COPY_DST)

        frame_bytes = a[0].nbytes
        batch = max(1, (96*1024**2) // frame_bytes)
        for f in range(n):
            dev.queue.write_buffer(raw, f * frame_bytes, a[f])
            if rawbytes > 96*1024**2 and ((f+1) % batch == 0 or f+1 == n):
                dev.queue.submit([])
                dev.queue.on_submitted_work_done_sync()
        gy, gx = mx.shape[1:]
        Y, X = np.indices((gy, gx), np.float32)
        mesh = np.stack((mx - 64.0 * X, my - 64.0 * Y), axis=-1).astype(np.float32)
        mb = buf(mesh.nbytes, U.STORAGE | U.COPY_DST, mesh)
        mask = buf(maskbytes, U.STORAGE | U.COPY_DST)

        mark = time.perf_counter()
        guide_stats = {}
        if advanced and motion_map is not None:
            weights,guide_stats=motion_map
            dev.queue.write_buffer(mask,0,weights)
            guide_stats=dict(guide_stats)
        elif advanced:
            startbuf = len(buffers)
            vs = dict(binding=0, visibility=wgpu.ShaderStage.COMPUTE, buffer={'type': 'uniform'})
            gl = dev.create_bind_group_layout(
                entries=[vs]
                + [
                    dict(
                        binding=i,
                        visibility=wgpu.ShaderStage.COMPUTE,
                        buffer={'type': 'read-only-storage' if i <= 3 else 'storage'},
                    )
                    for i in range(1, 9)
                ]
            )
            gsl = dev.create_shader_module(code=Path(__file__).with_name('classic_guides.wgsl').read_text('utf8'))
            glay = dev.create_pipeline_layout(bind_group_layouts=[gl])
            gps = {
                k: dev.create_compute_pipeline(layout=glay, compute={'module': gsl, 'entry_point': k})
                for k in ('guide', 'compare', 'coarse_pool', 'coarse_filter', 'final_mask')
            }

            st = int(d['hheld_still_th'])
            mv = int(d['hheld_move_th'])
            shift = 5 + max(0, max(1, mv - st).bit_length() - 1)
            assert t.k_gauss5x5.sum() == 256 and t.k_wbm_3x3.sum() == 16


            extra_params = [
                st,
                mv,
                shift,
                int(d['hheld_still_max']),
                int(d['hheld_blend_gain']),
                int(d['hheld_blend_offset']),
                int(d['hheld_blend_min']),
                int(d['hheld_blend_max']),
                int(d.get('lmdet_diff_gain_Y', 96)),
                int(d.get('hheld_gain_uv_diff', 1024)),
                int(d.get('lmdet_edge_core_th_Y', 50)),
                int(d.get('lmdet_edge_gain_Y', 48)),
                int(d.get('lmdet_diffG_core_th', 150)),
                int(d.get('lmdet_diffG_gain', 128)),
                int(d.get('synhires_mvdet_low_th', 0)),
                int(d.get('synhires_mvdet_high_th', 256)),
                int(d.get('minY_alpha', 64)),
                int(d['hheld_flag_max']),
            ]

            table = np.concatenate((t.vst_table_4096, t.k_gauss5x5.ravel(), t.k_wbm_3x3.ravel(), extra_params, noise.ravel())).astype(np.int32)
            gt = buf(table.nbytes, U.STORAGE | U.COPY_DST, table)
            ref = buf(cells * 16, U.STORAGE)
            cur = buf(cells * 16, U.STORAGE)
            work = buf(cells * 8, U.STORAGE)
            cnt = buf(8, U.STORAGE | U.COPY_SRC)

            valid_nonref = int(np.sum(valid[1:]))
            ord_idx = min(3, max(0, min(int(d.get('lmdet_mvdet_minframe_th', 4)), max(1, valid_nonref)) - 1))

            enc = dev.create_command_encoder()
            last_gb = None
            for f in range(n):
                if not valid[f]:
                    continue
                cs = m[f]['cfa']
                gr = [i for i, v in enumerate(cs) if v == 'G']
                ch = cs.index('R') | (cs.index('B') << 2) | (gr[0] << 4) | (gr[1] << 6)
                un = buf(
                    64,
                    U.UNIFORM | U.COPY_DST,
                    struct.pack('<8I4f4I', w // 2, h // 2, n, f, gx, gy, ch, ord_idx, *m[f]['wb'], *m[f].get('sat_offset', [0] * 4)),
                )
                gb = dev.create_bind_group(
                    layout=gl,
                    entries=[dict(binding=i, resource={'buffer': b}) for i, b in enumerate((un, raw, mb, gt, ref, cur, work, mask, cnt))],
                )
                last_gb = gb

                def dispatch(k, bind_grp=gb, divisor=1):
                    cc = enc.begin_compute_pass()
                    cc.set_pipeline(gps[k])
                    cc.set_bind_group(0, bind_grp)
                    cc.dispatch_workgroups((w // 2 + 16*divisor-1) // (16*divisor), (h // 2 + 8*divisor-1) // (8*divisor))
                    cc.end()

                dispatch('guide')
                if f:
                    dispatch('compare')
            dispatch('coarse_pool', last_gb, 4)
            dispatch('coarse_filter', last_gb, 4)
            dispatch('final_mask', last_gb)
            dev.queue.submit([enc.finish()])
            totals = np.frombuffer(dev.queue.read_buffer(cnt), dtype=np.uint32)
            guide_stats = dict(motion_detector='calibrated_multiframe',
                motion_fallback_pct=25.0 * int(totals[0]) / cells,
                near_white_pct=100.0 * int(totals[1]) / cells,
                highlight_guard_pct=0.0,
            )
            for b in buffers[startbuf:]:
                b.destroy()
            del buffers[startbuf:]

        guide_stats['guides_s'] = round(guide_stats.get('guides_s',0.)+time.perf_counter()-mark,4)
        proj_mark = time.perf_counter()


        tbl = np.zeros(352 + n, dtype=np.int32)
        tbl[352:] = valid
        if tca_coeffs is not None:
            tbl[312:318] = np.ascontiguousarray(tca_coeffs, dtype=np.float32).view(np.int32)
        tbl[:256] = lut
        if native_motion:
            motion_table(tbl,d)
        for idx_p, p in enumerate(('RB', 'G')):
            kb = 256 + idx_p * 24
            cl = int(d['hheld_Ghpf_clip.' + p])
            cp = int(d['hheld_Ghpf_clip_post.' + p])
            tbl[kb+1:kb+9] = [
                d['hheld_Ghpf_gain.'+p], d['hheld_Ghpf_coreth.'+p], -cl, cl,
                d['hheld_post_ap_gain.'+p], d['hheld_Gpost_coreth.'+p], -cp, cp,
            ]
        ob,gain,inverse,scale,lo,hi=settings
        tbl[304:311] = [
            *motion_ratios(gain),
            d['hheld_RGBG_core1'], d['hheld_RGBG_shiftr'], d['hheld_rawbuf_h_gain.RB'],
            d['hheld_rawbuf_coreth.RB'], d['hheld_rawbuf_h_clip.RB'],
        ]
        tbl[320:323]=ob
        tbl[323:326]=gain
        tbl[326:329]=inverse
        tbl[329:332]=scale.view(np.int32)
        tbl[332:334]=[lo,hi]
        tbl[334]=4
        tbl[336:339]=[d['hheld_rawbuf_h_gain.G'],d['hheld_rawbuf_coreth.G'],d['hheld_rawbuf_h_clip.G']]
        if blocks:
            tbl[340:343] = [1,nx,ny]
            tbl[344] = len(tbl)+plan_size//4
            tbl[345] = tbl[344]+edge_map.size
        if native_bytes:
            tbl[301]=(tbl.nbytes+plan_size+edge_bytes)//4
        tb = buf(tbl.nbytes+plan_size+edge_bytes+native_bytes, U.STORAGE | U.COPY_DST, tbl)
        if blocks:
            dev.queue.write_buffer(tb,int(tbl[344])*4,edge_map)
            if patches.size:
                dev.queue.write_buffer(tb,int(tbl[345])*4,patches.astype(np.int32))

        buf_a = buf(W2 * B * 16, U.STORAGE)
        buf_b = buf(W2 * B * 16, U.STORAGE)
        buf_bs = buf(W2 * B * 16, U.STORAGE)
        buf_cent_rg = buf(W2 * B * 16, U.STORAGE)
        buf_cent_ba = buf(W2 * B * 16, U.STORAGE)
        result = buf(W2 * stripe * 4, U.STORAGE | U.COPY_SRC)

        layout = dev.create_bind_group_layout(
            entries=[
                dict(
                    binding=i,
                    visibility=wgpu.ShaderStage.COMPUTE,
                    buffer={'type': 'uniform' if i == 0 else ('read-only-storage' if i < 5 else 'storage')},
                )
                for i in range(11)
            ]
        )
        pl = dev.create_pipeline_layout(bind_group_layouts=[layout])
        sh = dev.create_shader_module(code=Path(__file__).with_name('classic.wgsl').read_text('utf8'))
        entry_names = (
            'pass1_project',
            'pass2_recenter',
            *(('pass_motion_filter','pass_motion_colour') if advanced else ()),
            *(REFERENCE_PASSES if native_motion else ()),
            'pass_phase_input',
            'pass4b_prelpf',
            'pass4c_hpf1',
            'pass_stage6_mix', 'pass_green_detail', 'pass_green_phase',
            'pass5_finish',
        )
        pipelines = [dev.create_compute_pipeline(layout=pl, compute={'module': sh, 'entry_point': k}) for k in entry_names]
        if blocks:
            block_shader = dev.create_shader_module(code=Path(__file__).with_name('classic_projection.wgsl').read_text('utf8'))
            block_pipes = [dev.create_compute_pipeline(layout=pl,compute={'module':block_shader,'entry_point':k})
                           for k in ('block_project','block_recenter')]
        bg = dev.create_bind_group(
            layout=layout,
            entries=[
                dict(binding=i, resource={'buffer': b})
                for i, b in enumerate((uni, raw, mb, mask, tb, buf_a, buf_b, buf_bs, buf_cent_rg, buf_cent_ba, result))
            ],
        )

        cfa = m[0]['cfa']
        r_idx = cfa.index('R')
        b_idx = cfa.index('B')
        g0_idx = next(i for i, ch in enumerate(cfa) if ch == 'G')
        g_parity = ((g0_idx >> 1) + (g0_idx & 1)) & 1
        cfa_info = r_idx | (b_idx << 2) | (g_parity << 4)

        work_white = float(m[0]['working_white'])
        blacks_flat = [float(x) for x in np.ravel(m[0]['black'])]

        nz = np.flatnonzero(lut)
        lut_limit = float(int(nz[-1]) + 1) if len(nz) > 0 else 66.0
        flags = int(advanced)
        holes = 0

        from classic_sharp import output_bands
        for y,end in output_bands(H2,stripe,r_idx//2):
            lo = max(0, y - halo)
            hi = min(H2, end + halo)
            rows_halo = hi - lo
            rows_out = end - y
            if native_bytes:
                band=h-hi//2 if red&2 else lo//2
                y0,y1=max(0,band-14),min(h,band+rows_halo//2+14)
                dy,dx=(-1 if red&2 else 1),(-1 if red&1 else 1)
                codes=np.ascontiguousarray(reference_codes[::dy,::dx][y0:y1])
                dev.queue.write_buffer(tb,int(tbl[301])*4,codes)
            if blocks:
                first,stop = projection.band_limits(lo,hi,H2,red//2,ny)
                plan = projection.block_plan(delta,valid,lut,w,h,first,stop)
                if plan.nbytes:
                    dev.queue.write_buffer(tb,tbl.nbytes,plan)
                dev.queue.write_buffer(tb,343*4,np.array([first],np.int32))
            dev.queue.write_buffer(
                uni,
                0,
                struct.pack(
                    '<10IfI12f',
                    w,
                    h,
                    n,
                    flags,
                    gx,
                    gy,
                    lo,
                    rows_halo,
                    y,
                    rows_out,
                    lut_limit,
                    cfa_info,
                    work_white,
                    work_white,
                    work_white,
                    0.0,
                    *blacks_flat,
                    *m[0]['output_gain'],
                ),
            )
            enc = dev.create_command_encoder()
            pass_rows = [rows_halo] * (len(pipelines)-1) + [rows_out]
            passes = [(pi,w,pr//2+28) if name in REFERENCE_PASSES[:-1] else (pi,W2,pr)
                      for name,pi,pr in zip(entry_names,pipelines,pass_rows)]
            if blocks and stop>first:
                passes[2:2] = [(block_pipes[0],32*nx,rows_halo),(block_pipes[1],W2,rows_halo)]
            for pi, pw, pr in passes:
                c = enc.begin_compute_pass()
                c.set_pipeline(pi)
                c.set_bind_group(0, bg)
                c.dispatch_workgroups((pw + 15) // 16, (pr + 7) // 8)
                c.end()
            dev.queue.submit([enc.finish()])
            block = np.frombuffer(dev.queue.read_buffer(result, 0, W2 * rows_out * 4), dtype=np.uint32).reshape(rows_out, W2)
            holes += int(np.count_nonzero(block >> 16))
            out[y:end] = block.astype(np.uint16)
            progress(40 + int(49 * end / H2), 'WGPU 全平面超分、色差融合与双通锐化')

        return dict(
            backend='wgpu',
            block_projection=blocks,
            adapter=ad.info['device'],
            graphics_api=ad.info['backend_type'],
            planned_gpu_bytes=mem,
            stripe_hr=stripe,
            zero_weight_pct=100.0 * holes / float(W2 * H2),
            projection_s=round(time.perf_counter() - proj_mark, 4),
            **guide_stats,
        )
    finally:
        for b in reversed(buffers):
            b.destroy()
        dev.destroy()
