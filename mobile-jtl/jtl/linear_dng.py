"""Decode a DNG LinearRaw raster into ToLeica's linear sRGB working space."""

import math
import tempfile

import cv2
import numpy as np
import tifffile

import sensor


BRADFORD = np.array([[.8951, .2664, -.1614], [-.7502, 1.7135, .0367], [.0389, -.0685, 1.0296]])
D50 = np.array([.3457 / .3585, 1., (1 - .3457 - .3585) / .3585])
D65 = sensor.SRGB_XYZ.sum(axis=1)
XYZ_SRGB = np.linalg.inv(sensor.SRGB_XYZ)
ILLUMINANTS = {1: 5500, 2: 4200, 3: 2856, 4: 5500, 9: 5500, 10: 6500, 11: 7500,
               12: 6400, 13: 5000, 14: 4150, 15: 3450, 17: 2856, 18: 4874,
               19: 6774, 20: 5503, 21: 6504, 22: 7504, 23: 5003, 24: 3200}
# Robertson isotherms (Wyszecki and Stiles, Color Science, 2nd ed., p. 228).
ISOTHERMS = np.array([
    (0,.18006,.26352,-.24341), (10,.18066,.26589,-.25479), (20,.18133,.26846,-.26876),
    (30,.18208,.27119,-.28539), (40,.18293,.27407,-.30470), (50,.18388,.27709,-.32675),
    (60,.18494,.28021,-.35156), (70,.18611,.28342,-.37915), (80,.18740,.28668,-.40955),
    (90,.18880,.28997,-.44278), (100,.19032,.29326,-.47888), (125,.19462,.30141,-.58204),
    (150,.19962,.30921,-.70471), (175,.20525,.31647,-.84901), (200,.21142,.32312,-1.0182),
    (225,.21807,.32909,-1.2168), (250,.22511,.33439,-1.4512), (275,.23247,.33904,-1.7298),
    (300,.24010,.34308,-2.0637), (325,.24702,.34655,-2.4681), (350,.25591,.34951,-2.9641),
    (375,.26400,.35200,-3.5814), (400,.27218,.35407,-4.3633), (425,.28039,.35577,-5.3762),
    (450,.28863,.35714,-6.7262), (475,.29685,.35823,-8.5955), (500,.30505,.35907,-11.324),
    (525,.31320,.35968,-15.628), (550,.32129,.36011,-23.325),
    (575,.32931,.36038,-40.770), (600,.33724,.36051,-116.45),
])


def raw_page(doc):
    pending = list(doc.pages)
    if not pending or 50706 not in pending[0].tags:
        return None
    while pending:
        page = pending.pop(0)
        if page.photometric == 34892 and page.samplesperpixel == 3 and not page.subfiletype & 1:
            return page
        if page.pages is not None:
            pending.extend(page.pages)
    return None


def is_linear(path):
    try:
        with tifffile.TiffFile(path) as doc:
            return raw_page(doc) is not None
    except tifffile.TiffFileError:
        return False


def values(tags, code, default=None):
    tag = tags.get(code)
    if tag is None:
        return None if default is None else np.atleast_1d(default)
    items = np.asarray(tag.value, dtype=np.float64).ravel()
    if int(tag.dtype) in (5, 10):
        if np.any(items[1::2] == 0):
            raise ValueError(f'Linear DNG: invalid rational value in tag {code}')
        items = items[::2] / items[1::2]
    if not np.isfinite(items).all():
        raise ValueError(f'Linear DNG: invalid value in tag {code}')
    return items


def adapt(source, destination):
    cone = BRADFORD @ source
    if np.any(cone <= 0):
        raise ValueError('Linear DNG: invalid white point')
    return np.linalg.solve(BRADFORD, ((BRADFORD @ destination) / cone)[:, None] * BRADFORD)


def temperature(xyz):
    denominator = xyz @ [1., 15., 3.]
    u, v = (xyz[:2] * [4., 6.]) / denominator
    mired, tu, tv, slope = ISOTHERMS.T
    distances = ((v - tv) - slope * (u - tu)) / np.hypot(1, slope)
    for index in range(1, len(distances)):
        if distances[index] <= 0 or index == len(distances) - 1:
            first, second = distances[index - 1:index + 1]
            weight = np.clip(first / (first - second), 0, 1) if first != second else 0
            return (1 - weight) * mired[index - 1] + weight * mired[index]


