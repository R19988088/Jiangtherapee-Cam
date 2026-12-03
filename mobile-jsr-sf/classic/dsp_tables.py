from __future__ import annotations

import os
from pathlib import Path
os.environ.setdefault("NUMBA_CACHE_DIR", str(Path(__file__).resolve().parent / "cache"))

import json
import math
from bisect import bisect_left
from dataclasses import dataclass
from typing import Any, Dict, Tuple

import numpy as np
from numba import njit, prange


DEFAULT_TABLES_JSON = Path(__file__).resolve().parent / "classic_tables.json"


@dataclass
class RawFrameMeta:
    path: str
    height: int
    width: int
    raw_pattern: np.ndarray
    black_level_4ch: Tuple[int, int, int, int]
    ob_rggb_14b: Tuple[int, int, int, int]
    white_level_14b: int
    wb_rggb_q8: Tuple[int, int, int, int]
    iso_speed: float


class ClassicTables:


    def __init__(self, json_path: Path | str = DEFAULT_TABLES_JSON):
        with open(json_path, "r", encoding="utf-8") as f:
            data = json.load(f)
        self.raw_json = data
        self.vst_lut_256 = np.array(data["vst_piecewise_linear_12bit"]["lut_256"], dtype=np.int32)
        self.vst_slope_256 = np.array(data["vst_piecewise_linear_12bit"]["slope_256"], dtype=np.int32)

        g_luts = data["syn16_gaussian_q15_luts"]
        self.gauss_q15_sigma50 = np.array(g_luts["sigma_50_0x1454"], dtype=np.int32)
        self.gauss_q15_sigma150 = np.array(g_luts["sigma_150_0x1654"], dtype=np.int32)
        self.gauss_q15_sigma200 = np.array(g_luts["sigma_200_0x1854"], dtype=np.int32)


        x = np.arange(4096, dtype=np.int32)
        idx = x >> 4
        rem = x & 15
        self.vst_table_4096 = ((self.vst_lut_256[idx] << 4) + rem * self.vst_slope_256[idx]).astype(np.int16)


        k3 = data["spatial_kernels_3x3"]["kernels"]
        ke = data["spatial_kernels_extra"]
        self.k_gauss3x3 = np.array(k3["0x0c_gauss3x3"], dtype=np.int32)
        self.k_lap8_3x3 = np.array(k3["0x24_lap8_3x3"], dtype=np.int32)
        self.k_lap_diag = np.array(k3["0x3c_lap_diag_G"], dtype=np.int32)
        self.k_lap12_3x3 = np.array(k3["0x54_lap_weighted_mv"], dtype=np.int32)
        self.k_box3x3 = np.array(ke["0x0310_lmdet_box3x3"], dtype=np.int32)
        self.k_gauss5x5 = np.array(ke["0x0430_lmdet_gauss5x5"], dtype=np.int32)
        self.k_bs_4x4 = np.array(ke["0x0674_phase_lpf4x4_shift6"], dtype=np.int32)
        self.k_wbm_3x3 = np.array(ke["0x0574_coarse_lpf3x3_shift4"], dtype=np.int32)


        self.k_bs_ring7x7 = np.array([
            [1, 1, 1, 1, 1, 1, 1],
            [1, 0, 0, 0, 0, 1, 0],
            [1, 0, 0, 0, 0, 0, 1],
            [0, 0, 1, 1, 0, 0, 0],
            [1, 0, 0, 0, 0, 0, 1],
            [1, 0, 0, 0, 0, 1, 0],
            [1, 1, 1, 1, 1, 1, 1],
        ], dtype=np.int32)
        self.k_bs_disk7x7 = (1 - self.k_bs_ring7x7).astype(np.int32)

    def get_gauss_lut(self, syn16_sigma: int) -> np.ndarray:

        if syn16_sigma == 150:
            return self.gauss_q15_sigma150
        if syn16_sigma == 200:
            return self.gauss_q15_sigma200
        return self.gauss_q15_sigma50

    def build_descriptor(
        self,
        iso_speed: float = 100.0,
        profile_selector: int = 0,
        overrides: Dict[str, Any] | None = None,
    ) -> Dict[str, int]:


        prof = self.raw_json["profiles"][str(profile_selector)]
        knots = prof["nSV_knots"]
        iso_clamped = max(50.0, float(iso_speed))
        nsv = round(256.0 * math.log2(iso_clamped / 100.0))
        key = min(max(nsv, knots[0]), knots[-1])
        hi = bisect_left(knots, key)
        fields = prof["fields"]
        if key == knots[hi]:
            desc = {name: values[hi] for name, values in fields.items()}
        else:
            lo = hi - 1
            span = knots[hi] - knots[lo]
            left = knots[hi] - key
            right = key - knots[lo]
            desc = {
                name: (values[lo] * left + values[hi] * right + span // 2) // span
                for name, values in fields.items()
            }

        desc["_iso_speed"] = int(round(iso_clamped))
        desc["_nSV"] = nsv
        desc["_profile_selector"] = int(profile_selector)

        if overrides:
            for k, v in overrides.items():
                desc[k] = int(v)
        return desc


def extract_raw_meta_and_bayer(rw2_path: str | Path) -> Tuple[np.ndarray, RawFrameMeta, Any]:


    import rawpy
    p_str = str(rw2_path)
    with rawpy.imread(p_str) as raw:
        vis = raw.raw_image_visible.copy().astype(np.uint16)
        pat = np.array(raw.raw_pattern, dtype=np.int32)
        bl4 = tuple(int(x) for x in raw.black_level_per_channel)
        wl_ch = raw.camera_white_level_per_channel
        if wl_ch is not None and len(wl_ch) >= 3 and max(wl_ch) > 0:
            wl = int(min(x for x in wl_ch[:4] if x > 0))
        else:
            wl = int(raw.white_level)

        wb = raw.camera_whitebalance

        g_ref = float(wb[1]) if wb[1] > 0 else 256.0
        wb_r = int(round(256.0 * float(wb[0]) / g_ref))
        wb_g1 = 256
        wb_g2 = int(round(256.0 * float(wb[3] if wb[3] > 0 else wb[1]) / g_ref))
        wb_b = int(round(256.0 * float(wb[2]) / g_ref))

        color_matrix = np.array(raw.rgb_xyz_matrix[:3, :3], dtype=np.float64)


    iso_val = _try_read_rw2_iso(p_str)


    c00, c01 = int(pat[0, 0]), int(pat[0, 1])
    c10, c11 = int(pat[1, 0]), int(pat[1, 1])
    ob_00, ob_01, ob_10, ob_11 = bl4[c00], bl4[c01], bl4[c10], bl4[c11]


    assert c00 == 0 and c11 == 2, f"Unexpected CFA pattern {pat.tolist()} in {p_str}"
    ob_rggb = (ob_00, ob_01, ob_10, ob_11)
    wb_rggb = (wb_r, wb_g1, wb_g2, wb_b)

    meta = RawFrameMeta(
        path=p_str,
        height=int(vis.shape[0]),
        width=int(vis.shape[1]),
        raw_pattern=pat,
        black_level_4ch=bl4,
        ob_rggb_14b=ob_rggb,
        white_level_14b=wl,
        wb_rggb_q8=wb_rggb,
        iso_speed=iso_val,
    )
    extra = {
        "rgb_xyz_matrix": color_matrix,
        "camera_whitebalance_raw": [float(x) for x in wb],
    }
    return vis, meta, extra


def _try_read_rw2_iso(path: str) -> float:

    try:
        import struct as st
        with open(path, "rb") as f:
            buf = f.read(65536)
        if len(buf) < 16 or buf[:2] != b"II":
            return 100.0
        ifd0_off = st.unpack_from("<I", buf, 4)[0]
        if ifd0_off + 2 > len(buf):
            return 100.0
        n_ent = st.unpack_from("<H", buf, ifd0_off)[0]
        exif_off = 0
        for i in range(n_ent):
            pos = ifd0_off + 2 + i * 12
            if pos + 12 > len(buf):
                break
            tag, typ, cnt, val = st.unpack_from("<HHII", buf, pos)
            if tag == 0x0017 and typ == 3:
                iso = val & 0xFFFF
                if 25 <= iso <= 204800:
                    return float(iso)
            elif tag == 0x8769:
                exif_off = val
        if 0 < exif_off < len(buf) - 2:
            n_ex = st.unpack_from("<H", buf, exif_off)[0]
            for i in range(n_ex):
                pos = exif_off + 2 + i * 12
                if pos + 12 > len(buf):
                    break
                tag, typ, cnt, val = st.unpack_from("<HHII", buf, pos)
                if tag == 0x8827 and typ == 3:
                    iso = val & 0xFFFF
                    if 25 <= iso <= 204800:
                        return float(iso)
    except Exception:
        pass
    return 100.0


@njit(parallel=True, cache=False)
def conv3x3_s16(src: np.ndarray, k3: np.ndarray, shift: int, round_add: int = 0) -> np.ndarray:


    H, W = src.shape
    out = np.empty((H, W), dtype=np.int32)
    k00, k01, k02 = int(k3[0, 0]), int(k3[0, 1]), int(k3[0, 2])
    k10, k11, k12 = int(k3[1, 0]), int(k3[1, 1]), int(k3[1, 2])
    k20, k21, k22 = int(k3[2, 0]), int(k3[2, 1]), int(k3[2, 2])
    for y in prange(H):
        ym1 = y - 1 if y > 0 else 0
        yp1 = y + 1 if y + 1 < H else H - 1
        for x in range(W):
            xm1 = x - 1 if x > 0 else 0
            xp1 = x + 1 if x + 1 < W else W - 1
            acc = (
                int(src[ym1, xm1]) * k00 + int(src[ym1, x]) * k01 + int(src[ym1, xp1]) * k02 +
                int(src[y,   xm1]) * k10 + int(src[y,   x]) * k11 + int(src[y,   xp1]) * k12 +
                int(src[yp1, xm1]) * k20 + int(src[yp1, x]) * k21 + int(src[yp1, xp1]) * k22 +
                round_add
            )
            out[y, x] = acc >> shift
    return out


@njit(parallel=True, cache=False)
def conv5x5_s16(src: np.ndarray, k5: np.ndarray, shift: int, round_add: int = 0) -> np.ndarray:

    H, W = src.shape
    out = np.empty((H, W), dtype=np.int32)
    for y in prange(H):
        y0 = max(0, y - 2)
        y1 = max(0, y - 1)
        y2 = y
        y3 = min(H - 1, y + 1)
        y4 = min(H - 1, y + 2)
        ys = (y0, y1, y2, y3, y4)
        for x in range(W):
            x0 = max(0, x - 2)
            x1 = max(0, x - 1)
            x2 = x
            x3 = min(W - 1, x + 1)
            x4 = min(W - 1, x + 2)
            xs = (x0, x1, x2, x3, x4)
            acc = round_add
            for j in range(5):
                yj = ys[j]
                for i in range(5):
                    acc += int(src[yj, xs[i]]) * int(k5[j, i])
            out[y, x] = acc >> shift
    return out


@njit(parallel=True, cache=False)
def coring_gain_clip_4b000(
    src: np.ndarray,
    gain: int,
    shift: int,
    core_th: int,
    clip_min: int,
    clip_max: int,
) -> np.ndarray:


    H, W = src.shape
    out = np.empty((H, W), dtype=np.int16)
    for y in prange(H):
        for x in range(W):
            v = (int(src[y, x]) * gain) >> shift
            if v > core_th:
                v = v - core_th
            elif v < -core_th:
                v = v + core_th
            else:
                v = 0
            if v < clip_min:
                v = clip_min
            elif v > clip_max:
                v = clip_max
            out[y, x] = v
    return out


@njit(parallel=True, cache=False)
def soft_core_add_35e4a(diff: np.ndarray, th_map_or_scalar: np.ndarray, base: np.ndarray) -> np.ndarray:


    H, W = diff.shape
    out = np.empty((H, W), dtype=np.int32)
    is_scalar = (th_map_or_scalar.shape[0] == 1 and th_map_or_scalar.shape[1] == 1)
    th0 = int(th_map_or_scalar[0, 0]) if is_scalar else 0
    for y in prange(H):
        for x in range(W):
            d = int(diff[y, x])
            th = th0 if is_scalar else int(th_map_or_scalar[y, x])
            if -th <= d <= th:
                d = 0
            elif th < d <= 2 * th:
                d = 2 * (d - th)
            elif -2 * th <= d < -th:
                d = 2 * (d + th)
            out[y, x] = int(base[y, x]) + d
    return out
