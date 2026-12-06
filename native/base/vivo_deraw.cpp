// PD2547MA DeRaw YUV10-to-CFA stage. Input Y and UV are right-aligned,
// with U first. The caller supplies the inverse CCM in RGB order.
#include <algorithm>
#include <array>
#include <cmath>
#include <cstdint>
#include <limits>

#if defined(__clang__)
#pragma clang fp contract(off)
#endif

namespace {
constexpr unsigned kGammaPoints = 257;
constexpr unsigned kYuvCodes = 1024;
constexpr std::array<std::array<unsigned, 4>, 4> kCfa = {{
    {0, 1, 1, 2}, {1, 0, 2, 1}, {2, 1, 1, 0}, {1, 2, 0, 1}
}};

using GammaTable = std::array<uint16_t, kYuvCodes>;

bool make_inverse_gamma(const int32_t* gamma, GammaTable& table) {
    if (gamma[0] != 0 || gamma[kGammaPoints - 1] <= 0 ||
        !std::is_sorted(gamma, gamma + kGammaPoints)) {
        return false;
    }
    const float step = float(int64_t(gamma[kGammaPoints - 1]) + 1) / 256.0f;
    const float normalize = 1023.0f / float(gamma[kGammaPoints - 1]);
    int x0 = 0;
    int y0 = 0;
    for (unsigned i = 1; i < kGammaPoints; ++i) {
        const bool endpoint = i == kGammaPoints - 1;
        const int x1 = endpoint ? 1023 : int((step * float(i)) * normalize);
        const int y1 = endpoint ? 1023 : int(float(gamma[i]) * normalize);
        for (int code = y0 + 1; code <= y1; ++code) {
            const int weighted = (code - y0) * x1 + (y1 - code) * x0;
            table[code] = uint16_t(float(weighted) / float(y1 - y0));
        }
        x0 = x1;
        y0 = y1;
    }
    return true;
}

struct Transform {
    float red, green, blue, divisor;
};
struct Chroma {
    double u, v;
};

uint16_t mosaic_sample(uint16_t y, Chroma uv, const GammaTable& gamma,
                       const Transform& transform, int shift, float maximum) {
    const int r = int(std::fma(uv.v, 1.4075, double(y)));
    const int g = int(std::fma(uv.v, -0.7169, std::fma(uv.u, -0.3455, double(y))));
    const int b = int(std::fma(uv.u, 1.779, double(y)));
    const float red = gamma[std::clamp(r, 0, 1023)];
    const float green = gamma[std::clamp(g, 0, 1023)];
    const float blue = gamma[std::clamp(b, 0, 1023)];
    const float rg = std::fma(transform.red, red, transform.green * green);
    const float rgb = std::fma(transform.blue, blue, rg);
    const unsigned value = unsigned(std::clamp(rgb / transform.divisor, 0.0f, maximum));
    return uint16_t(shift >= 0 ? value << shift : value >> -shift);
}
}

