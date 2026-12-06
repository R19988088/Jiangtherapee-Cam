"""Lower the supplied GlassCam N7 V5 sensor kernels to OpenCL C 1.2."""
import argparse
from pathlib import Path
import re


def scalar_vector_access(source):
    # The Adreno OpenCL compiler accepts constant swizzles but rejects runtime vector subscripts.
    helpers = """static inline float n7v5_f3(float3 v, uint i) {
    return i == 0u ? v.x : i == 1u ? v.y : v.z;
}
static inline float n7v5_f4(float4 v, uint i) {
    return i < 2u ? (i == 0u ? v.x : v.y) : (i == 2u ? v.z : v.w);
}
static inline uint n7v5_u4(uint4 v, uint i) {
    return i < 2u ? (i == 0u ? v.x : v.y) : (i == 2u ? v.z : v.w);
}

"""
    for helper, pattern in (
        ("f4", r"(p\.(?:alpha\[[f0]\]|beta\[[f0]\]|alpha_rgb|beta_rgb|sigma_read|white))\[(\w+)\]"),
        ("u4", r"(p\.(?:order|cfa))\[(\w+)\]"),
        ("f3", r"(base_rgb|cens_col|support)\[(\w+)\]"),
    ):
        source = re.sub(pattern, rf"n7v5_{helper}(\1, \2)", source)
    source = re.sub(r"float3 (w_uncens|acc_W|acc_S|acc_MX|acc_MY|acc_C|avg) = \(float3\)\(0\.0f\);",
                    r"float \1[3] = {0.0f, 0.0f, 0.0f};", source)
    source = source.replace("float3 decay;", "float decay[3];")
    for i, axis in enumerate("xyz"):
        for name in ("w_uncens", "decay", "avg"):
            source = source.replace(f"{name}.{axis}", f"{name}[{i}]")
    return helpers + source


def stream_unfold(source):
    """Reduce each 2x sample in one pass, with a separate sum for clipped support."""
    start = source.index("    float f_rs[7];")
    loop = source.index("    for (uint f = 0; f < F; ++f)", start)
    source = source[:start] + """    float3 uncensored = (float3)(0.0f), clipping = (float3)(0.0f);
    float3 W0 = (float3)(0.0f), S0 = (float3)(0.0f);
    float3 X0 = (float3)(0.0f), Y0 = (float3)(0.0f);
    float3 W1 = (float3)(0.0f), S1 = (float3)(0.0f);
    float3 X1 = (float3)(0.0f), Y1 = (float3)(0.0f);

""" + source[loop:]
    start = source.index("        f_rs[f] = rs;", start)
    end = source.index("    uint plane_stride = out_h * out_w;", start)
    source = source[:start] + """        const float3 channel = (float3)(col == 0u, col == 1u, col == 2u);
        const float3 mass = channel * rs;
        const float3 signal = mass * val;
        const float3 dx = mass * (ox * 2.0f), dy = mass * (oy * 2.0f);
        if (kind == 0) uncensored += mass;
        if (kind == 1 || kind == 2) clipping += mass;
        if (f >= 1u && kind == 1) {
            W1 += mass;
            S1 += signal;
            X1 += dx;
            Y1 += dy;
        } else {
            W0 += mass;
            S0 += signal;
            X0 += dx;
            Y0 += dy;
        }
    }

    const float3 decay = select((float3)(1.0f), exp(-4.0f * uncensored),
                                uncensored > (float3)(0.25f));
    const float3 acc_W = W0 + W1 * decay, acc_S = S0 + S1 * decay;
    const float3 acc_MX = X0 + X1 * decay, acc_MY = Y0 + Y1 * decay;

""" + source[end:]
    for name in ("W", "S", "MX", "MY", "C"):
        value = "clipping" if name == "C" else "acc_" + name
        source = source.replace(f"acc_{name}[c];", f"n7v5_f3({value}, c);")
    return source


def port(source):
    source = re.sub(r"#include <metal_stdlib>\s+using namespace metal;", "", source)
    source = re.sub(r"\bconstant constexpr\b", "__constant", source)
    source = re.sub(r"struct (N7V5\w+) \{(.*?)\n\};", r"typedef struct {\2\n} \1;", source, flags=re.S)
    source = re.sub(r"kernel void \w+_f16\([^{}]*\{[^{}]*\}\s*", "", source)
    source = source.replace("template <typename OutT, bool ClampFP16>\n", "")
    source = source.replace("<float, false>", "")
    source = source.replace("OutT", "float")
    source = re.sub(r"\bif \(ClampFP16\) \{[^{}]*\}", "", source)
    source = re.sub(r"\bconstant (N7V5\w+) &p", r"\1 p", source)
    source = re.sub(r"\bdevice\b", "__global", source)
    source = re.sub(r"\bkernel void\b", "__kernel void", source)
    source = re.sub(r"\s*\[\[buffer\(\d+\)\]\]", "", source)
    source = re.sub(
        r",\s*(uint[23]) gid \[\[thread_position_in_grid\]\]\) \{",
        lambda m: ") {\n    " + m[1] + " gid = " + m[1] + "("
        + ", ".join(f"get_global_id({i})" for i in range(int(m[1][-1]))) + ");",
        source,
    )
    source = re.sub(r"\b(float[234]|float|int|uint|uint[234]|uchar)\(", r"(\1)(", source)
    source = re.sub(r"\babs\(", "fabs(", source)
    source = source.replace("atomic_uint *failure", "uint *failure")
    source = source.replace("atomic_fetch_or_explicit(failure, 1u, memory_order_relaxed)", "atomic_or(failure, 1u)")
    # Feed the mobile NHWC graph directly, with FP16-safe feature bounds.
    source = source.replace("(f - 1u) * 17u * plane_stride + ly * fw + lx",
                            "(f - 1u) * plane_stride + ly * fw + lx")
    source = source.replace("inputs[frame_base + c * plane_stride] = (float)(v);",
                            "inputs[frame_base * 17u + c] = clamp(v, -1024.0f, 1024.0f);")
    source = source.replace("out_stats[(c * 6u + k) * out_plane + out_pos] = (float)(v);",
                            "out_stats[out_pos * 18u + c * 6u + k] = clamp(v, -1024.0f, 1024.0f);")
    source = source.replace("out_aux[k * out_plane + out_pos] = (float)(v);",
                            "out_aux[out_pos * 24u + k] = clamp(v, -1024.0f, 1024.0f);")
    source = source.replace("(c * p.dims.w + y) * p.dims.z + x",
                            "(y * p.dims.z + x) * 3u + c")
    source = scalar_vector_access(source)
    source = stream_unfold(source)
    body = "\n".join(line.rstrip() for line in source.splitlines())
    return "// Port of GlassCam N7 V5, product commit 25ca8b1b644d. See bundle NOTICE.\n" + body + "\n"


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("source", type=Path)
    parser.add_argument("output", type=Path)
    args = parser.parse_args()
    args.output.write_text(port(args.source.read_text(encoding="utf-8")), encoding="utf-8")
