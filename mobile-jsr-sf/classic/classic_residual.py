import numpy as np


def reliable_matches(minima, spread, score, desc):
    threshold = np.float32(desc['rel_ddrate_th']) / np.float32(100)
    return ((minima > 0) & (minima <= desc['rel_th_3rdnum'])
            & (spread < desc['rel_sub3_dist_th']) & (score >= threshold))


def grid_zones(shape):
    height, width = shape
    y, x = np.indices(shape)
    x = np.minimum(x, width-1-x)
    y = np.minimum(y, height-1-y)
    return np.where(x+y <= 1, 2, np.where((x < 3) | (y < 2), 1, 0))


def residual_limits(minima, score, desc):
    def threshold(key):
        return np.float32(desc[key]) / np.float32(100)
    zone = grid_zones(minima.shape)
    unique = minima == 1
    edge = np.where(unique & (score > threshold('rel_ddrate_th_n1')),
                    threshold('rel_diff_valid_th_n1'), threshold('rel_diff_valid_th'))
    center = np.where(unique & (score > threshold('rel_ddrate_th_n0')),
                      threshold('rel_diff_valid_th_n0'), threshold('rel_diff_valid_th0'))
    limit = np.where(zone == 2, threshold('rel_diff_valid_th2'), np.where(zone == 1,edge,center))
    return limit * limit


def neighborhood_deviation(dx, dy):
    deviation = np.zeros_like(dx)
    if min(dx.shape) < 3:
        return deviation
    valid = (dx < 999) & (dy < 999)
    interior = deviation[1:-1,1:-1]
    for axis in (dx, dy):
        values = np.lib.stride_tricks.sliding_window_view(axis, (3,3))
        lower = np.full_like(interior, 1000)
        upper = np.full_like(interior, -1000)
        valid_axis = np.where(valid, axis, np.float32(-999))
        high_values = np.lib.stride_tricks.sliding_window_view(valid_axis, (3,3))
        for y in range(3):
            for x in range(3):
                if x != 1 or y != 1:
                    np.minimum(lower, values[:,:,y,x], out=lower)
                    np.maximum(upper, high_values[:,:,y,x], out=upper)
        center = axis[1:-1,1:-1]
        np.maximum(interior, lower-center, out=interior)
        np.maximum(interior, center-upper, out=interior)
    deviation[deviation > 900] = 0
    return deviation


def filter_residuals(dx, dy, square_error, valid, minima, score, desc):
    keep = valid & (square_error <= residual_limits(minima, score, desc))
    invalid = np.float32(999)
    x, y = np.where(keep, dx, invalid), np.where(keep, dy, invalid)
    excursion = neighborhood_deviation(x,y)
    limit = np.float32(desc['rel_diff_round_th']) / np.float32(100)
    lower = np.float32(desc['rel_diff_round_th2']) / np.float32(100)
    weak = np.float32(desc['rel_ddrate_th_round']) / np.float32(100)
    reject = (excursion > limit) | ((excursion > lower) & (score < weak))
    return fill_residuals(np.where(reject,invalid,x), np.where(reject,invalid,y))


def fill_residuals(dx, dy):
    dx, dy = np.asarray(dx,np.float32), np.asarray(dy,np.float32)
    valid = (dx < np.float32(999)) & (dy < np.float32(999))
    h,w = dx.shape
    def neighborhood(data):
        padded = np.pad(data,1,mode='reflect')
        return [padded[y:y+h,x:x+w] for y in range(3) for x in range(3)]
    neighbors = neighborhood(valid)
    pairs = np.zeros((h,w),np.int32)
    for i in range(4):
        pairs += neighbors[i] | neighbors[8-i]
    denominator = (2*pairs).astype(np.float32)
    def repair(data):
        a,b,c,d,e,f,g,h_,i = neighborhood(np.where(valid,data,np.float32(0)))
        total = (((a+d)+g) + ((c+f)+i)) + ((b+e)+h_)
        filled = np.divide(total,denominator,out=np.zeros_like(total),where=denominator>0)
        return np.where(valid,data,filled)
    return repair(dx),repair(dy)
