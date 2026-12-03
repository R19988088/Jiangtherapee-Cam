import math, os, tifffile
import numpy as np
DNG_SIGNATURE = "2026 姜尧耕 y-g-jiang.github.io"

_DNG_PROFILE_TAG_NAMES = {
    50721: "ColorMatrix1",
    50722: "ColorMatrix2",
    50723: "CameraCalibration1",
    50724: "CameraCalibration2",
    50725: "ReductionMatrix1",
    50726: "ReductionMatrix2",
    50727: "AnalogBalance",
    50728: "AsShotNeutral",
    50778: "CalibrationIlluminant1",
    50779: "CalibrationIlluminant2",
    50931: "CameraCalibrationSignature",
    50932: "ProfileCalibrationSignature",
    50964: "ForwardMatrix1",
    50965: "ForwardMatrix2",
}

_DNG_MATRIX_TAGS = {50721, 50722, 50723, 50724, 50725, 50726, 50964, 50965}

def _dng_tag_numbers(tag):
    if tag is None:
        return ()

    value = tag.value
    if isinstance(value, np.ndarray):
        flat = value.reshape(-1).tolist()
    elif isinstance(value, (bytes, bytearray)):
        flat = list(value)
    elif isinstance(value, (tuple, list)):
        flat = list(value)
    else:
        flat = [value]
    if int(tag.dtype) in (5, 10):
        if len(flat) == int(tag.count) and all(
                hasattr(item, "numerator") and hasattr(item, "denominator") for item in flat):
            pairs = [(item.numerator, item.denominator) for item in flat]
        elif len(flat) == 2 * int(tag.count):
            pairs = list(zip(flat[0::2], flat[1::2]))
        else:
            raise ValueError(f"unexpected rational encoding for DNG tag {tag.code}: {value!r}")
        output = []
        for numerator, denominator in pairs:
            denominator = float(denominator)
            if denominator == 0.0:
                raise ValueError(f"zero denominator in DNG tag {tag.code}")
            output.append(float(numerator) / denominator)
        return output
    return [float(item) for item in flat]

def _valid_dng_matrix(values):
    try:
        matrix = np.asarray(values, np.float64).reshape(3, 3)
    except (TypeError, ValueError):
        return False
    if not np.isfinite(matrix).all() or float(np.max(np.abs(matrix))) > 100.0:
        return False
    determinant = float(np.linalg.det(matrix))
    return abs(determinant) > 1.0e-10 and float(np.linalg.cond(matrix)) < 1.0e8

def _dng_copy_value(value):
    if isinstance(value, np.ndarray):
        return tuple(value.reshape(-1).tolist())
    if isinstance(value, list):
        return tuple(value)
    if isinstance(value, np.generic):
        return value.item()
    return value

def _dng_copy_extratag(tag):
    dtype = int(tag.dtype)
    count = 0 if dtype == 2 else int(tag.count)
    return (int(tag.code), dtype, count, _dng_copy_value(tag.value), True)

def _dng_scalar_int(tag):
    values = _dng_tag_numbers(tag)
    if len(values) != 1 or not np.isfinite(values[0]):
        raise ValueError(f"DNG tag {tag.code} is not a finite scalar")
    return int(values[0])

def _dng_page_candidates(tif):
    pages = list(tif.pages)
    for page in list(pages):
        subpages = getattr(page, "pages", None)
        if subpages is None:
            continue
        try:
            pages.extend(item for item in subpages if item is not None)
        except (TypeError, ValueError):
            pass
    return pages

def _native_bayer_dng_compatible(tif):


    for page in _dng_page_candidates(tif):
        tags = page.tags
        photometric = tags.get(262)
        samples = tags.get(277)
        repeat = tags.get(33421)
        pattern = tags.get(33422)
        plane_colors = tags.get(50710)
        layout = tags.get(50711)
        try:
            if photometric is None or int(photometric.value) != 32803:
                continue
            if samples is None or int(samples.value) != 1:
                continue
            repeat_values = tuple(int(value) for value in _dng_tag_numbers(repeat))
            pattern_values = tuple(int(value) for value in _dng_tag_numbers(pattern))
            plane_values = tuple(int(value) for value in _dng_tag_numbers(plane_colors)) if plane_colors is not None else (0,1,2)
            layout_value = _dng_scalar_int(layout) if layout is not None else 1
            if repeat_values != (2, 2) or len(pattern_values) != 4:
                continue
            if plane_values != (0, 1, 2) or layout_value != 1:
                continue
            if set(pattern_values) == {0, 1, 2} and pattern_values.count(1) == 2:
                return True
        except (TypeError, ValueError):
            continue
    return False

