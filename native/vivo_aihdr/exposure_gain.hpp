#pragma once

#include <algorithm>
#include <cstddef>
#include <cstdint>

namespace aihdr {

inline float gain_from_green(const uint16_t* reference, const uint16_t* match,
                             std::size_t samples, float prior, float inverse_white) {
    const float low = std::max(1.f, .6f * prior);
    const float high = 1.4f * prior;
    int count = 0;
    float total = 0.f;
    // BRPX compares normalized green and accumulates the accepted ratios in float32 raster order.
    for (std::size_t i = 0; i < samples; ++i) {
        const float a = reference[i] * inverse_white;
        const float b = match[i] * inverse_white;
        if (a > .025f && a < .9f && b > .025f && b < .9f && a > low * b && a < high * b) {
            ++count;
            total += a / b;
        }
    }
    return count > 90 ? total / float(count) : prior;
}

}
