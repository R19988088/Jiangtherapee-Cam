import cv2
import numpy as np
import os


SMOOTH = np.array([
    [0, 1, 2, 2, 2, 1, 0],
    [1, 3, 6, 8, 6, 3, 1],
    [2, 6, 13, 15, 13, 6, 2],
    [2, 8, 15, 20, 15, 8, 2],
    [2, 6, 13, 15, 13, 6, 2],
    [1, 3, 6, 8, 6, 3, 1],
    [0, 1, 2, 2, 2, 1, 0],
], dtype=np.float32)


def registration_plane(raw14, black12, gain_q8, vst):
    global _gpu_failed
    if (not _gpu_failed and raw14.dtype==np.uint16 and raw14.shape[1]%2==0 and
            raw14.size>=1024*1024 and os.environ.get('JSR_CLASSIC_DEVICE','auto').lower()!='cpu'):
        try:
            from classic_registration_gpu import registration
            return registration(raw14,black12,gain_q8,vst)
        except Exception as exc:
            print('CLASSIC_REGISTRATION_CPU_FALLBACK|'+str(exc),flush=True)
            _gpu_failed=True
    return registration_cpu(raw14,black12,gain_q8,vst)


_gpu_failed=False


def registration_cpu(raw14, black12, gain_q8, vst):
    height, width = raw14.shape
    encoded = np.empty((height, width), np.uint8)
    previous = None
    for start in range(0, height, 128):
        source = raw14[start:start+128]
        linear = source.astype(np.int32) >> 2
        for index, (black, gain) in enumerate(zip(black12, gain_q8)):
            row, col = divmod(index, 2)
            channel = linear[row::2, col::2]
            channel -= int(black)
            channel *= int(gain)
            channel >>= 8
            np.clip(channel.astype(np.int16), 0, 4095, out=channel)
        horizontal = linear.copy()
        horizontal[:, 1:] += linear[:, :-1]
        horizontal[:, 0] *= 2
        total = horizontal.copy()
        total[1:] += horizontal[:-1]
        total[0] += horizontal[0] if previous is None else previous
        previous = horizontal[-1].copy()
        total >>= 1
        key = np.minimum(total, 4095)
        overflow = np.minimum((total-key) >> 4, 448)
        encoded[start:start+len(source)] = np.minimum((vst[key]+overflow) >> 4, 255)
    dense = cv2.filter2D(encoded, cv2.CV_16U, SMOOTH, borderType=cv2.BORDER_REPLICATE)
    dense += 8
    dense >>= 4
    return dense.view(np.int16)


def registration_guides(dense, roi_x=4, roi_y=4):
    height, width = dense.shape
    phase_x, phase_y = (roi_x+4) % 8, (roi_y+4) % 8
    half_rows = np.arange(height//2)
    odd = (phase_y & 1) * ((half_rows-2) % 4 >= phase_y//2)
    half = np.ascontiguousarray(dense[2*half_rows+odd, :2*(width//2):2] >> 4)
    y = np.minimum(8*np.arange(height//8)+4+phase_y, height-1)
    x = np.minimum(8*np.arange(width//8)+4+(phase_x & ~1), width-1)
    eighth = np.ascontiguousarray(dense[np.ix_(y,x)] >> 4)
    return half, eighth


def global_costs(reference_eighth, current_half, roi_x, roi_y, roi_w, roi_h):
    px, py = (roi_x+4) % 8, (roi_y+4) % 8
    rx, ry = (roi_x-px)//8, (roi_y-py)//8
    cx, cy = roi_x//2, roi_y//2
    height, width = current_half.shape
    count_x = (roi_w//8//32)*32
    count_y = roi_h//8
    if count_x == 0:
        count_x = roi_w//8
    x0 = max(0, -rx, (15-cx+3)//4)
    y0 = max(0, -ry, (15-cy+3)//4)
    x1 = min(count_x, reference_eighth.shape[1]-rx, (width-16-cx)//4+1)
    y1 = min(count_y, reference_eighth.shape[0]-ry, (height-16-cy)//4+1)
    if x1<=x0 or y1<=y0:
        raise ValueError('配准图像的有效区域不足')
    reference = np.ascontiguousarray(reference_eighth[ry+y0:ry+y1,rx+x0:rx+x1],np.uint8)
    h, w = reference.shape
    surface = np.empty((31,31),np.uint32)
    for dy in range(4):
        for dx in range(4):
            decimated = np.ascontiguousarray(current_half[dy::4,dx::4],np.uint8)
            for sy in range((dy-cy+15)%4,31,4):
                y = (cy+sy-15)//4+y0
                for sx in range((dx-cx+15)%4,31,4):
                    x = (cx+sx-15)//4+x0
                    surface[sy,sx] = int(cv2.norm(reference, decimated[y:y+h,x:x+w], cv2.NORM_L1)) & 0xffffffff
    return surface
