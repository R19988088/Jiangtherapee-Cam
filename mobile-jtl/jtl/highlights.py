import numpy as np


RECOVERY_START = np.float32(0.97)


def recover(camera, wb, observed, cancelled):
    if cancelled():
        raise InterruptedError('已取消')
    white = wb[:3]
    clipped = observed >= white * np.float32(65535 * (1 - 1e-6))
    if not clipped.any():
        return camera

    for top in range(0, len(camera), 128):
        if cancelled():
            raise InterruptedError('已取消')
        rows = camera[top:top + 128]
        weight = np.clip((rows / white - RECOVERY_START) / (1 - RECOVERY_START), 0, 1)
        weight *= clipped
        if not weight.any():
            continue
        # As in the N7 preview, the largest white-balanced observation is the
        # minimum neutral estimate. Only raise channels near their sensor white.
        weight *= weight * (3 - 2 * weight)
        peak = rows.max(axis=-1, keepdims=True)
        rows += weight * (peak - rows)
    return camera
