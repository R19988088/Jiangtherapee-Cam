#pragma once

#include <algorithm>
#include <cmath>
#include <cstdint>

namespace aihdr {

// The firmware's NR input is black-subtracted on the nominal 14-bit grid.
// Its RGB inverse VST restores the 16/15 headroom reserved for black level.
constexpr float nr_signal_range = 15.f / 16.f;
constexpr float nr_rgb_gain = 1.0666667f;
constexpr float nr_input_scale = 0.000015259021896696422f;

struct VstNoise {
    float shot;
    float variance;
};

inline float vst_radicand(float signal, VstNoise noise) {
    const float sigma = std::sqrt(noise.variance);
    return std::max(0.f, noise.shot * signal + (sigma * sigma + noise.shot * noise.shot * 3.f * .125f));
}

inline float vst_norm(VstNoise base_noise) {
    return (2.f / base_noise.shot) * std::sqrt(vst_radicand(1.f, base_noise));
}

inline uint16_t vst_encode(float signal, VstNoise noise, float norm) {
    const float value = ((2.f / noise.shot) * std::sqrt(vst_radicand(std::max(0.f, signal), noise))) / norm;
    return static_cast<uint16_t>(std::clamp((1.f / nr_input_scale) * value, 0.f, 65535.f));
}

inline uint16_t vst_decode_rgb(uint16_t code, VstNoise noise, float norm, float scale, int zero, int white) {
    const float t = std::max(0.f, norm * (scale * float(int(code) - zero)));
    const float correction = noise.variance / (noise.shot * noise.shot) + .375f;
    const float linear = noise.shot * (t * (t * .25f) - correction) * nr_rgb_gain;
    return static_cast<uint16_t>(std::clamp(linear, 0.f, 1.f) * float(white) + .5f);
}

// Camera2 supplies noise with respect to black-to-white normalized intensity.
// Transform the two coefficients along with the intensity before model input.
inline VstNoise nr_noise(float shot, float variance) {
    return {shot * nr_signal_range, variance * nr_signal_range * nr_signal_range};
}

}  // namespace aihdr
