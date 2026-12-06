"""Relink the editable Prism RAW adapter against the existing Prism toolchain."""

from pathlib import Path


def build_prism_base(run, clang, source, deps, libraw, output):
    work = deps / "work"
    ncnn = work / "neural/ncnn-vulkan-build"
    ncnn_source = next((work / "neural/ncnn-source").rglob("src/net.h")).parent
    jxl = work / "tone/jxlbuild"
    rt = deps / "third_party/librtprocess/src"
    sources = [
        cpp
        for cpp in sorted((libraw / "src").rglob("*.cpp"))
        if not cpp.name.endswith("_ph.cpp")
    ]
    flags = [
        "--target=aarch64-linux-android29", "-std=c++17", "-O3", "-fPIC",
        "-DUSE_ZLIB", "-fvisibility=hidden",
    ]
    objects = []
    for cpp in sources:
        obj = work / "native" / (cpp.stem + ".o")
        if "LIBRAW_NOTHREADS" in cpp.read_text(encoding="utf-8", errors="replace"):
            # Prism's cached objects use shared decoder scratch state in these files.
            obj = output.parent / "libraw-parallel" / (cpp.stem + ".o")
            obj.parent.mkdir(parents=True, exist_ok=True)
            run(clang, *flags, "-I" + str(libraw), "-c", cpp, "-o", obj)
        objects.append(obj)
    objects = list(dict.fromkeys(objects))
    if not objects or not all(obj.is_file() for obj in objects):
        raise ValueError("The Prism dependency workspace must contain the compiled LibRaw Android objects")
    includes = [
        libraw, rt / "include", ncnn_source, ncnn / "src", work / "lucky-ort/headers",
        work / "tone/libjxl-0.11.1/lib/include", jxl / "lib/include",
        deps / "third_party/spektrafilm-android/engine/spektra-core/src/main/cpp",
    ]
    jxl_archives = [
        archive for archive in sorted(jxl.rglob("*.a"))
        if archive.name.startswith(("libjxl", "libbrotli", "libhwy", "libskcms"))
    ]
    run(
        clang, *flags, "-fopenmp", "-static-openmp",
        *("-I" + str(path) for path in includes), "-shared", "-static-libstdc++",
        source, source.with_name("vivo_deraw.cpp"),
        rt / "demosaic/amaze.cc", rt / "demosaic/border.cc", *objects,
        work / "spektra-native/libspektra.a", "-Wl,--start-group", *jxl_archives,
        *sorted(ncnn.rglob("*.a")), "-Wl,--end-group", "-Wl,--exclude-libs,ALL",
        work / "lucky-ort/jni/arm64-v8a/libonnxruntime.so",
        "-lvulkan", "-landroid", "-lz", "-llog", "-ljnigraphics", "-ldl",
        "-Wl,-z,max-page-size=16384", "-o", output,
    )
