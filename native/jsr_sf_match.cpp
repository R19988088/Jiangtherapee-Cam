#include <algorithm>
#include <array>
#include <cmath>
#include <cstdint>
#include <limits>
#include <thread>
#include <vector>

namespace {

using Bounds = std::array<int, 4>;
struct Plane {
    const int16_t* pixels;
    int height, width;
    int at(int y, int x) const { return pixels[y * width + x]; }
};
struct Surface {
    std::vector<uint32_t> sad;
    int width, height, x, y;
    uint32_t at(int sy, int sx) const { return sad[sy * width + sx]; }
};

int centerOut(int i) { return ((i + 1) / 2) * (i % 2 ? -1 : 1); }

template<bool Fractional>
uint32_t insideCost(const int16_t* reference, const int16_t* current, int stride, int sh, int sw,
                    int thinX, int thinY, int fx, int fy) {
    uint32_t sum = 0;
    for (int j = 0; j < sh; ++j) {
        const int16_t* row = current + j * thinY * stride;
        const int16_t* next = row + stride;
        const int16_t* samples = reference + j * sw;
        for (int i = 0; i < sw; ++i) {
            int pos = i * thinX;
            int value = row[pos];
            if constexpr (Fractional) {
                int a = ((value * (256 - fy) + next[pos] * fy + 16) >> 5) & 65535;
                int b = ((row[pos+1] * (256 - fy) + next[pos+1] * fy + 16) >> 5) & 65535;
                value = (a * (256 - fx) + b * fx + 1024) >> 11;
            }
            sum += std::abs(samples[i] - value);
        }
    }
    return sum;
}

Surface search(const int16_t* samples, Plane current, int x, int y, int tx, int ty, int sh, int sw,
               int thinX, int thinY, const Bounds& b, int points, int step) {
    Surface s{{}, (b[0] + b[2]) * points + 1, (b[1] + b[3]) * points + 1, 0, 0};
    s.sad.resize(size_t(s.width) * s.height);
    uint64_t best = 1ull << 32;
    int ox = b[0] * points, oy = b[1] * points;
    for (int row = 0; row <= 2 * std::max(b[1], b[3]) * points; ++row) {
        int ky = centerOut(row);
        if (ky < -oy || ky > b[3] * points) continue;
        int qy = (y + ty) * 256 - ky * step, iy = qy >> 8, fy = qy & 255;
        for (int col = 0; col <= 2 * std::max(b[0], b[2]) * points; ++col) {
            int kx = centerOut(col);
            if (kx < -ox || kx > b[2] * points) continue;
            int qx = (x + tx) * 256 - kx * step, ix = qx >> 8, fx = qx & 255;
            bool inside = iy >= 0 && ix >= 0 && iy + (sh - 1) * thinY + 1 < current.height &&
                          ix + (sw - 1) * thinX + 1 < current.width;
            uint32_t cost = 0;
            if (inside) {
                const int16_t* first = current.pixels + iy * current.width + ix;
                cost = fx || fy ? insideCost<true>(samples, first, current.width, sh, sw, thinX, thinY, fx, fy)
                                : insideCost<false>(samples, first, current.width, sh, sw, thinX, thinY, 0, 0);
            } else for (int j = 0; j < sh; ++j) {
                int sy = iy + j * thinY;
                int a0 = std::clamp(sy, 0, current.height - 1);
                int a1 = std::clamp(sy + 1, 0, current.height - 1);
                for (int i = 0; i < sw; ++i) {
                    int sx = ix + i * thinX;
                    int b0 = std::clamp(sx, 0, current.width - 1);
                    int value = current.at(a0, b0);
                    if (fx || fy) {
                        int b1 = std::clamp(sx + 1, 0, current.width - 1);
                        int a = ((value * (256 - fy) + current.at(a1, b0) * fy + 16) >> 5) & 65535;
                        int b = ((current.at(a0, b1) * (256 - fy) + current.at(a1, b1) * fy + 16) >> 5) & 65535;
                        value = (a * (256 - fx) + b * fx + 1024) >> 11;
                    }
                    cost += std::abs(samples[j * sw + i] - value);
                }
            }
            s.sad[(oy + ky) * s.width + ox + kx] = cost;
            if (cost < best) { best = cost; s.x = kx; s.y = ky; }
        }
    }
    return s;
}

struct Extrema { int count, span; float ratio; Bounds extent; };

Extrema extrema(const Surface& s, int bx, int by) {
    int count = 0, l = bx, r = bx, t = by, b = by;
    uint32_t first = UINT32_MAX, second = UINT32_MAX;
    for (int y = 1; y < s.height - 1; ++y) {
        for (int x = 1; x < s.width - 1; ++x) {
            uint32_t value = s.at(y, x);
            bool minimum = true;
            for (int j = y - 1; j <= y + 1; ++j)
                for (int i = x - 1; i <= x + 1; ++i) minimum &= s.at(j, i) >= value;
            if (!minimum) continue;
            ++count;
            if (value < first) { second = first; first = value; }
            else second = std::min(second, value);
            l = std::min(l, x); r = std::max(r, x);
            t = std::min(t, y); b = std::max(b, y);
        }
    }
    return {count, count ? std::max(r - l, b - t) : 99,
            first && second != UINT32_MAX ? float(second) / float(first) : 0.f,
            count ? Bounds{bx - l + 1, by - t + 1, r - bx + 1, b - by + 1} : Bounds{}};
}

float confidence(const Surface& s, int bx, int by) {
    int32_t center = s.at(by, bx), previous = center, oldRise = 0, curvature = 0;
    for (int r = 1; r <= std::min({5, (s.width - 1) / 2, (s.height - 1) / 2}); ++r) {
        uint32_t ring = UINT32_MAX;
        for (int y = std::max(0, by - r); y < std::min(s.height, by + r + 1); ++y)
            for (int x = std::max(0, bx - r); x < std::min(s.width, bx + r + 1); ++x)
                if (std::max(std::abs(y - by), std::abs(x - bx)) == r) ring = std::min(ring, s.at(y, x));
        int32_t rise = int32_t(ring - uint32_t(previous));
        if (r > 1) curvature += std::max(0, rise - oldRise);
        previous = ring; oldRise = rise;
    }
    return 100.f * (float(curvature) / float(std::max(center, 100)));
}

Bounds expand(Bounds b, const Surface& s, int points) {
    return {b[0] + (s.x == -b[0] * points), b[1] + (s.y == -b[1] * points),
            b[2] + (s.x == b[2] * points), b[3] + (s.y == b[3] * points)};
}

std::array<float, 2> nearCenter(const Surface& s, int ox, int oy, uint32_t rate) {
    uint32_t v = s.at(oy + s.y, ox + s.x), limit = v + std::max(10u, (v * rate) >> 10);
    uint32_t total = 0;
    int count = 0, sx = 0, sy = 0;
    for (int y = 0; y < s.height; ++y) {
        for (int x = 0; x < s.width; ++x) {
            uint32_t sad = s.at(y, x);
            total += sad;
            if (sad <= limit) { ++count; sx += x; sy += y; }
        }
    }
    if (!total || !count) return {0, 0};
    return {float(sx) / float(count) - float(ox), float(sy) / float(count) - float(oy)};
}
}

