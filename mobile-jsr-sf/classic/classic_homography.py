import numpy as np

from classic_projection_mesh import forward_optics, project_points, reverse_optics


def center_axis(src, dst):
    src, dst = np.asarray(src, 'f4'), np.asarray(dst, 'f4')
    rem = len(src) % 8
    lanes = np.zeros(8, 'f4')
    for x in src[:rem]:
        lanes[0] += x
    for block in src[rem:].reshape(-1, 8):
        lanes += block
    a = lanes[:4] + lanes[4:]
    mean = ((a[0]+a[2])+(a[1]+a[3]))/np.float32(len(src))
    return src-mean, dst-mean, mean


def normal_system(x, y, u, v):
    design = np.zeros((2*len(x), 8), np.float32)
    design[::2, :3] = np.column_stack((x, y, np.ones_like(x)))
    design[1::2, 3:6] = design[::2, :3]
    design[::2, 6:] = np.column_stack((-(x*u), -(y*u)))
    design[1::2, 6:] = np.column_stack((-(x*v), -(y*v)))
    measured = np.column_stack((u, v)).ravel()
    normal = np.cumsum(design[:, :, None]*design[:, None, :], axis=0)[-1]
    rhs = np.cumsum(design*measured[:, None], axis=0)[-1]
    rhs[:2] = -normal[2,6:]
    rhs[3:5] = -normal[5,6:]
    for i in (0, 3):
        normal[i+1, 6] = normal[6, i+1] = normal[i, 7]
    return normal, rhs


def pair_sum(values, initial=np.float32(0)):
    n = len(values)
    even, odd = initial, np.float32(0)
    if n % 2:
        even += values[0]
    for i in range(n % 2, n, 2):
        even += values[i]
        odd += values[i+1]
    return even + odd


def symmetric_inverse(matrix):
    n = len(matrix)
    lower = np.eye(n, dtype=np.float32)
    diagonal = np.empty(n, np.float32)
    reciprocal = np.empty_like(diagonal)
    for i in range(n):
        row = lower[i, :i]
        diagonal[i] = matrix[i, i] - pair_sum(diagonal[:i]*(row*row))
        if abs(diagonal[i]) < np.float32(1e-10):
            return None
        reciprocal[i] = np.float32(1)/diagonal[i]
        for j in range(i+1, n):
            s = pair_sum(diagonal[:i]*(lower[j, :i]*row))
            lower[j, i] = (matrix[j, i]-s)*reciprocal[i]
    inverse = np.zeros_like(lower)
    for j in range(n-1, -1, -1):
        for i in range(j, -1, -1):
            s = pair_sum((lower[j+1:, i]*inverse[j+1:, j])[::-1])
            s = pair_sum((lower[i+1:j+1, i]*inverse[i+1:j+1, j])[::-1], s)
            inverse[i, j] = inverse[j, i] = (reciprocal[i] if i == j else np.float32(0))-s
    return inverse


def fit_matrix(source, target):
    if len(source) < 4:
        return None
    x, u, cx = center_axis(source[:, 0], target[:, 0])
    y, v, cy = center_axis(source[:, 1], target[:, 1])
    normal, rhs = normal_system(x, y, u, v)
    inverse = symmetric_inverse(normal)
    if inverse is None:
        return None
    fit = np.zeros(8, np.float32)
    for k in range(8):
        fit += inverse[:, k]*rhs[k]
    a, b, c, d, e, f, g, h = fit
    gx, hy = g*cx, h*cy
    a, b, d, e = a+gx, b+h*cx, d+g*cy, e+hy
    one = np.float32(1)
    c += cx*(one-a)-b*cy
    f += cy*(one-e)-d*cx
    return np.array([[a, b, c], [d, e, f], [g, h, one-(gx+hy)]], np.float32)


def invert_projection(matrix):
    work = matrix.copy()
    inverse = np.eye(3, dtype=np.float32)
    for col in range(3):
        pivot = work[col,col]
        if not abs(pivot) >= np.float32(1e-10):
            return None
        scale = np.float32(1)/pivot
        work[col] *= scale
        inverse[col] *= scale
        for row in range(3):
            if row != col:
                multiplier = work[row,col]
                work[row] -= multiplier*work[col]
                inverse[row] -= multiplier*inverse[col]
    return inverse


def fit_registration(centers, measured, valid, threshold, profile=None):
    ref = np.stack(forward_optics(*centers.astype('f4').T,profile),axis=-1)
    obs = np.stack(forward_optics(*measured.astype('f4').T,profile),axis=-1)
    preliminary = fit_matrix(obs[valid],ref[valid])
    if preliminary is None:
        return None
    try:
        px,py = project_points(*obs[valid].T,preliminary)
    except ValueError:
        return None
    dx,dy = np.abs(ref[valid,0]-px),np.abs(ref[valid,1]-py)
    distance = np.sqrt(dx*dx + dy*dy)
    keep = valid.copy()
    keep[valid] = distance < np.float32(threshold)/np.float32(100)
    obs_to_ref = fit_matrix(obs[keep],ref[keep])
    ref_to_obs = fit_matrix(ref[keep],obs[keep])
    if obs_to_ref is None or ref_to_obs is None:
        return None
    warp = invert_projection(obs_to_ref)
    if warp is None:
        return None
    try:
        predicted = np.column_stack(reverse_optics(*project_points(*ref.T,ref_to_obs),profile))
        corrected_x, corrected_y = project_points(*obs.T,obs_to_ref)
    except ValueError:
        return None
    ex, ey = ref[:,0]-corrected_x, ref[:,1]-corrected_y
    return warp, keep, predicted, ex*ex+ey*ey