def working_matrix(tags):
    def matrix(code):
        data = values(tags, code)
        return None if data is None else data.reshape(3, 3)

    analog = np.diag(np.broadcast_to(values(tags, 50727, [1, 1, 1]), (3,)))
    calibrate = getattr(tags.get(50931), 'value', '') == getattr(tags.get(50932), 'value', '')
    profiles = []
    for color, calibration, forward, illuminant in ((50721, 50723, 50964, 50778), (50722, 50724, 50965, 50779)):
        cm = matrix(color)
        if cm is not None:
            cc = matrix(calibration) if calibrate else None
            profiles.append((cm, np.eye(3) if cc is None else cc, matrix(forward),
                             ILLUMINANTS.get(int(values(tags, illuminant, 0)[0]))))
    if not profiles:
        raise ValueError('Linear DNG: missing camera color matrix')
    cm, cc, fm, t1 = profiles[0]
    neutral = values(tags, 50728)
    xy = values(tags, 50729)
    white = None if xy is None else np.array([xy[0], xy[1], 1 - xy.sum()]) / xy[1]
    if neutral is None and white is None:
        raise ValueError('Linear DNG: missing as-shot white balance')
    try:
        if len(profiles) == 2:
            cm2, cc2, fm2, t2 = profiles[1]
            if t1 and t2 and t1 != t2:
                m1, m2 = 1e6 / t1, 1e6 / t2
                mired = temperature(white) if white is not None else (m1 + m2) / 2
                for _ in range(40):
                    weight = float(np.clip((mired - m2) / (m1 - m2), 0, 1))
                    mixed_cm = weight * cm + (1 - weight) * cm2
                    mixed_cc = weight * cc + (1 - weight) * cc2
                    if neutral is None:
                        break
                    updated = temperature(np.linalg.solve(analog @ mixed_cc @ mixed_cm, neutral))
                    if abs(updated - mired) < 0.001:
                        break
                    mired = (mired + updated) / 2
                cm, cc = mixed_cm, mixed_cc
                fm = weight * fm + (1 - weight) * fm2 if fm is not None and fm2 is not None else None
        individual = analog @ cc
        camera_xyz = np.linalg.inv(individual @ cm)
        if neutral is None:
            neutral = individual @ cm @ white
        if neutral.shape != (3,) or np.any(neutral <= 0):
            raise ValueError('Linear DNG: invalid as-shot white balance')
        # Keep the green-channel scale, as in sensor.read and the N7 preview.
        if fm is None:
            white = camera_xyz @ neutral
            transform = adapt(white / white[1], D65) @ camera_xyz * (neutral[1] / white[1])
        else:
            reference = np.linalg.inv(individual)
            fm = fm * (D50 / fm.sum(axis=1))[:, None]
            transform = adapt(D50, D65) @ fm @ ((neutral[1] / (reference @ neutral))[:, None] * reference)
        baseline = float(values(tags, 50730, 0)[0])
        result = (XYZ_SRGB @ transform * 2.0**baseline).astype('f')
        if not np.isfinite(result).all():
            raise ValueError('Linear DNG: invalid color or exposure calibration')
        return result
    except (np.linalg.LinAlgError, OverflowError) as error:
        raise ValueError('Linear DNG: invalid color or exposure calibration') from error


def geometry(page):
    active = values(page.tags, 50829, [0, 0, page.imagelength, page.imagewidth]).astype(int)
    top, left, bottom, right = active
    if not (0 <= top < bottom <= page.imagelength and 0 <= left < right <= page.imagewidth):
        raise ValueError('Linear DNG: invalid active area')
    origin = values(page.tags, 50719, [0, 0])
    size = values(page.tags, 50720, [right - left, bottom - top])
    x, y = np.rint(origin).astype(int)
    width, height = np.rint(size).astype(int)
    if not (0 <= x < x + width <= right - left and 0 <= y < y + height <= bottom - top):
        raise ValueError('Linear DNG: invalid default crop')
    return active, (top + y, left + x, height, width)


