#pragma once

#include <algorithm>
#include <array>
#include <cmath>
#include <cstdint>
#include <stdexcept>

#if defined(__ARM_NEON)
#include <arm_neon.h>
#endif

namespace superraw {

using CubicTable = std::array<std::array<float, 4>, 1024>;

inline int projective_block_size(int width, int height) {
    const int dimension = std::max(width, height);
    if (dimension < 20 || dimension >= 11264) return 1024;
    int size = 2;
    for (int limit = 44; dimension >= limit; limit *= 2) size *= 2;
    return size;
}

struct Displacement {
    float x, y;

    Displacement operator+(Displacement other) const { return {x + other.x, y + other.y}; }
    Displacement operator-(Displacement other) const { return {x - other.x, y - other.y}; }
    Displacement operator*(float scale) const { return {x * scale, y * scale}; }
};

inline Displacement projective_corner(const double* inverse, int x, int y) {
    // RAWBRP rounds the projective denominator to float before dividing.
    const float denominator = float((inverse[8] - (-inverse[6])*x) - (-inverse[7])*y);
    if (denominator <= 0.f) return {0.f, 0.f};
    const float sx = float((inverse[0]*x + inverse[1]*y + inverse[2])/denominator);
    const float sy = float((inverse[3]*x + inverse[4]*y + inverse[5])/denominator);
    return {sx - x, sy - y};
}

inline int mirrored_coordinate(int coordinate, int extent) {
    const int period = extent * 2;
    int value = coordinate % period;
    if (value < 0) value += period;
    return std::min(value, period - 1 - value);
}

inline void pack_bayer_row(const uint16_t* top, const uint16_t* bottom,
                           uint16_t* output, int packed_width) {
    for (int x = 0; x < packed_width; ++x) {
        output[4*x] = top[2*x];
        output[4*x+1] = top[2*x+1];
        output[4*x+2] = bottom[2*x];
        output[4*x+3] = bottom[2*x+1];
    }
}

// The input consists of RGGB (or another native Bayer phase order) packed
// cells, not a color-interpolated image. All four samples use the same
// coordinate and the same 1024-phase cubic weights.
inline const std::array<float, 4>& cubic_weights(const CubicTable& table, float fraction) {
    static constexpr std::array<float, 4> endpoint = {0.f, 0.f, 1.f, 0.f};
    const int phase = int(std::clamp(fraction, 0.f, 1.f)*1024);
    return phase == 1024 ? endpoint : table[phase];
}

#if defined(__ARM_NEON)
inline uint16x4_t cubic_interior(const uint16_t* input, int stride,
                                 const std::array<float, 4>& wx,
                                 const std::array<float, 4>& wy) {
    float32x4_t sum = vdupq_n_f32(0.f);
    uint16x4_t lower = vdup_n_u16(16383), upper = vdup_n_u16(0);
    for (int row = 0; row < 4; ++row) {
        const auto* line = input + size_t(row)*stride;
        for (int col = 0; col < 4; ++col) {
            const uint16x4_t pixel = vld1_u16(line + 4*col);
            sum = vaddq_f32(sum, vmulq_n_f32(vcvtq_f32_u32(vmovl_u16(pixel)), wx[col]*wy[row]));
            if (row >= 1 && row <= 2 && col >= 1 && col <= 2) {
                lower = vmin_u16(lower,pixel);
                upper = vmax_u16(upper,pixel);
            }
        }
    }
    const int16x4_t rounded = vmovn_s32(vcvtq_s32_f32(sum));
    return vreinterpret_u16_s16(vmin_s16(vmax_s16(rounded, vreinterpret_s16_u16(lower)),
                                         vreinterpret_s16_u16(upper)));
}
#endif

inline void sample_cubic_phase(const uint16_t* input, int width, int height, int stride,
                               int ix, int iy, float fx, float fy,
                               const CubicTable& table, uint16_t* output) {
    const auto& wx = cubic_weights(table, fx);
    const auto& wy = cubic_weights(table, fy);
#if defined(__ARM_NEON)
    if (ix >= 1 && ix < width - 2 && iy >= 1 && iy < height - 2) {
        vst1_u16(output, cubic_interior(input + size_t(iy-1)*stride + 4*(ix-1), stride, wx, wy));
        return;
    }
#endif
    int xs[4], ys[4];
    for (int tap = 0; tap < 4; ++tap) {
        xs[tap] = mirrored_coordinate(ix+tap-1,width);
        ys[tap] = mirrored_coordinate(iy+tap-1,height);
    }
#if defined(__ARM_NEON)
    float32x4_t sum = vdupq_n_f32(0.f);
    uint16x4_t lower = vdup_n_u16(65535), upper = vdup_n_u16(0);
    for (int row = 0; row < 4; ++row) {
        const auto* line = input + size_t(ys[row])*stride;
        for (int col = 0; col < 4; ++col) {
            const uint16x4_t pixel = vld1_u16(line + xs[col]*4);
            const float32x4_t value = vcvtq_f32_u32(vmovl_u16(pixel));
            sum = vaddq_f32(sum, vmulq_n_f32(value, wx[col]*wy[row]));
            if (row >= 1 && row <= 2 && col >= 1 && col <= 2) {
                lower = vmin_u16(lower,pixel);
                upper = vmax_u16(upper,pixel);
            }
        }
    }
    const int16x4_t rounded = vmovn_s32(vcvtq_s32_f32(sum));
    vst1_u16(output, vreinterpret_u16_s16(vmin_s16(vmax_s16(rounded,
                vreinterpret_s16_u16(lower)), vreinterpret_s16_u16(upper))));
#else
    for (int channel = 0; channel < 4; ++channel) {
        float sum = 0;
        int lower = 65535, upper = 0;
        for (int row = 0; row < 4; ++row) {
            const auto* line = input + size_t(ys[row])*stride;
            for (int col = 0; col < 4; ++col) {
                const int pixel = line[4*xs[col]+channel];
                sum += (wx[col]*wy[row])*pixel;
                if (row >= 1 && row <= 2 && col >= 1 && col <= 2) {
                    lower = std::min(lower,pixel);
                    upper = std::max(upper,pixel);
                }
            }
        }
        output[channel] = uint16_t(std::clamp(int(sum),lower,upper));
    }
#endif
}

inline void sample_cubic(const uint16_t* input, int width, int height, int stride,
                         float x, float y, const CubicTable& table, uint16_t* output) {
    const int ix = int(std::floor(x));
    const int iy = int(std::floor(y));
    sample_cubic_phase(input, width, height, stride, ix, iy, x-ix, y-iy, table, output);
}

struct RowSplits {
    int first, second;
};

template<class Division>
inline RowSplits row_splits(float start, float step, int length) {
    const int initial = int(std::floor(start));
    const int final = int(std::floor(step*(length-1)+start));
    if (initial == final) return {length, length};
    const int direction = final > initial ? 1 : -1;
    const float boundary = direction == 1 ? std::ceil(start) : float(initial);
    const auto split_at = [&](float threshold) {
        return std::clamp(int(std::ceil((Division(threshold)-start)/step)), 0, length);
    };
    const int first = split_at(boundary);
    const int second = std::abs(final-initial) == 2 ? split_at(boundary+direction) : length;
    return {first, second};
}

inline void warp_fast_row(const uint16_t* input, uint16_t* output, int width, int height,
                          int stride, int x, int y, int length, Displacement offset,
                          Displacement step, const CubicTable& table) {
    // The original row dispatcher splits in float vertically and double horizontally.
    const auto ys = row_splits<float>(offset.y, step.y, length);
    int row_begin = 0;
    for (int row_end : {ys.first, ys.second, length}) {
        if (row_end <= row_begin) continue;
        const int iy = y + int(std::floor(offset.y));
        const auto xs = row_splits<double>(offset.x, step.x, row_end-row_begin);
        auto segment_offset = offset;
        int begin = 0;
        for (int end : {xs.first, xs.second, row_end-row_begin}) {
            if (end <= begin) continue;
            const int start = x + row_begin + begin;
            const int ix = start + int(std::floor(segment_offset.x));
            const auto initial_phase = [](float value, float delta) {
                const float fraction = value - std::floor(value);
                return fraction == 0.f && delta < 0.f ? 1.f : fraction;
            };
            Displacement fraction = {initial_phase(segment_offset.x, step.x),
                                     initial_phase(segment_offset.y, step.y)};
            const int size = end-begin;
            int i = 0;
            const auto sample = [&](int p, Displacement phase) {
                sample_cubic_phase(input, width, height, stride, ix+p, iy,
                                   phase.x, phase.y, table, output+4*(row_begin+begin+p));
            };
            for (; i+4 <= size; i += 4) {
                fraction = {std::clamp(fraction.x, 0.f, 1.f),
                            std::clamp(fraction.y, 0.f, 1.f)};
                for (int lane = 0; lane < 4; ++lane) sample(i+lane, fraction+step*float(lane));
                fraction = fraction+step*4.f;
            }
            for (; i < size; ++i) {
                fraction = {std::clamp(fraction.x, 0.f, 1.f),
                            std::clamp(fraction.y, 0.f, 1.f)};
                sample(i, fraction);
                fraction = fraction+step;
            }
            segment_offset = segment_offset+step*float(size);
            begin = end;
        }
        offset = offset+step*float(row_end-row_begin);
        row_begin = row_end;
    }
}

inline void warp_cubic_block(const uint16_t* input, uint16_t* output, int width, int height,
                             int input_stride, int output_stride, int x, int y, int block,
                             const double* inverse, const CubicTable& table) {
    const float inverse_block = 1.f / block;
    auto left = projective_corner(inverse, x, y);
    auto right = projective_corner(inverse, x+block, y);
    const auto down_left = (projective_corner(inverse, x, y+block) - left) * inverse_block;
    const auto down_right = (projective_corner(inverse, x+block, y+block) - right) * inverse_block;
    const int end_x = std::min(x+block, width);
    const int end_y = std::min(y+block, height);
    for (int dy = y; dy < end_y; ++dy) {
        auto* destination = output + size_t(dy)*output_stride + 4*x;
        const auto step = (right - left) * inverse_block;
        const int length = end_x-x;
        const auto last = left + step*float(length-1);
        if (std::abs(std::floor(last.x)-std::floor(left.x)) <= 2 &&
            std::abs(std::floor(last.y)-std::floor(left.y)) <= 2) {
            warp_fast_row(input, destination, width, height, input_stride, x, dy,
                          length, left, step, table);
            left = left + down_left;
            right = right + down_right;
            continue;
        }
        auto offset = left;
        for (int dx = x; dx < end_x; ++dx) {
            sample_cubic(input, width, height, input_stride, offset.x + dx, offset.y + dy,
                          table, destination);
            destination += 4;
            offset = offset + step;
        }
        left = left + down_left;
        right = right + down_right;
    }
}

}  // namespace superraw
