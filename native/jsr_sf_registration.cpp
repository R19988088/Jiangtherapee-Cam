#include <algorithm>
#include <array>
#include <cstdint>
#include <cstdlib>
#include <thread>
#include <vector>
#if defined(__aarch64__)
#include <arm_neon.h>
#endif

namespace {
constexpr unsigned Levels = 16384;
constexpr int Kernel[4][4] = {{20,15,8,2}, {15,13,6,2}, {8,6,3,1}, {2,2,1,0}};

uint16_t smoothEdge(const std::array<const uint8_t*, 7>& rows, int x, int w) {
    unsigned total = 0;
    for (int dy = -3; dy <= 3; ++dy)
        for (int dx = -3; dx <= 3; ++dx)
            total += rows[dy+3][std::clamp(x+dx, 0, w-1)] * Kernel[std::abs(dy)][std::abs(dx)];
    return (total+8) >> 4;
}

#if defined(__aarch64__)
template<unsigned Y>
uint16x8_t smoothRowPair(uint16x8_t sum, const uint8_t* a, const uint8_t* b) {
    auto pair = [&](int dx) { return vaddl_u8(vld1_u8(a+dx), vld1_u8(b+dx)); };
    sum = vmlaq_n_u16(sum, pair(0), Kernel[Y][0]);
    sum = vmlaq_n_u16(sum, vaddq_u16(pair(-1), pair(1)), Kernel[Y][1]);
    sum = vmlaq_n_u16(sum, vaddq_u16(pair(-2), pair(2)), Kernel[Y][2]);
    if constexpr (Kernel[Y][3] != 0) sum = vmlaq_n_u16(sum, vaddq_u16(pair(-3), pair(3)), Kernel[Y][3]);
    return sum;
}

uint16x8_t smoothCenter(const uint8_t* p) {
    auto pair = [&](int dx) { return vaddl_u8(vld1_u8(p-dx), vld1_u8(p+dx)); };
    auto sum = vmull_u8(vld1_u8(p), vdup_n_u8(Kernel[0][0]));
    sum = vmlaq_n_u16(sum, pair(1), Kernel[0][1]);
    sum = vmlaq_n_u16(sum, pair(2), Kernel[0][2]);
    return vmlaq_n_u16(sum, pair(3), Kernel[0][3]);
}
#endif
} // namespace

extern "C" void jsr_registration_plane(const uint16_t* raw, int h, int w, const int32_t* gains,
                                       const int32_t* vst, uint16_t* dense) {
    std::array<std::array<uint16_t, Levels>, 4> phase;
    for (int c = 0; c < 4; ++c)
        for (unsigned code = 0; code < Levels; ++code)
            phase[c][code] = std::clamp(int(int16_t((int(code >> 2)*gains[c]) >> 8)), 0, 4095);
    std::array<uint8_t, 8192> encode;
    for (size_t i = 0; i < encode.size(); ++i) {
        auto k = std::min<size_t>(i, 4095);
        encode[i] = std::min((vst[k] + int((i-k) >> 4)) >> 4, 255);
    }
    constexpr int lanes = 4;
    auto process = [&](int lane) {
        // Compute the small overlap independently so each band can filter immediately.
        const int first = h*lane/lanes, end = h*(lane+1)/lanes;
        const int beginEncode = std::max(0, first-3), endEncode = std::min(h, end+3);
        std::vector<uint8_t> band(size_t(endEncode-beginEncode)*w);
        for (int y = beginEncode; y < endEncode; ++y) {
            const auto* p = raw + size_t(y)*w;
            const auto* q = y ? p-w : p;
            auto* target = band.data() + size_t(y-beginEncode)*w;
            const auto& a = phase[(y&1)*2];
            const auto& b = phase[(y&1)*2+1];
            const auto& c = phase[((y>0 ? y-1 : 0)&1)*2];
            const auto& d = phase[((y>0 ? y-1 : 0)&1)*2+1];
            unsigned prev = a[p[0]] + c[q[0]];
            for (int x = 0; x < w; x += 2) {
                unsigned even = a[p[x]] + c[q[x]], odd = b[p[x+1]] + d[q[x+1]];
                target[x] = encode[(prev+even) >> 1];
                target[x+1] = encode[(even+odd) >> 1];
                prev = odd;
            }
        }
        for (int y = first; y < end; ++y) {
            std::array<const uint8_t*, 7> rows;
            for (int j = 0; j < 7; ++j)
                rows[j] = band.data() + size_t(std::clamp(y+j-3, 0, h-1)-beginEncode)*w;
            uint16_t* output = dense + size_t(y)*w;
            int x = 0;
            for (; x < 3; ++x) output[x] = smoothEdge(rows, x, w);
            #if defined(__aarch64__)
            for (; x + 8 <= w-3; x += 8) {
                auto sum = smoothCenter(rows[3]+x);
                sum = smoothRowPair<1>(sum, rows[2]+x, rows[4]+x);
                sum = smoothRowPair<2>(sum, rows[1]+x, rows[5]+x);
                sum = smoothRowPair<3>(sum, rows[0]+x, rows[6]+x);
                vst1q_u16(output+x, vrshrq_n_u16(sum, 4));
            }
            #endif
            for (; x < w; ++x) output[x] = smoothEdge(rows, x, w);
        }
    };
    std::array<std::thread, lanes-1> workers;
    for (int i = 1; i < lanes; ++i) workers[i-1] = std::thread(process, i);
    process(0);
    for (auto& worker : workers) worker.join();
}
