"""Lossless JPEG strips in JCam N7's 16-bit linear RGB DNGs."""

import ctypes
from functools import lru_cache
import os
from pathlib import Path

import numpy as np


@lru_cache(maxsize=1)
def _library():
    lib = ctypes.CDLL(str(Path(os.environ["JTL_LIB"]) / "libJCamJsrJpeg.so"))
    lib.jsr_ljpeg_encode_rgb16.argtypes = (
        ctypes.c_char_p, ctypes.c_int, ctypes.c_int,
        ctypes.POINTER(ctypes.c_void_p), ctypes.POINTER(ctypes.c_size_t),
    )
    lib.jsr_ljpeg_encode_rgb16.restype = ctypes.c_int
    lib.jsr_ljpeg_decode_rgb16.argtypes = (
        ctypes.c_char_p, ctypes.c_size_t, ctypes.c_int, ctypes.c_int, ctypes.c_void_p,
    )
    lib.jsr_ljpeg_decode_rgb16.restype = ctypes.c_int
    lib.jsr_jpeg_free.argtypes = (ctypes.c_void_p,)
    lib.jsr_jpeg_free.restype = None
    return lib


def encode_rgb16(data, width, height):
    if len(data) != width * height * 6:
        raise ValueError("Incomplete N7 RGB16 strip")
    lib = _library()
    buffer = ctypes.c_void_p()
    size = ctypes.c_size_t()
    try:
        if lib.jsr_ljpeg_encode_rgb16(data, width, height, ctypes.byref(buffer), ctypes.byref(size)):
            raise ValueError("Could not encode N7 lossless JPEG strip")
        return ctypes.string_at(buffer, size.value)
    finally:
        lib.jsr_jpeg_free(buffer)


def decode_rgb16(data, width, height):
    rgb = np.empty((height, width, 3), dtype=np.uint16)
    if _library().jsr_ljpeg_decode_rgb16(data, len(data), width, height, rgb.ctypes.data):
        raise ValueError("Invalid N7 lossless JPEG strip")
    return rgb