def normalization(page, active):
    top, left, bottom, right = active
    repeat = values(page.tags, 50713, [1, 1]).astype(int)
    black = values(page.tags, 50714, [0])
    if min(repeat) < 1 or max(repeat) > max(page.shape[:2]):
        raise ValueError('Linear DNG: invalid black level repeat dimensions')
    if black.size in (1, 3):
        black = np.broadcast_to(black, (*repeat, 3))
    else:
        black = black.reshape(*repeat, 3)
    delta_x = values(page.tags, 50715, np.zeros(right - left))
    delta_y = values(page.tags, 50716, np.zeros(bottom - top))
    if len(delta_x) != right - left or len(delta_y) != bottom - top:
        raise ValueError('Linear DNG: invalid black level offsets')
    max_x = [delta_x[x::repeat[1]].max() for x in range(min(repeat[1], right - left))]
    max_y = [delta_y[y::repeat[0]].max() for y in range(min(repeat[0], bottom - top))]
    peak = (black[:len(max_y), :len(max_x)] + np.asarray(max_x)[None, :, None]
            + np.asarray(max_y)[:, None, None]).max(axis=(0, 1))
    span = values(page.tags, 50717, (1 << page.bitspersample) - 1) - peak
    if span.shape != (3,) or np.any(span <= 0):
        raise ValueError('Linear DNG: invalid black or white level')
    table = values(page.tags, 50712)
    return black.astype('f'), delta_x.astype('f'), delta_y.astype('f'), (1 / span).astype('f'), table


def packed_rows(path, page, top, height):
    width = page.imagewidth
    bits = page.bitspersample
    stride = (width * 3 * bits + 7) // 8
    if not 8 < bits < 16 or page.fillorder != 1:
        raise ValueError('Linear DNG: unsupported packed sample format')
    shifts = np.arange(width * 3, dtype=np.int32) * bits
    starts, shifts = shifts // 8, 24 - bits - shifts % 8
    end = top + height
    with path.open('rb') as stream:
        for index, (offset, length) in enumerate(zip(page.dataoffsets, page.databytecounts)):
            first = index * page.rowsperstrip
            last = min(first + page.rowsperstrip, page.imagelength)
            start, stop = max(top, first), min(end, last)
            if stop <= start:
                continue
            if length != (last - first) * stride:
                raise ValueError('Linear DNG: invalid packed strip length')
            stream.seek(offset + (start - first) * stride)
            for y in range(start, stop, 64):
                count = min(64, stop - y)
                data = stream.read(count * stride)
                if len(data) != count * stride:
                    raise ValueError('Linear DNG: incomplete packed strip')
                rows = np.pad(np.frombuffer(data, np.uint8).reshape(count, stride), ((0, 0), (0, 2)))
                words = rows[:, starts].astype('uint32') << 16
                words |= rows[:, starts + 1].astype('uint32') << 8
                words |= rows[:, starts + 2]
                words >>= shifts.astype('uint32')
                words &= (1 << bits) - 1
                yield y, words.astype(np.uint16).reshape(count, width, 3)


def raster_rows(path, page, top, height):
    if page.is_memmappable:
        # SubIFD indexes are relative to their parent. Use the selected IFD's byte offset.
        dtype = page.dtype.newbyteorder(page.parent.byteorder)
        image = np.memmap(path, mode='r', dtype=dtype, offset=page.dataoffsets[0], shape=page.shape)
        try:
            for y in range(top, top + height, 64):
                yield y, image[y:min(top + height, y + 64)]
        finally:
            del image
        return
    if page.compression == 1 and page.bitspersample not in (8, 16) and not page.is_tiled:
        yield from packed_rows(path, page, top, height)
        return
    # Use the TIFF codecs for non-contiguous strips and tiles. A tile row is the largest
    # intermediate raster. Sort by IFD index, since file offset order can differ.
    slab = None
    row = 0
    try:
        for segment, (_, _, y, x, _), _ in page.segments(maxworkers=1, sort=False):
            if segment is None:
                raise ValueError('Linear DNG: missing strip or tile')
            if slab is not None and row != y:
                yield row, slab
                slab = None
            if slab is None:
                row = y
                slab = np.empty((min(len(segment[0]), page.imagelength - y), page.imagewidth, 3), segment.dtype)
            columns = min(segment.shape[2], page.imagewidth - x)
            slab[:, x:x+columns] = segment[0, :len(slab), :columns]
        if slab is not None:
            yield row, slab
    except (KeyError, NotImplementedError) as error:
        raise ValueError(f'Linear DNG: unsupported compression ({page.compression.name})') from error