// Port of v19.2.1 stage1_bm_align.match_blocks. The caller owns each output array.
extern "C" __attribute__((visibility("default"))) int jsr_match_blocks(
        const int16_t* ref, const int16_t* cur, int height, int width, int64_t* history,
        int ny, int nx, int pairX, int pairY, const int64_t* geo, const int64_t* control,
        float* dx, float* dy, int32_t* minima, float* score, int32_t* span) {
    Plane reference{ref, height, width}, current{cur, height, width};
    int thinX = geo[6], thinY = geo[7];
    const int ip = control[1], fp = control[3], ir = control[0] / ip, fr = control[2] / fp;
    int sw = std::max(1, int(geo[2]) / thinX), sh = std::max(1, int(geo[3]) / thinY);
    int retries = control[4], clip = control[5];
    float ratioLimit = float(control[6]) / 16.f;
    auto match = [&](int index) {
        int x = geo[0] + index % nx * geo[4], y = geo[1] + index / nx * geo[5];
        int tx = history[2 * index] + pairX, ty = history[2 * index + 1] + pairY;
        std::vector<int16_t> samples(size_t(sh) * sw);
        for (int row = 0; row < sh; ++row) {
            int sy = std::min(height - 1, y + row * thinY);
            for (int col = 0; col < sw; ++col) {
                samples[row * sw + col] = reference.at(sy, std::min(width - 1, x + col * thinX));
            }
        }
        Bounds bounds{1, 1, 1, 1};
        Surface s;
        for (int attempt = 0; attempt <= retries; ++attempt) {
            s = search(samples.data(), current, x, y, tx, ty, sh, sw, thinX, thinY, bounds, ip, ir * 256);
            auto next = expand(bounds, s, ip);
            if (next == bounds || attempt == retries) break;
            bounds = next;
        }
        int ix = s.x, iy = s.y, hx = tx - ix * ir, hy = ty - iy * ir;
        history[2 * index] = hx;
        history[2 * index + 1] = hy;
        auto e = extrema(s, bounds[0] * ip + ix, bounds[1] * ip + iy);
        if (e.ratio > ratioLimit) e.extent = {1, 1, 1, 1};
        int size = *std::max_element(e.extent.begin(), e.extent.end());
        if ((e.count <= 0 || e.count > control[7] || size > control[8]) && e.ratio <= ratioLimit) {
            dx[index] = hx; dy[index] = hy; minima[index] = -99; score[index] = size * 100.f; span[index] = -1;
            return;
        }
        for (unsigned k = 0; k < bounds.size(); ++k) bounds[k] = std::clamp(e.extent[k], 1, clip);
        for (int attempt = 0; attempt < 2; ++attempt) {
            s = search(samples.data(), current, x, y, hx, hy, sh, sw, thinX, thinY, bounds, fp, fr * 4);
            auto next = expand(bounds, s, fp);
            if (next == bounds || attempt == 1) break;
            bounds = next;
        }
        int ox = bounds[0] * fp, oy = bounds[1] * fp;
        auto center = nearCenter(s, ox, oy, control[9]);
        e = extrema(s, ox + s.x, oy + s.y);
        float scale = float(fr) / 64.f;
        dx[index] = (float(hx) - float(s.x) * scale) + ((float(ix) + float(s.x) * .125f) - (float(ix) + center[0] * .125f));
        dy[index] = (float(hy) - float(s.y) * scale) + ((float(iy) + float(s.y) * .125f) - (float(iy) + center[1] * .125f));
        minima[index] = e.count;
        score[index] = confidence(s, ox + s.x, oy + s.y);
        span[index] = e.span;
    };
    int count = nx * ny;
    int workers = std::min({count, 6, int(std::max(1u, std::thread::hardware_concurrency()))});
    std::vector<std::thread> threads;
    auto range = [&](int lane) { for (int i = lane; i < count; i += workers) match(i); };
    for (int lane = 1; lane < workers; ++lane) threads.emplace_back(range, lane);
    range(0);
    for (auto& worker : threads) worker.join();
    return 0;
}
