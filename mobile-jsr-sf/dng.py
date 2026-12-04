"""JSR Classic DNG packaging with full-size Android AMaZE previews."""

import ctypes as ct
from io import BytesIO
import json
import os
from pathlib import Path
import struct
from time import monotonic, sleep

import numpy as np
import tifffile
from PIL import Image

import classic_dng_profile as profile
from raw_core import Reader


def encode_jpeg(srgb):
    library = os.environ.get('JTL_LIB')
    native = Path(library)/'libJCamJsrJpeg.so' if library else None
    if native and native.is_file():
        encoder = ct.CDLL(str(native))
        encoder.jsr_jpeg_rgb.argtypes = (ct.c_void_p, ct.c_int, ct.c_int,
                                        ct.POINTER(ct.c_void_p), ct.POINTER(ct.c_size_t))
        encoder.jsr_jpeg_rgb.restype = ct.c_int
        encoder.jsr_jpeg_free.argtypes = (ct.c_void_p,)
        encoder.jsr_jpeg_free.restype = None
        width, height = srgb.shape[1], srgb.shape[0]
        jpeg = ct.c_void_p()
        size = ct.c_size_t()
        try:
            if encoder.jsr_jpeg_rgb(srgb.ctypes.data, width, height, ct.byref(jpeg), ct.byref(size)) or not jpeg:
                raise RuntimeError('TurboJPEG preview encoding failed')
            return ct.string_at(jpeg, size.value)
        finally:
            if jpeg:
                encoder.jsr_jpeg_free(jpeg)
    output = BytesIO()
    Image.fromarray(srgb).save(output, format='JPEG', quality=95, subsampling=0)
    return output.getvalue()


def configure(path, ref):
    embedded = profile.read_embedded_dng_profile(path)
    if not embedded or not embedded['native_bayer_compatible']:
        raise ValueError('Missing embedded CFA profile')
    tags = embedded['exact_tags']
    if not {50721, 50728} <= tags.keys():
        raise ValueError('Missing embedded DNG colour matrix or neutral')
    identity = embedded['identity']
    profile.EXIF_CAMERA_MAKE = identity.get('make')
    profile.EXIF_CAMERA_MODEL = identity.get('model')
    profile.EXIF_UNIQUE_CAMERA_MODEL = identity.get('unique_camera_model') or profile.EXIF_CAMERA_MODEL
    profile.COLOR_PROFILE_NAME = profile.EXIF_UNIQUE_CAMERA_MODEL or 'JSR Classic Bayer'
    def rational(code):
        values = np.asarray(tags[code][3], np.float64).reshape(-1, 2)
        return values[:, 0] / values[:, 1]
    profile.CM1 = rational(50721).reshape(3, 3)
    profile.ASN = rational(50728)
    profile.DNG_PROFILE_EXTRATAGS = list(tags.values())
    gain = 1. / (ref.peak * .999) if ref.peak > 0 else 1.
    ramp = np.arange(65536, dtype=np.float64)
    white = max(ref.white)
    lut = np.stack([np.rint(np.clip((ramp-b)/(white-b)*gain, 0., 1.)*65535).astype('u2') for b in ref.black])
    return lut, gain


def preview_jpeg(codes, shape, orientation):
    h, w = shape
    srgb = np.memmap(codes, mode='r', dtype='u1', shape=(h, w, 3))
    jpeg = encode_jpeg(srgb)
    exif = b'Exif\0\0II' + struct.pack('<HIHHHIH', 42, 8, 1, 274, 3, 1, orientation) + bytes(6)
    return jpeg[:2]+b'\xff\xe1'+struct.pack('>H', len(exif)+2)+exif+jpeg[2:]


