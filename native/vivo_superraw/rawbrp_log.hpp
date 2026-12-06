#pragma once

#include <algorithm>
#include <array>
#include <cmath>
#include <cstdint>

namespace superraw {

constexpr int kLogScale = 1024;
constexpr int kInverseLogLimit = 16384;

inline const std::array<uint16_t, 65536>& log_table() {
    static const auto table = [] {
        std::array<uint16_t, 65536> values{};
        for (size_t i = 2; i < values.size(); ++i) {
            values[i] = uint16_t(std::fma(std::log(float(i)), float(kLogScale), 0.5f));
        }
        values[0] = values[2] / 3;
        values[1] = values[2] / 2;
        return values;
    }();
    return table;
}

inline const std::array<uint32_t, kInverseLogLimit>& inverse_log_table() {
    static const auto table = [] {
        std::array<uint32_t, kInverseLogLimit> values{};
        const int two = log_table()[2];
        const int zero_end = (two / 3 + two / 2) / 2;
        const int one_end = (two + two / 2) / 2;
        std::fill(values.begin() + zero_end, values.begin() + one_end, 1);
        std::fill(values.begin() + one_end, values.begin() + two, 2);
        for (size_t i = two; i < values.size(); ++i) {
            values[i] = uint32_t(std::exp(float(i) / kLogScale) + 0.5f);
        }
        return values;
    }();
    return table;
}

}  // namespace superraw