def read_embedded_dng_profile(path):


    try:
        tif = tifffile.TiffFile(path)
    except (OSError, ValueError, tifffile.TiffFileError):
        return None
    with tif:
        if not tif.pages:
            return None
        ifd0 = tif.pages[0]
        if 50706 not in ifd0.tags:
            return None
        identity = {}
        for code, key in ((271, "make"), (272, "model"), (50708, "unique_camera_model")):
            tag = ifd0.tags.get(code)
            if tag is not None:
                value = str(tag.value).rstrip("\0").strip()
                if value:
                    identity[key] = value

        exact_tags = {}
        decoded = {}
        invalid = []
        for code, name in _DNG_PROFILE_TAG_NAMES.items():
            tag = ifd0.tags.get(code)
            if tag is None:
                continue
            try:
                if code in _DNG_MATRIX_TAGS:
                    values = _dng_tag_numbers(tag)
                    if not _valid_dng_matrix(values):
                        raise ValueError("not an invertible finite 3x3 matrix")
                    decoded[code] = values
                elif code in (50727, 50728):
                    values = _dng_tag_numbers(tag)
                    if len(values) != 3 or not np.isfinite(values).all() or min(values) <= 0.0:
                        raise ValueError("expected three finite positive values")
                    decoded[code] = values
                elif code in (50778, 50779):
                    value = _dng_scalar_int(tag)
                    if value <= 0 or value > 65535:
                        raise ValueError("invalid illuminant code")
                    decoded[code] = value
                elif code in (50931, 50932):
                    decoded[code] = str(tag.value).rstrip("\0")
                exact_tags[code] = _dng_copy_extratag(tag)
            except (TypeError, ValueError) as exc:
                invalid.append(f"{name}: {exc}")

        valid_slots = {}
        valid_matrices = {}
        for slot, matrix_code, illuminant_code in ((1, 50721, 50778), (2, 50722, 50779)):
            valid_matrices[slot] = matrix_code in exact_tags
            valid_slots[slot] = matrix_code in exact_tags and illuminant_code in exact_tags
            if matrix_code in exact_tags and illuminant_code not in exact_tags:
                invalid.append(
                    f"{_DNG_PROFILE_TAG_NAMES[illuminant_code]}: missing for "
                    f"{_DNG_PROFILE_TAG_NAMES[matrix_code]}"
                )

        selected_codes = set()
        slot_auxiliary = {
            1: (50723, 50725, 50964),
            2: (50724, 50726, 50965),
        }
        for slot, matrix_code, illuminant_code in ((1, 50721, 50778), (2, 50722, 50779)):


            if valid_matrices[slot] and (slot == 1 or valid_slots[slot]):
                selected_codes.add(matrix_code)
                if illuminant_code in exact_tags:
                    selected_codes.add(illuminant_code)
                selected_codes.update(code for code in slot_auxiliary[slot] if code in exact_tags)
        selected_codes.update(code for code in (50727, 50728) if code in exact_tags)
        if any(code in selected_codes for code in (50723, 50724)):
            selected_codes.update(code for code in (50931, 50932) if code in exact_tags)

        return {
            "path": os.path.abspath(os.fspath(path)),
            "identity": identity,
            "native_bayer_compatible": _native_bayer_dng_compatible(tif),
            "exact_tags": {code: exact_tags[code] for code in sorted(selected_codes)},
            "decoded": {code: decoded[code] for code in selected_codes if code in decoded},
            "valid_matrices": valid_matrices,
            "valid_slots": valid_slots,
            "invalid": invalid,
        }

def _generated_srational_tag(code, values):
    values = [float(value) for value in values]
    return (code, 10, len(values), to_srational(values), True)

def _generated_rational_tag(code, values):
    values = [float(value) for value in values]
    return (code, 5, len(values), to_rational(values), True)

def to_rational(values, den=1000000):
    out = []
    for v in values:
        out.append(int(round(float(v) * den)))
        out.append(den)
    return tuple(out)

def to_srational(values, den=1000000):
    out = []
    for v in values:
        out.append(int(round(float(v) * den)))
        out.append(den)
    return tuple(out)

