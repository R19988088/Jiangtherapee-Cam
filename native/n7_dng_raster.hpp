#pragma once

#include <fcntl.h>
#include <unistd.h>

#include <algorithm>
#include <cerrno>
#include <cmath>
#include <cstdint>
#include <stdexcept>
#include <string>
#include <vector>

namespace n7 {
class DngRaster {
public:
    static constexpr unsigned Offset = 16384;
    static constexpr unsigned Black = 8192;
    static constexpr unsigned DefaultScale = 32768;
    static constexpr unsigned White = 65535;

    DngRaster(const std::string& path, unsigned width, unsigned height, unsigned scale = DefaultScale)
        : width(width), scale(scale), fd(open(path.c_str(), O_CREAT | O_TRUNC | O_WRONLY | O_CLOEXEC, 0600)) {
        if (fd < 0) throw std::runtime_error("Cannot open N7 DNG raster");
        if (ftruncate(fd, Offset + off_t(width) * height * 6) != 0) {
            close(fd);
            throw std::runtime_error("Cannot allocate N7 DNG raster");
        }
    }
    ~DngRaster() { close(fd); }
    DngRaster(const DngRaster&) = delete;
    DngRaster& operator=(const DngRaster&) = delete;

    void write(unsigned x, unsigned y, unsigned w, unsigned h, const std::vector<float>& rgb) {
        const size_t plane = size_t(w) * h;
        row.resize(size_t(w) * 3);
        for (unsigned dy = 0; dy < h; ++dy) {
            for (unsigned dx = 0; dx < w; ++dx) {
                const size_t site = size_t(dy) * w + dx;
                for (unsigned c = 0; c < 3; ++c) {
                    const float sample = rgb[c * plane + site];
                    if (!std::isfinite(sample)) throw std::runtime_error("Non-finite N7 DNG sample");
                    const float code = Black + scale * sample;
                    clipped += code < 0.f || code > White;
                    row[3 * dx + c] = static_cast<uint16_t>(std::clamp(code, 0.f, float(White)) + .5f);
                }
            }
            off_t at = Offset + (off_t(y + dy) * width + x) * 6;
            auto* data = reinterpret_cast<const char*>(row.data());
            size_t remaining = row.size() * sizeof(uint16_t);
            while (remaining) {
                const ssize_t done = pwrite(fd, data, remaining, at);
                if (done < 0 && errno == EINTR) continue;
                if (done <= 0) throw std::runtime_error("Cannot write N7 DNG strip");
                data += done;
                at += done;
                remaining -= done;
            }
        }
    }

    uint64_t clipped = 0;

private:
    unsigned width;
    unsigned scale;
    int fd;
    std::vector<uint16_t> row;
};
}
