#pragma once

#include <opencv2/core.hpp>
#include <algorithm>
#include <array>
#include <cstdint>
#include <string>
#include <vector>

namespace aihdr {

// Original BRPX tensor coordinates are canonical RGGB. Match the firmware's
// tile-local orientation, then reverse it when copying the RGB output.
struct BayerOrientation {
    bool flip_x, flip_y;

    static BayerOrientation from_cfa(const std::string& cfa) {
        const int red_phase = static_cast<int>(cfa.find('R'));
        return {bool(red_phase & 1), bool(red_phase & 2)};
    }

    int x(int coordinate, int width) const { return flip_x ? width - 1 - coordinate : coordinate; }
    int y(int coordinate, int height) const { return flip_y ? height - 1 - coordinate : coordinate; }
};

template<bool single_frame, size_t LutSize>
void pack_bayer_tensor(const std::vector<cv::Mat>& frames, BayerOrientation orientation,
                       const std::array<uint16_t,LutSize>& encode, int left, int top,
                       cv::Size tile, std::vector<uint32_t>& packed) {
    // A single frame uses a space-to-depth operator at the model entrance.
    // Store its four neighboring sparse RGB phases directly in the packed lanes.
    constexpr int factor = single_frame ? 2 : 1;
    constexpr int reads = 4;
    constexpr int words_per_pixel = 6;
    constexpr std::array<int,4> canonical_colors{0,1,1,2};
    std::array<int,544> source_x{};
    const auto& first = frames.front();
    for (int x = 0; x < tile.width; ++x) {
        const int source = orientation.x(x, tile.width);
        source_x[x] = 2 * cv::borderInterpolate((left + source - source % 2) / 2, first.cols / 2,
                                                cv::BORDER_REFLECT) + source % 2;
    }
    const int width = tile.width / factor, height = tile.height / factor;
    cv::parallel_for_(cv::Range(0, height), [&](const cv::Range& range) {
        for (int y = range.start; y < range.end; ++y) {
            std::array<const uint16_t*,reads> rows{};
            for (int lane = 0; lane < reads; ++lane) {
                const int inner_y = y * factor + (single_frame ? lane / 2 : 0);
                const int source = orientation.y(inner_y, tile.height);
                const int source_y = 2 * cv::borderInterpolate((top + source - source % 2) / 2,
                                                                first.rows / 2, cv::BORDER_REFLECT) + source % 2;
                rows[lane] = frames[single_frame ? 0 : lane % frames.size()].ptr<uint16_t>(source_y);
            }
            auto* dest = packed.data() + size_t(y) * width * words_per_pixel;
            for (int x = 0; x < width; ++x) {
                std::fill_n(dest, words_per_pixel, uint32_t(0));
                for (int lane = 0; lane < reads; ++lane) {
                    const int phase = single_frame ? lane : (y % 2) * 2 + x % 2;
                    const int channel = lane * 3 + canonical_colors[phase];
                    const auto code = uint32_t(encode[rows[lane][source_x[x * factor + (single_frame ? lane % 2 : 0)]]]);
                    const int word = (channel / 4) * 2;
                    const int shift = (channel % 4) * 8;
                    dest[word] |= (code & 255u) << shift;
                    dest[word + 1] |= (code >> 8) << shift;
                }
                dest += words_per_pixel;
            }
        }
    }, 8);
}

}  // namespace aihdr
