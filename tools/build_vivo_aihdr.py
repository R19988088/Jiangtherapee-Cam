"""Build and package the optional PD2547MA AIHDR backend from local assets."""
from pathlib import Path


ROOT = Path(__file__).resolve().parents[1]
NATIVE = ROOT / "native/vivo_aihdr"
PRIVATE_ASSETS = (
    "hdr_156210_exact_blur.cl", "libvivo_rawbrpx_align-24dcc8.cl",
    "mobile.cl", "sf.brpx", "mf.brpx",
)


def build_vivo_aihdr(run, clang, opencv, assets, output, calibration=None):
    library = output / "libJCamVivoAihdr.so"
    opencv_library = opencv / "libopencv_java4.so"
    files = {f"assets/vivo-aihdr/{name}": assets / name for name in PRIVATE_ASSETS}
    files["assets/vivo-aihdr/model.cl"] = NATIVE / "model.cl"
    files["assets/vivo-aihdr/legacy-cubic-table.bin"] = assets / "legacy-cubic-table.bin"
    if calibration is not None:
        for sensor in ("imx09a", "imx09e", "s5khpe", "wide_imx06c"):
            name = f"com.vivo.aec.pd2547_{sensor}.bin"
            files[f"assets/vivo-aihdr/calibration/{name}"] = calibration / name
    for path in (*files.values(), opencv_library):
        if not path.is_file():
            raise ValueError(f"Missing AIHDR input {path}")
    run(clang, "--target=aarch64-linux-android29", "-std=c++17", "-O3", "-ffp-contract=off",
        "-fPIC", "-shared", "-Wl,-z,max-page-size=16384", "-I" + str(opencv / "include"),
        NATIVE / "processor.cpp", NATIVE / "jni.cpp", ROOT / "native/jsr_sf_registration.cpp",
        opencv_library, "-ldl", "-o", library)
    files["lib/arm64-v8a/libJCamVivoAihdr.so"] = library
    files["lib/arm64-v8a/libopencv_java4.so"] = opencv_library
    return files
