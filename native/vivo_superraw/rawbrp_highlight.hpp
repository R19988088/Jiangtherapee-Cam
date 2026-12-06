#pragma once

#include "rawbrp_log.hpp"

#include <stdexcept>
#include <vector>

namespace superraw {

struct HighlightStatistics {
    uint16_t maximum = 0;
    uint16_t protected_maximum = 0;
    uint16_t mask_maximum = 0;
    int count_a = 0;
    int count_b = 0;
};

struct HighlightClip {
    bool enabled = false;
    uint16_t cap = 0;
    float ratio_a = 0;
    float ratio_b = 0;
};

inline int nearest_label_index(int target, int source_size, int target_size) {
    const float position = (float(target) + .5f) * (float(source_size) / float(target_size));
    const float centered = position - .5f;
    const int first = int(std::clamp(centered, 0.f, float(source_size - 1)));
    const int second = int(std::clamp(position + .5f, 0.f, float(source_size - 1)));
    const int weight = int(std::abs(centered - float(first)) * 256.f);
    return weight >= 128 ? second : first;
}

// The 5x5 mask filter retains locations with fewer than two zero samples.
// Border samples are replicated in both dimensions.
inline std::vector<uint8_t> highlight_mask_filter(const std::vector<uint8_t>& mask,
                                                   int width, int height) {
    std::vector<uint8_t> horizontal(mask.size());
    std::vector<uint8_t> filtered(mask.size());
    for (int y = 0; y < height; ++y) {
        const size_t row = size_t(y) * width;
        auto zero = [&](int x) { return mask[row + std::clamp(x, 0, width - 1)] == 0; };
        int count = zero(-2) + zero(-1) + zero(0) + zero(1) + zero(2);
        for (int x = 0; x < width; ++x) {
            horizontal[row + x] = uint8_t(count);
            count += zero(x + 3) - zero(x - 2);
        }
    }
    for (int y = 0; y < height; ++y) {
        const auto* a = horizontal.data() + size_t(std::max(0, y - 2)) * width;
        const auto* b = horizontal.data() + size_t(std::max(0, y - 1)) * width;
        const auto* c = horizontal.data() + size_t(y) * width;
        const auto* d = horizontal.data() + size_t(std::min(height - 1, y + 1)) * width;
        const auto* e = horizontal.data() + size_t(std::min(height - 1, y + 2)) * width;
        auto* output = filtered.data() + size_t(y) * width;
        for (int x = 0; x < width; ++x) {
            output[x] = a[x] + b[x] + c[x] + d[x] + e[x] < 2 ? 255 : 0;
        }
    }
    return filtered;
}

inline HighlightStatistics highlight_statistics(const uint16_t* packed, int width, int height,
                                                const uint8_t* labels, int label_width, int label_height,
                                                uint16_t log_scale = kLogScale) {
    if (!packed || !labels || width < 4 || height < 4 || width % 4 || height % 4 ||
        label_width < 1 || label_height < 1 || log_scale == 0) {
        throw std::invalid_argument("Invalid RAWBRP highlight inputs");
    }
    // This path is the original exact 4:1 fast resize of the packed-CFA grid.
    const int reduced_width = width / 4;
    const int reduced_height = height / 4;
    const size_t count = size_t(reduced_width) * reduced_height;
    std::vector<int> x_labels(reduced_width);
    for (int x = 0; x < reduced_width; ++x) {
        x_labels[x] = nearest_label_index(x, label_width, reduced_width);
    }
    std::vector<uint8_t> mask_a(count), mask_b(count);
    std::vector<uint16_t> maxima(count);
    std::vector<uint32_t> inverse(kInverseLogLimit);
    for (int i = 0; i < kInverseLogLimit; ++i) {
        inverse[i] = uint32_t(std::min(double(std::exp(float(i) / log_scale) + .5f),
                                      double(INT32_MAX)));
    }
    HighlightStatistics result;
    for (int y = 0; y < reduced_height; ++y) {
        const int label_y = nearest_label_index(y, label_height, reduced_height);
        const auto* row_a = packed + size_t(y * 4 + 1) * width * 4;
        const auto* row_b = row_a + size_t(width) * 4;
        for (int x = 0; x < reduced_width; ++x) {
            const size_t source = size_t(x * 4 + 1) * 4;
            uint16_t highest = 0;
            uint16_t lowest = UINT16_MAX;
            for (int channel = 0; channel < 4; ++channel) {
                const size_t i = source + channel;
                const uint16_t value = uint16_t((row_a[i] + row_a[i + 4] + row_b[i] + row_b[i + 4] + 2) >> 2);
                highest = std::max(highest, value);
                lowest = std::min(lowest, value);
            }
            if (highest >= inverse.size()) {
                throw std::invalid_argument("RAWBRP highlight code outside inverse table");
            }
            const size_t index = size_t(y) * reduced_width + x;
            maxima[index] = highest;
            result.maximum = std::max(result.maximum, highest);
            if (labels[size_t(label_y) * label_width + x_labels[x]] == 2) {
                result.protected_maximum = std::max(result.protected_maximum, highest);
                continue;
            }
            const uint32_t peak = inverse[highest];
            const uint32_t difference = (peak - inverse[lowest]) * 10;
            mask_a[index] = highest > 9000 && difference > peak * 6 ? 255 : 0;
            mask_b[index] = highest > 10000 && difference < peak * 4 ? 255 : 0;
        }
    }
    mask_a = highlight_mask_filter(mask_a, reduced_width, reduced_height);
    mask_b = highlight_mask_filter(mask_b, reduced_width, reduced_height);
    for (size_t i = 0; i < count; ++i) {
        result.count_a += mask_a[i] != 0;
        result.count_b += mask_b[i] != 0;
        if (mask_a[i] || mask_b[i]) result.mask_maximum = std::max(result.mask_maximum, maxima[i]);
    }
    return result;
}

inline HighlightClip highlight_clip_decision(const HighlightStatistics& statistics, int count,
                                             uint32_t mode, float ev) {
    HighlightClip result;
    result.ratio_a = float(statistics.count_a) / float(count);
    result.ratio_b = float(statistics.count_b) / float(count);
    if (double(result.ratio_a) <= .003 && double(result.ratio_b) <= .003) return result;
    const int maximum = statistics.maximum;
    if (double(result.ratio_a) >= double(result.ratio_b) * .6) {
        result.cap = uint16_t(maximum * .96);
    } else {
        const double factor = (mode & 16) && ev < 4.f ? .98 : .99;
        const float position = 1.f - float(maximum - statistics.mask_maximum) / float(maximum);
        const int candidate = int(factor * double(position) * maximum);
        result.cap = uint16_t(std::max(maximum * .94, double(candidate)));
    }
    result.enabled = double(result.cap) * .95 >= statistics.protected_maximum;
    return result;
}

inline HighlightClip apply_highlight_clip(std::vector<uint16_t>& packed, int width, int height,
                                         const uint8_t* labels, int label_width, int label_height,
                                         uint32_t mode, float normalization_gain,
                                         bool tuning_enabled, bool normal_frame_valid) {
    if (!tuning_enabled || !(mode & 0x16) || !normal_frame_valid) return {};
    if (!std::isfinite(normalization_gain) || normalization_gain <= 0.f ||
        packed.size() != size_t(width) * height * 4) {
        throw std::invalid_argument("Invalid RAWBRP highlight gain or dimensions");
    }
    const float ev = std::log(40.f / normalization_gain) / .6931472f;
    if (ev <= 4.f && (!(mode & 16) || ev <= 2.f)) return {};
    const auto statistics = highlight_statistics(packed.data(), width, height, labels,
                                                 label_width, label_height);
    const auto result = highlight_clip_decision(statistics, (width / 4) * (height / 4), mode, ev);
    if (result.enabled) {
        for (auto& value : packed) value = std::min(value, result.cap);
    }
    return result;
}

}  // namespace superraw
