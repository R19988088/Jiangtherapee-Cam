#pragma once

#include <algorithm>
#include <array>
#include <cstdint>
#include <vector>

namespace superraw {

// Packed CFA mask: one Q10 value for each 2x2 Bayer block.
inline std::vector<uint16_t> smooth_mask(const uint16_t* weights, int width, int height) {
    std::vector<uint16_t> smoothed(size_t(width) * height);
    for (int y = 0; y < height; ++y) {
        const auto* previous = weights + size_t(std::max(y - 1, 0)) * width;
        const auto* current = weights + size_t(y) * width;
        const auto* next = weights + size_t(std::min(y + 1, height - 1)) * width;
        for (int x = 0; x < width; ++x) {
            const int left = std::max(x - 1, 0);
            const int right = std::min(x + 1, width - 1);
            const int sum = previous[left] + previous[x] + previous[right]
                          + current[left] + current[x] + current[right]
                          + next[left] + next[x] + next[right];
            smoothed[size_t(y) * width + x] = uint16_t((sum * 3641) >> 15);
        }
    }
    return smoothed;
}

// Two unsigned rounded half-adds reproduce the original quarter-pixel weights.
inline uint16_t quarter(uint16_t a, uint16_t b) {
    return uint16_t((a + ((a + b + 1) >> 1) + 1) >> 1);
}

inline std::array<uint16_t, 4> phase_weights(const uint16_t* smoothed, int width,
                                              int height, int x, int y) {
    const auto* previous = smoothed + size_t(std::max(y - 1, 0)) * width;
    const auto* current = smoothed + size_t(y) * width;
    const auto* next = smoothed + size_t(std::min(y + 1, height - 1)) * width;
    const int left = std::max(x - 1, 0);
    const int right = std::min(x + 1, width - 1);
    const uint16_t current_left = quarter(current[x], current[left]);
    const uint16_t current_right = quarter(current[x], current[right]);
    return {
        x == 0 ? current[x] : quarter(current_left, quarter(previous[x], previous[left])),
        x == width - 1 ? current[x] : quarter(current_right, quarter(previous[x], previous[right])),
        x == 0 ? next[x] : quarter(current_left, quarter(next[x], next[left])),
        x == width - 1 ? next[x] : quarter(current_right, quarter(next[x], next[right]))
    };
}

// Fused contains the previous Q10 logarithmic packed-CFA image. Candidate is
// the aligned linear frame. The caller supplies the original 65536-entry LUT.
inline void merge_log(uint16_t* fused, const uint16_t* candidate, const uint16_t* weights,
                      const uint16_t* lut, int offset, int width, int height) {
    const auto smoothed = smooth_mask(weights, width, height);
    for (int y = 0; y < height; ++y) {
        int x = 0;
        auto blend = [&](size_t index, int weight) {
            const int observed = lut[candidate[index]] + offset;
            fused[index] = uint16_t((weight * observed + (1024 - weight) * fused[index] + 512) >> 10);
        };
        // The original NEON worker skips eight lanes only when all eight weights
        // are <= 4. Once any lane passes, it blends the complete vector.
        for (; x + 1 < width; x += 2) {
            const auto left = phase_weights(smoothed.data(), width, height, x, y);
            const auto right = phase_weights(smoothed.data(), width, height, x + 1, y);
            if (*std::max_element(left.begin(), left.end()) <= 4 &&
                *std::max_element(right.begin(), right.end()) <= 4) continue;
            const size_t index = (size_t(y) * width + x) * 4;
            for (int channel = 0; channel < 4; ++channel) {
                blend(index + channel, left[channel]);
                blend(index + 4 + channel, right[channel]);
            }
        }
        if (x < width) {
            const auto phases = phase_weights(smoothed.data(), width, height, x, y);
            const size_t index = (size_t(y) * width + x) * 4;
            for (int channel = 0; channel < 4; ++channel)
                if (phases[channel] > 4) blend(index + channel, phases[channel]);
        }
    }
}

}  // namespace superraw