def dng_xmp_packet(sig):


    esc = (sig.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;"))
    xml = (
        '<?xpacket begin="﻿" id="W5M0MpCehiHzreSzNTczkc9d"?>'
        '<x:xmpmeta xmlns:x="adobe:ns:meta/" x:xmptk="SRHQ">'
        '<rdf:RDF xmlns:rdf="http://www.w3.org/1999/02/22-rdf-syntax-ns#">'
        '<rdf:Description rdf:about="" xmlns:dc="http://purl.org/dc/elements/1.1/">'
        f'<dc:rights><rdf:Alt><rdf:li xml:lang="x-default">{esc}</rdf:li></rdf:Alt></dc:rights>'
        f'<dc:creator><rdf:Seq><rdf:li>{esc}</rdf:li></rdf:Seq></dc:creator>'
        '</rdf:Description></rdf:RDF></x:xmpmeta>'
        '<?xpacket end="w"?>'
    )
    return xml.encode("utf-8")

def dng_ifd0_tags():


    model = COLOR_PROFILE_NAME


    exif_make = EXIF_CAMERA_MAKE or (model.split()[0] if model else "SRHQ")
    exif_model = EXIF_CAMERA_MODEL or model
    unique_model = EXIF_UNIQUE_CAMERA_MODEL or exif_model
    tags = [
        (271, 2, 0, exif_make, True),
        (272, 2, 0, exif_model, True),
        (315, 2, 0, DNG_SIGNATURE.encode("utf-8"), True),
        (33432, 2, 0, DNG_SIGNATURE.encode("utf-8"), True),
        (700, 1, 0, dng_xmp_packet(DNG_SIGNATURE), True),
        (274, 3, 1, 1, True),
        (50706, 1, 4, (1, 4, 0, 0), True),
        (50707, 1, 4, (1, 3, 0, 0), True),
        (50708, 2, 0, unique_model, True),

    ]
    if DNG_PROFILE_EXTRATAGS:
        tags.extend(DNG_PROFILE_EXTRATAGS)
    else:
        tags.extend([
            (50721, 10, 9, to_srational(COLOR_MATRIX1), True),
            (50728, 5, 3, to_rational(ASN), True),
            (50778, 3, 1, 21, True),
        ])
    return tags


def _profile_values(profile, code, default):
    for tag in profile.dng_ifd0_tags():
        if tag[0] == code:
            v = np.asarray(tag[3], np.float64)
            if tag[1] in (5, 10):
                pairs = v.reshape(-1, 2)
                v = pairs[:, 0] / pairs[:, 1]
            return v
    return np.asarray(default, np.float64)


def thumbnail_matrix(profile):


    cm = np.asarray(profile.CM1, np.float64).reshape(3, 3)
    cc = _profile_values(profile, 50723, np.eye(3)).reshape(3, 3)
    ab = np.diag(_profile_values(profile, 50727, [1, 1, 1]))
    neutral = np.asarray(profile.ASN, np.float64)
    if neutral.shape != (3,) or not np.isfinite(neutral).all() or (neutral <= 0).any():
        raise ValueError('Invalid as-shot neutral for DNG preview')
    camera_to_xyz = np.linalg.inv(ab @ cc @ cm)
    shot_white = camera_to_xyz @ neutral
    if not np.isfinite(shot_white).all() or shot_white[1] <= 0:
        raise ValueError('Invalid DNG as-shot white point')
    shot_white /= shot_white[1]
    bradford = np.array([[.8951,.2664,-.1614],[-.7502,1.7135,.0367],[.0389,-.0685,1.0296]])
    d65 = np.array([.95047, 1., 1.08883])
    cones = bradford @ shot_white
    if (cones <= 0).any():
        raise ValueError('Invalid DNG preview white-point adaptation')
    adapt = np.linalg.inv(bradford) @ np.diag((bradford @ d65) / cones) @ bradford
    xyz_to_srgb = np.array([[3.2404542,-1.5371385,-.4985314],
                            [-.969266,1.8760108,.041556],
                            [.0556434,-.2040259,1.0572252]])
    return xyz_to_srgb @ adapt @ camera_to_xyz


def dng_thumbnail(rgb, profile, *, encoding_gain, baseline, max_side=256,white_level=65535):
    import cv2
    h, w = rgb.shape[:2]
    ratio = min(1., max_side / max(h, w))
    camera = cv2.resize(rgb, (max(1, round(w*ratio)), max(1, round(h*ratio))),
                        interpolation=cv2.INTER_AREA)
    if not 0<white_level<=65535:raise ValueError('Invalid DNG thumbnail white')
    encoded = np.clip(camera * np.float32(encoding_gain*65535/white_level), 0., 1.)
    linear = np.maximum(encoded @ thumbnail_matrix(profile).T, 0.) * (2. ** baseline)
    srgb = np.where(linear <= .0031308, 12.92 * linear,
                    1.055 * np.power(linear, 1/2.4) - .055)
    return np.rint(np.clip(srgb, 0., 1.) * 255.).astype(np.uint8)

def baseline_exposure(encoding_gain):
    gain = float(encoding_gain)
    if not math.isfinite(gain) or gain <= 0:
        raise ValueError('DNG encoding gain must be finite and positive')
    return round(2.0 - math.log2(gain), 2)