def oriented(image, orientation):
    if orientation in (5, 6, 7, 8):
        image = image.swapaxes(0, 1)
    if orientation in (3, 4, 7, 8):
        image = image[::-1]
    if orientation in (2, 3, 6, 7):
        image = image[:, ::-1]
    return image


def read(path, edge, cancelled, progress=None):
    try:
        doc = tifffile.TiffFile(path)
    except tifffile.TiffFileError:
        return None
    with doc:
        page = raw_page(doc)
        if page is None:
            return None
        if page.planarconfig != 1 or page.dtype is None or page.dtype.kind != 'u' or not 8 <= page.bitspersample <= 16:
            raise ValueError('Linear DNG: unsupported RGB sample layout')
        tags = {**{t.code: t for t in doc.pages[0].tags.values()}, **{t.code: t for t in page.tags.values()}}
        orientation = int(values(tags, 274, 1)[0])
        matrix = working_matrix(tags)
        active, (top, left, height, width) = geometry(page)
        black, dx, dy, gain, table = normalization(page, active)
        scale = min(1., edge / max(width, height)) if edge else 1.
        tw, th = max(1, round(width * scale)), max(1, round(height * scale))
        shape = (th, tw, 3)
        if math.prod(shape) * 4 > 48 * 1024**2:
            with tempfile.TemporaryFile() as store:
                output = np.memmap(store, dtype='f', mode='w+', shape=shape)
        else:
            output = np.zeros(shape, dtype='f')

        x = np.arange(left, left + width) - active[1]
        black_x = black[:, x % black.shape[1]] + dx[x][None, :, None]
        row_out = 0
        row_end = height / th
        filled = 0
        for y, raster in raster_rows(path, page, top, height):
            if cancelled():
                raise InterruptedError('已取消')
            start, end = max(y, top), min(y + len(raster), top + height)
            if start >= end:
                continue
            if start - top != filled:
                raise ValueError('Linear DNG: incomplete raster')
            for y0 in range(start, end, 64):
                y1 = min(y0 + 64, end)
                rows = raster[y0-y:y1-y, left:left+width]
                if table is not None:
                    rows = table[np.minimum(rows, len(table) - 1)]
                position = np.arange(y0, y1) - active[0]
                rgb = rows.astype('f')
                rgb -= black_x[position % black.shape[0]]
                rgb -= dy[position, None, None]
                rgb *= gain
                np.clip(rgb, 0, 1, out=rgb)
                sensor.to_working(rgb, matrix, None, cancelled, inplace=True)
                if scale == 1.:
                    output[y0-top:y1-top] = rgb
                else:
                    # Integrate strips on one global area-resampling grid. Partial rows carry
                    # their weight across strip boundaries, including an odd crop origin.
                    slab = cv2.resize(rgb, (tw, len(rgb)), interpolation=cv2.INTER_AREA)
                    for offset, row in enumerate(slab, y0 - top):
                        if row_end <= offset + 1:
                            output[row_out] += (row_end - offset) * row
                            row_out += 1
                            old_end, row_end = row_end, (row_out + 1) * height / th
                            if row_out < th:
                                output[row_out] += (offset + 1 - old_end) * row
                        else:
                            output[row_out] += row
                filled = y1 - top
            if progress:
                progress(filled, height)
        if filled != height:
            raise ValueError('Linear DNG: incomplete raster')
        if scale != 1.:
            output *= th / height
        return oriented(output, orientation), max(width, height)
