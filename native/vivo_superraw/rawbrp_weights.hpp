#pragma once

#include <algorithm>
#include <array>
#include <cmath>
#include <cstdint>
#include <vector>

namespace superraw {

struct ExposureTables {
    std::vector<uint16_t> longer;
    std::vector<uint16_t> shorter;
};

inline uint16_t exposure_curve(int index) {
    static const auto curve = [] {
        std::array<uint16_t, 2000> values{};
        for (size_t i = 0; i < values.size(); ++i)
            values[i] = uint16_t(1024.0 * std::exp(-double(i) / 200.0));
        return values;
    }();
    const uint16_t squared = uint16_t(uint32_t(index) * uint32_t(index));
    return squared < curve.size() ? curve[squared] : 0;
}

// Relative signal exposure of the shorter frame versus the preceding frame.
// mode is the original RAWBRP mode bitfield; last_normal is the designated
// normal-exposure transition, not necessarily the final iteration.
inline ExposureTables exposure_tables(int white, float ratio, uint32_t mode, bool last_normal) {
    const bool shadow = !(mode & 2) && last_normal;
    const int threshold = shadow ? int(float(white) / ratio / 100.0f) : white * 9 / 10;
    const int span = std::max(1, (white - threshold) / (shadow ? 20 : 4));
    const int short_threshold = int(float(uint16_t(threshold)) * ratio);
    const int short_span = std::max(1, short_threshold / 4);
    ExposureTables result{std::vector<uint16_t>(white + 1), std::vector<uint16_t>(white + 1)};
    for (int x = 0; x <= white; ++x) {
        const int long_index = (14 * (x - threshold) + ((span / 2) & 32767)) / uint16_t(span);
        const int short_index = (14 * (x - short_threshold) + short_span / 2) / short_span;
        result.longer[x] = x <= threshold ? 0 : 1024 - exposure_curve(long_index);
        result.shorter[x] = x >= short_threshold ? 1024 : exposure_curve(short_index);
    }
    return result;
}

inline std::vector<uint16_t> exposure_weights(const uint16_t* longer, const uint16_t* shorter,
                                               size_t blocks, const ExposureTables& tables,
                                               bool use_only_first = false) {
    std::vector<uint16_t> weights(blocks);
    const uint16_t white = uint16_t(tables.longer.size() - 1);
    for (size_t i = 0; i < blocks; ++i) {
        const uint16_t a = std::min(white, *std::max_element(longer + 4*i, longer + 4*i + 4));
        const int first = tables.longer[a];
        if (use_only_first) {
            weights[i] = uint16_t(first);
        } else {
            const uint16_t b = std::min(white, *std::max_element(shorter + 4*i, shorter + 4*i + 4));
            weights[i] = uint16_t(std::min(1024, (first * tables.shorter[b] + 512) >> 10));
        }
    }
    return weights;
}

// Local DR loss is a byte mask on the packed CFA grid: 255 rejects the
// incoming exposure, zero preserves its exposure weight.
inline void attenuate_local_dr_loss(uint16_t* weights, const uint8_t* loss, size_t blocks) {
    for (size_t i = 0; i < blocks; ++i)
        weights[i] = uint16_t((uint32_t(weights[i]) * (255 - loss[i]) + 128) / 255);
}

}  // namespace superraw
