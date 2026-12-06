"""Package an N7 camera-linear raster as a lossless JPEG DNG."""

from fractions import Fraction
import json
from math import log2
from pathlib import Path
import shutil
import struct
import sys
import tempfile

from PIL import Image, JpegImagePlugin
import tifffile

import classic_dng_profile as profile
from lossless_jpeg import encode_rgb16


def field(kind, *values):
    if kind == 2:
        data = values[0].rstrip("\0").encode("ascii", "replace") + b"\0"
        return kind, len(data), data
    fmt = {1: "B", 3: "H", 4: "I", 5: "I", 7: "B", 10: "i"}[kind]
    if len(values) == 1 and isinstance(values[0], (tuple, list, bytes)):
        values = tuple(values[0])
    count = len(values) // (2 if kind in (5, 10) else 1)
    return kind, count, struct.pack("<" + fmt * len(values), *values)


def ifd(tags, start, private_offset=None):
    entries = bytearray(struct.pack("<H", len(tags)))
    extra = bytearray()
    base = start + 6 + 12 * len(tags)
    for code, (kind, count, data) in sorted(tags.items()):
        entries.extend(struct.pack("<HHI", code, kind, count))
        if code == 50740 and private_offset is not None:
            entries.extend(struct.pack("<I", private_offset))
        elif len(data) <= 4:
            entries.extend(data.ljust(4, b"\0"))
        else:
            entries.extend(struct.pack("<I", base + len(extra)))
            extra.extend(data)
            if len(data) % 2:
                extra.append(0)
    return entries + bytes(4) + extra


# Preserve capture settings and timestamps, without copying raster-dependent opcodes.
EXIF_FIELDS = {
    33434: ("ExposureTime", 5),
    33437: ("FNumber", 5),
    34855: ("ISOSpeedRatings", 3),
    36867: ("DateTimeOriginal", 2),
    36868: ("DateTimeDigitized", 2),
    36881: ("OffsetTimeOriginal", 2),
    37386: ("FocalLength", 5),
    37521: ("SubsecTimeOriginal", 2),
    41989: ("FocalLengthIn35mmFilm", 3),
    42036: ("LensModel", 2),
}


def reference_metadata(reference, spec):
    color = profile.read_embedded_dng_profile(reference)
    if not color or not color["native_bayer_compatible"] or not {50721, 50728} <= color["exact_tags"].keys():
        raise ValueError("Missing reference RAW camera matrix or as-shot white balance")
    identity = {code: field(2, value) for code, key in
                ((271, "make"), (272, "model"), (50708, "unique_camera_model"))
                if (value := color["identity"].get(key))}
    if 50708 not in identity:
        identity[50708] = field(2, color["identity"].get("model") or "JCam N7 camera")
    with tifffile.TiffFile(reference) as f:
        main = f.pages[0].tags
        exif_tag = main.get(34665)
        exif = exif_tag.value if exif_tag is not None else {}
        exif_fields = {}
        for code, (name, kind) in EXIF_FIELDS.items():
            value = exif.get(name)
            if value is None and code in main:
                value = main[code].value
            if value is not None:
                exif_fields[code] = field(kind, value)
        if 306 in main:
            identity[306] = field(2, main[306].value)
        if 50730 in main:
            num, den = main[50730].value
            baseline = num / den if den else 0
        else:
            baseline = 0
    if spec.get("exposureNs", 0) > 0:
        exposure = Fraction(spec["exposureNs"], 10**9)
        exif_fields[33434] = field(5, exposure.numerator, exposure.denominator)
    if 0 < spec.get("iso", 0):
        iso = spec["iso"]
        exif_fields[34855] = field(3, min(iso, 65535))
        if iso >= 65535:
            exif_fields[34867] = field(4, iso)
    if spec.get("aperture", 0) > 0:
        aperture = Fraction(spec["aperture"]).limit_denominator(10_000)
        exif_fields[33437] = field(5, aperture.numerator, aperture.denominator)
    for code, kind, _, value, _ in color["exact_tags"].values():
        identity[code] = field(kind, value)
    return identity, exif_fields, baseline


def image_fields(width, height, bits, photometric, compression, rows, offsets, lengths):
    return {
        256: field(4, width), 257: field(4, height), 258: field(3, bits, bits, bits),
        259: field(3, compression), 262: field(3, photometric), 273: field(4, offsets),
        277: field(3, 3), 278: field(4, rows), 279: field(4, lengths), 284: field(3, 1),
    }


def lens_metadata(job):
    calibration = job / "n7-render.bin"
    if not calibration.is_file():
        return b""
    # Preserve the exact four meshes used by the native preview. Ordinary DNG
    # GainMap opcodes can clip after multiplying and run before highlight recovery.
    opcodes = calibration.read_bytes()[12:]
    if not opcodes:
        return b""
    cfa = json.loads((job / "n7-classic.json").read_text(encoding="utf-8"))["cfa"]
    if sorted(cfa) != [0, 1, 1, 2] or struct.unpack_from(">I", opcodes)[0] != 4:
        raise ValueError("Invalid N7 lens calibration")
    return b"JCam\0N7Lens\x01" + bytes(cfa) + opcodes