extern "C" int jcam_deraw_yuv10(
        const uint16_t* y, const uint16_t* uv, uint16_t* output,
        int width, int height, int y_stride, int uv_stride, int output_stride,
        const int32_t* gamma, const float* inverse_ccm, const float* gains,
        int bayer_id, int bits, int threads) {
    if (!y || !uv || !output || !gamma || !inverse_ccm || !gains ||
        width < 2 || height < 2 || width % 2 || height % 2 ||
        y_stride < width || uv_stride < width || output_stride < width ||
        bits < 8 || bits > 14 || threads < 1 || threads > 8 ||
        bayer_id < 0 || bayer_id >= int(kCfa.size())) {
        return 1;
    }

    GammaTable table{};
    if (!make_inverse_gamma(gamma, table)) return 2;
    for (int i = 0; i < 5; ++i) {
        if (!std::isfinite(gains[i]) || gains[i] <= 0.0f) return 2;
    }
    std::array<Transform, 3> transform{};
    for (unsigned i = 0; i < transform.size(); ++i) {
        const float gain = gains[0] > 1.0f ? gains[2 + i] / gains[0] : gains[2 + i];
        const float divisor = gains[1] * gain;
        if (!std::isfinite(divisor) || divisor <= 0.0f) return 2;
        const float* row = inverse_ccm + 3 * i;
        const float limit = std::numeric_limits<float>::max() / 4096.0f;
        if (std::any_of(row, row + 3, [limit](float v) { return !(std::abs(v) <= limit); })) {
            return 2;
        }
        transform[i] = {row[0], row[1], row[2], divisor};
    }

    const auto& cfa = kCfa[bayer_id];
    const int shift = bits - 10;
    const float maximum = float((1u << bits) - 1);
    // Each worker writes distinct rows. One UV read feeds all four CFA sites,
    // with no intermediate RGB frame or full-frame color conversion buffers.
#ifdef _OPENMP
#pragma omp parallel for schedule(static) num_threads(threads) if(threads > 1 && int64_t(width) * height >= 262144)
#endif
    for (int line = 0; line < height / 2; ++line) {
        const auto* y0 = y + int64_t(2 * line) * y_stride;
        const auto* y1 = y0 + y_stride;
        const auto* chroma = uv + int64_t(line) * uv_stride;
        auto* out0 = output + int64_t(2 * line) * output_stride;
        auto* out1 = out0 + output_stride;
        for (int x = 0; x < width; x += 2) {
            const Chroma sample{double(chroma[x]) - 512, double(chroma[x + 1]) - 512};
            out0[x] = mosaic_sample(y0[x], sample, table, transform[cfa[0]], shift, maximum);
            out0[x + 1] = mosaic_sample(y0[x + 1], sample, table, transform[cfa[1]], shift, maximum);
            out1[x] = mosaic_sample(y1[x], sample, table, transform[cfa[2]], shift, maximum);
            out1[x + 1] = mosaic_sample(y1[x + 1], sample, table, transform[cfa[3]], shift, maximum);
        }
    }
    return 0;
}

#ifndef JCAM_DERAW_CORE_ONLY
#include <jni.h>

namespace {
bool contains_plane(JNIEnv* env, jobject buffer, const void* address,
                    int width, int height, int stride) {
    const jlong size = env->GetDirectBufferCapacity(buffer);
    return address && reinterpret_cast<uintptr_t>(address) % alignof(uint16_t) == 0 &&
           height > 0 && stride >= width && width > 0 &&
           (int64_t(height - 1) * stride + width) <= size / 2;
}
}

extern "C" JNIEXPORT void JNICALL Java_com_prismraw_camera_NativeRaw_vivoDeRaw(
        JNIEnv* env, jclass, jobject y, jobject uv, jobject output,
        jint width, jint height, jint y_stride, jint uv_stride, jint output_stride,
        jintArray gamma, jfloatArray inverse_ccm, jfloatArray gains,
        jint bayer_id, jint bits, jint threads) {
    auto error = [&](const char* message) {
        env->ThrowNew(env->FindClass("java/io/IOException"), message);
    };
    if (!y || !uv || !output || !gamma || !inverse_ccm || !gains ||
        env->GetArrayLength(gamma) != 257 || env->GetArrayLength(inverse_ccm) != 9 ||
        env->GetArrayLength(gains) != 5) {
        error("Invalid DeRaw parameters");
        return;
    }

    auto* y_bytes = static_cast<const uint16_t*>(env->GetDirectBufferAddress(y));
    auto* uv_bytes = static_cast<const uint16_t*>(env->GetDirectBufferAddress(uv));
    auto* out_bytes = static_cast<uint16_t*>(env->GetDirectBufferAddress(output));
    if (!contains_plane(env, y, y_bytes, width, height, y_stride) ||
        !contains_plane(env, uv, uv_bytes, width, height / 2, uv_stride) ||
        !contains_plane(env, output, out_bytes, width, height, output_stride)) {
        error("DeRaw requires direct buffers with sufficient capacity");
        return;
    }
    jint gamma_values[257];
    jfloat matrix_values[9], gain_values[5];
    env->GetIntArrayRegion(gamma, 0, 257, gamma_values);
    env->GetFloatArrayRegion(inverse_ccm, 0, 9, matrix_values);
    env->GetFloatArrayRegion(gains, 0, 5, gain_values);
    if (env->ExceptionCheck()) return;

    const int status = jcam_deraw_yuv10(y_bytes, uv_bytes, out_bytes, width, height,
        y_stride, uv_stride, output_stride, gamma_values, matrix_values, gain_values,
        bayer_id, bits, threads);
    if (status) error("Invalid DeRaw format or tuning");
}
#endif
