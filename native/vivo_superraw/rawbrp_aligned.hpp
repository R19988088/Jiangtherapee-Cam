#pragma once

#include "rawbrp_log.hpp"
#include "rawbrp_merge.hpp"
#include "rawbrp_weights.hpp"

#include <stdexcept>

namespace superraw {

// RAWBRP's same-grid packed-CFA reduction. Each input must already be aligned
// to the reference grid and represented by four linear sensor samples per cell.
class AlignedMerge {
public:
    AlignedMerge(int width, int height, int white, const uint16_t* first,
                 float normalization)
        : width_(width), height_(height), white_(white),
          blocks_(checked_blocks(width, height, white, first, normalization)),
          first_normalization_(normalization), previous_normalization_(normalization),
          previous_(first, first + blocks_ * 4), fused_(blocks_ * 4) {
        const auto& lut = log_table();
        std::transform(previous_.begin(), previous_.end(), fused_.begin(),
                       [&](uint16_t sample) { return lut[sample]; });
    }

    // A normal transition selects the original shadow weight curve depending
    // on the mode bitfield. The optional flag bypasses the short-frame table.
    // An already-computed local-DR-loss mask may attenuate the generated weights.
    void append(const uint16_t* frame, float normalization, uint32_t mode,
                bool normal_transition, bool first_table_only,
                const uint8_t* local_dr_loss = nullptr) {
        if (!frame || !std::isfinite(normalization) || normalization <= 0) {
            throw std::invalid_argument("Invalid aligned RAWBRP frame");
        }
        const float ratio = previous_normalization_ / normalization;
        const float first_ratio = normalization / first_normalization_;
        if (!std::isfinite(ratio) || ratio <= 0 || !std::isfinite(first_ratio) ||
            first_ratio <= 0) {
            throw std::invalid_argument("Invalid RAWBRP exposure ratio");
        }
        const auto tables = exposure_tables(white_, ratio, mode, normal_transition);
        auto weights = exposure_weights(previous_.data(), frame, blocks_,
                                        tables, first_table_only);
        if (local_dr_loss) {
            attenuate_local_dr_loss(weights.data(), local_dr_loss, blocks_);
        }
        const int offset = int(std::fma(std::log(first_ratio), float(kLogScale), 0.5f));
        merge_log(fused_.data(), frame, weights.data(), log_table().data(),
                  offset, width_, height_);
        std::copy(frame, frame + blocks_ * 4, previous_.begin());
        previous_normalization_ = normalization;
    }

    const std::vector<uint16_t>& packed_log() const { return fused_; }

private:
    static size_t checked_blocks(int width, int height, int white,
                                 const uint16_t* first, float normalization) {
        if (width < 16 || height < 4 || white < 1 || white > 16383 || !first ||
            !std::isfinite(normalization) || normalization <= 0) {
            throw std::invalid_argument("Invalid aligned RAWBRP geometry");
        }
        return size_t(width) * height;
    }

    int width_, height_, white_;
    size_t blocks_;
    float first_normalization_, previous_normalization_;
    std::vector<uint16_t> previous_, fused_;
};

}  // namespace superraw