def finish(dest, reference, preview, spec, lens_data=b""):
    w, h = spec["width"], spec["height"]
    start, black, scale, white = (spec[key] for key in ("offset", "black", "scale", "white"))
    eo_raw = start + w * h * 6
    jpeg_size = preview.stat().st_size
    if dest.stat().st_size != eo_raw:
        raise ValueError("Invalid N7 raster size")
    with Image.open(preview) as jpeg:
        pw, ph = jpeg.size
        subsampling = JpegImagePlugin.get_sampling(jpeg)
        if jpeg.format != "JPEG" or jpeg.mode != "RGB" or not 0 <= subsampling <= 2:
            raise ValueError("Invalid N7 embedded preview")
    orientation = spec["orientation"]
    if not 1 <= orientation <= 8 or abs(pw / ph - w / h) > 2 / min(pw, ph):
        raise ValueError("N7 preview must be stored in sensor orientation")
    identity, exif_fields, baseline = reference_metadata(reference, spec)
    if spec.get("darktableAuto"):
        baseline = 0.0
    baseline += log2((white - black) / scale * spec.get("renderExposureScale", 1.0))
    with tempfile.TemporaryDirectory(dir=dest.parent) as tmp:
        packed = Path(tmp) / dest.name
        with packed.open("wb") as output, dest.open("rb") as source, preview.open("rb") as jpeg:
            output.seek(start)
            source.seek(start)
            rows = 64
            offsets, lengths = [], []
            for y in range(0, h, rows):
                count = min(rows, h - y)
                strip = encode_rgb16(source.read(count * w * 6), w, count)
                offsets.append(output.tell())
                lengths.append(output.write(strip))
            preview_start = output.tell()
            private_offset = preview_start + jpeg_size
            if private_offset + (private_offset % 2) + len(lens_data) >= 2**32:
                raise ValueError("N7 compressed raster exceeds classic TIFF size")
            shutil.copyfileobj(jpeg, output, 1 << 20)
            if lens_data:
                output.write(bytes(private_offset % 2))
                private_offset = output.tell()
                output.write(lens_data)
            output.seek(0)
            write_header(output, w, h, pw, ph, start, black, white, orientation, identity, exif_fields,
                         baseline, subsampling, preview_start, jpeg_size, rows, offsets, lengths,
                         lens_data, private_offset)
        with tifffile.TiffFile(packed) as saved:
            main = saved.pages[0]
            raw = main.pages[0]
            if (main.shape != (ph, pw, 3) or main.databytecounts != (jpeg_size,) or main.compression != 7
                    or raw.shape != (h, w, 3) or raw.bitspersample != 16 or raw.photometric != 34892
                    or raw.compression != 7 or raw.dataoffsets != tuple(offsets)
                    or raw.databytecounts != tuple(lengths) or raw.tags[50717].value != (white,) * 3
                    or raw.tags[50714].value != (black, 1) * 3
                    or (lens_data and main.tags[50740].value != lens_data)):
                raise ValueError("N7 DNG header verification failed")
        packed.replace(dest)
    print(f"N7_DNG {w}x{h} linear RGB16 lossless JPEG, {len(offsets)} strips, "
          f"{dest.stat().st_size} bytes, lens metadata {len(lens_data)} bytes", flush=True)


def write_header(output, w, h, pw, ph, start, black, white, orientation, identity, exif_fields,
                 baseline, subsampling, preview_start, jpeg_size, rows, offsets, lengths, lens_data, private_offset):
    main = image_fields(pw, ph, 8, 6, 7, ph, (preview_start,), (jpeg_size,))
    main.update(identity)
    main.update({
        254: field(4, 1), 274: field(3, orientation), 305: field(2, "JCam N7 V5"),
        330: field(4, 0), 34665: field(4, 0),
        530: field(3, ((1, 1), (2, 1), (2, 2))[subsampling]), 531: field(3, 1),
        50706: field(1, 1, 4, 0, 0), 50707: field(1, 1, 1, 0, 0),
        50730: field(10, round(baseline * 1_000_000), 1_000_000),
        50970: field(4, 2),
    })
    raw = image_fields(w, h, 16, 34892, 7, rows, offsets, lengths)
    raw.update({
        254: field(4, 0), 50713: field(3, 1, 1),
        50714: field(5, black, 1, black, 1, black, 1),
        50717: field(4, white, white, white), 50718: field(5, 1, 1, 1, 1),
        50719: field(4, 0, 0), 50720: field(4, w, h), 50829: field(4, 0, 0, h, w),
    })
    if lens_data:
        main[50740] = (1, len(lens_data), lens_data)
    raw_start = 8 + len(ifd(main, 8, private_offset))
    raw_ifd = ifd(raw, raw_start)
    exif_start = raw_start + len(raw_ifd)
    main[330] = field(4, raw_start)
    main[34665] = field(4, exif_start)
    exif_fields[36864] = field(7, b"0232")
    header = b"II*\0\x08\0\0\0" + ifd(main, 8, private_offset) + raw_ifd + ifd(exif_fields, exif_start)
    if len(header) > start:
        raise ValueError("N7 DNG directories exceed reserved header")
    output.write(header)


if __name__ == "__main__":
    job = Path(sys.argv[1])
    spec = json.loads((job / "n7-dng.json").read_text(encoding="utf-8"))
    finish(job / "result.dng", job / "0.dng", job / "dng-preview.jpg", spec, lens_metadata(job))