def write_container(dest, pixels, shape, jpeg, lut, gain, ref, spec):
    h, w = shape
    mosaic = np.memmap(pixels, mode='r', dtype='<u2', shape=shape)
    def quantize(rows):
        packed = np.empty_like(rows)
        for i, mapping in enumerate(lut):
            ry, rx = divmod(i, 2)
            packed[ry::2, rx::2] = mapping[rows[ry::2, rx::2]]
        return packed

    tags = [t for t in profile.dng_ifd0_tags() if t[0] not in (274, 50730)]
    tags.extend([(274, 3, 1, ref.orientation, True), (50970, 4, 1, 2, True),
                 (50730, 10, 1, profile.to_srational([profile.baseline_exposure(gain)]), True)])
    iso = int(spec['iso'])
    if 0 < iso < 65536:
        tags.append((34855, 3, 1, iso, True))
    for code, value in ((33434, spec.get('exposureNs', 0)/1e9), (33437, spec.get('aperture', 0))):
        if value > 0:
            tags.append((code, 5, 1, profile.to_rational([value]), True))
    phase = tuple('RGB'.index(color) for color in ref.cfa)
    raw_tags = [(33421, 3, 2, (2, 2), True), (33422, 1, 4, phase, True),
                (50710, 1, 3, (0, 1, 2), True), (50711, 3, 1, 1, True),
                (50714, 3, 1, 0, True), (50717, 4, 1, 65535, True)]
    # tifffile 2025.5.10 looks up a compressor even for a pre-encoded JPEG strip.
    compressors = tifffile.TIFF.COMPRESSORS
    try:
        compressors[7]
    except KeyError:
        compressors._codecs[7] = encode_jpeg
    # Classic supports uncompressed CFA strips as its lossless fallback.
    with tifffile.TiffWriter(dest, byteorder='<') as f:
        f.write(data=iter([jpeg]), shape=(h,w,3), dtype='uint8', photometric='ycbcr', compression=7,
                rowsperstrip=h, subsampling=(1,1), subfiletype=1, subifds=1, software='JSR V19.2.1',
                metadata=None, extratags=tags)
        f.write(data=(quantize(mosaic[y:y+128]) for y in range(0, h, 128)), shape=shape, dtype='uint16',
                bitspersample=16, rowsperstrip=128, photometric=32803, subfiletype=0, metadata=None, extratags=raw_tags)
    with tifffile.TiffFile(dest) as f:
        main = f.pages[0]
        raw = main.pages[0]
        if main.shape != (h,w,3) or not main.is_reduced or main.compression != 7 or main.databytecounts != (len(jpeg),):
            raise ValueError('Invalid JSR JPEG preview IFD')
        if raw.shape != shape or raw.photometric != 32803 or tuple(raw.tags[33422].value) != phase:
            raise ValueError('Invalid JSR CFA SubIFD')
    with Reader(dest) as f:
        data = f.raw_image_visible
        if data is None or data.shape != shape:
            raise ValueError('Merged DNG does not decode as native Bayer')
        decoded_cfa = tuple(chr(f.color_desc[int(i)]) for i in f.raw_pattern.flat)
        if decoded_cfa != ref.cfa:
            raise ValueError('Merged DNG CFA does not match source CFA')
        for y in range(0, h, 128):
            if not np.array_equal(data[y:y+128], quantize(mosaic[y:y+128])):
                raise ValueError(f'Merged DNG Bayer mismatch near row {y}')


def prepare_export(job, source, shape, ref):
    lut, gain = configure(source, ref)
    wb = np.asarray(profile.ASN, np.float32)
    wb = wb[1]/wb
    wb_max = float(wb.max())
    phase = ['RGB'.index(color) for color in ref.cfa]
    linear = lut.astype('f')*(wb[phase, None]/(65535*wb_max))
    linear.astype('<f4').tofile(job/'preview-lut.f32')
    request = job/'preview-request.json'
    pending = request.with_suffix('.tmp')
    matrix = profile.thumbnail_matrix(profile)*(wb_max/wb)[None, :]
    pending.write_text(json.dumps(dict(width=shape[1], height=shape[0], matrix=matrix.ravel().tolist(),
                                       unit=wb_max/65535, redPhase=ref.cfa.index('R'))), encoding='utf8')
    pending.replace(request)
    return lut, gain


def export(job, shape, ref, spec, lut, gain):
    started = monotonic()
    for variant in ('merged','artifact') if spec.get('advancedArtifact') else ('merged',):
        codes = job/(variant+'.rgb')
        while not codes.exists():
            if monotonic()-started > 150:
                raise RuntimeError('AMaZE preview timed out')
            sleep(.035)
        if codes.stat().st_size != shape[0]*shape[1]*3:
            raise ValueError('Incomplete AMaZE preview')
        mark = monotonic()
        jpeg = preview_jpeg(codes, shape, ref.orientation)
        encoded = monotonic()
        codes.unlink()
        write_container(job/(variant+'.dng'), job/(variant+'.u16'), shape, jpeg, lut, gain, ref, spec)
        (job/(variant+'.u16')).unlink()
        print(f'JSR_STAGE jpeg_{variant}={encoded-mark:.3f} dng_{variant}={monotonic()-encoded:.3f}', flush=True)
