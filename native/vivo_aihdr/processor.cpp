#include "processor.hpp"
#include "exposure_gain.hpp"
#include "graph.hpp"
#include "vst.hpp"
#include "../vivo_superraw/rawbrp_aligned.hpp"
#include "../vivo_superraw/rawbrp_sampling.hpp"

#include <opencv2/calib3d.hpp>
#include <opencv2/video/tracking.hpp>

#include <mutex>

extern "C" void jsr_registration_plane(const uint16_t*, int, int, const int32_t*, const int32_t*, uint16_t*);

namespace aihdr {
namespace {
constexpr int White = Brpx::White;
constexpr int Tile = 544;
constexpr int Halo = 16;
constexpr int Step = Tile - 2 * Halo;

cv::Mat read_raw(const std::string& path, cv::Size size) {
    std::ifstream file(path, std::ios::binary);
    cv::Mat image(size, CV_16UC1);
    require(bool(file.read(reinterpret_cast<char*>(image.data), image.total()*2)) && file.peek() == EOF,
            "Invalid RAW byte count for " + path);
    double peak;
    cv::minMaxLoc(image, nullptr, &peak);
    require(peak <= White, "Expected normalized unsigned 14-bit Bayer input");
    return image;
}

cv::Mat gamma_gray(const cv::Mat& gray) {
    std::array<uint8_t,256> gamma{};
    for (size_t i = 0; i < gamma.size(); ++i) gamma[i] = std::round(std::pow(i/255.f, 1.f/2.2f)*255);
    cv::Mat result;
    cv::LUT(gray, cv::Mat(1, 256, CV_8UC1, gamma.data()), result);
    return result;
}

cv::Mat registration_guide(const cv::Mat& raw) {
    // Decimate four sensor samples at once so all Bayer phases remain intact.
    cv::Mat small((raw.rows/4)*2, (raw.cols/4)*2, CV_16UC1);
    for (int y = 0; y < small.rows; ++y) {
        auto dest = small.ptr<uint16_t>(y);
        const auto source = raw.ptr<uint16_t>((y/2)*4+y%2);
        for (int x = 0; x < small.cols; ++x) dest[x] = source[(x/2)*4+x%2];
    }
    constexpr int32_t phase_gain[] = {256,256,256,256};
    std::array<int32_t,4096> vst;
    for (size_t i = 0; i < vst.size(); ++i) vst[i] = std::round(4080.f*std::sqrt(i/4095.f));
    cv::Mat dense(small.size(), CV_16UC1), guide;
    jsr_registration_plane(small.ptr<uint16_t>(), small.rows, small.cols, phase_gain, vst.data(), dense.ptr<uint16_t>());
    cv::resize(dense, guide, cv::Size(small.cols/2, small.rows/2), 0, 0, cv::INTER_AREA);
    guide.convertTo(guide, CV_8UC1, 1./16);
    return guide;
}

cv::Matx33d estimate(const cv::Mat& reference, const cv::Mat& match, cv::Size full, bool cross) {
    cv::Mat support;
    cv::inRange(reference, 8, cross ? 238 : 255, support);
    std::vector<cv::Point2f> points, found, back, src, dst;
    cv::goodFeaturesToTrack(reference, points, 900, .006, 8, support);
    const auto identity = cv::Matx33d::eye();
    if (points.size() < 5) return identity;
    std::vector<uint8_t> forward, backward;
    auto criteria = cv::TermCriteria(cv::TermCriteria::COUNT | cv::TermCriteria::EPS, 20, .01);
    cv::calcOpticalFlowPyrLK(reference, match, points, found, forward, cv::noArray(), {19,19}, 3, criteria);
    cv::calcOpticalFlowPyrLK(match, reference, found, back, backward, cv::noArray(), {19,19}, 3, criteria);
    for (size_t i = 0; i < points.size(); ++i) {
        if (forward[i] && backward[i] && cv::norm(points[i]-back[i]) < .8) {
            src.push_back(points[i]);
            dst.push_back(found[i]);
        }
    }
    if (src.size() < 5) return identity;
    cv::Mat inliers, model = cv::findHomography(src, dst, cv::RANSAC, 3., inliers, 100, .995);
    if (model.empty() || cv::countNonZero(inliers) < std::max(5, int(src.size()/3))) return identity;
    cv::Matx33d matrix;
    std::memcpy(matrix.val, model.ptr<double>(), sizeof(matrix.val));
    const double w = reference.cols-1, h = reference.rows-1;
    for (auto point : {cv::Vec3d(0,0,1), cv::Vec3d(w,0,1), cv::Vec3d(0,h,1), cv::Vec3d(w,h,1)}) {
        auto warped = matrix*point;
        if (!std::isfinite(warped[2]) || warped[2] < .5 ||
            std::max(std::abs(warped[0]/warped[2]-point[0]), std::abs(warped[1]/warped[2]-point[1]))
                > .15*std::min(w,h)) return identity;
    }
    const double sx = double(full.width)/reference.cols, sy = double(full.height)/reference.rows;
    const cv::Matx33d scale(sx,0,(sx-1)/2, 0,sy,(sy-1)/2, 0,0,1);
    matrix = scale*matrix*scale.inv();
    return matrix * (1. / matrix(2,2));
}

struct Timings {
    double raw_read = 0, registration = 0, packing = 0, model = 0, stitching = 0, cross = 0, merge = 0, output = 0, preview = 0;
    int tiles = 0;
};

struct TileAxis {
    int origin, crop, destination, length;
};

std::vector<TileAxis> tile_axis(int extent) {
    std::vector<TileAxis> result;
    if (extent <= Tile) {
        // Small synthetic inputs need padding because the model requires a full tile.
        constexpr int small_halo = 32;
        constexpr int small_step = Tile - 2 * small_halo;
        for (int output = 0; output < extent; output += small_step)
            result.push_back({output - small_halo, small_halo, output,
                              std::min(small_step, extent - output)});
        return result;
    }
    const int count = (extent - 2 * Halo - 1) / Step + 1;
    for (int tile = 0; tile < count; ++tile) {
        int origin = tile * Step;
        int crop = tile == 0 ? 0 : Halo;
        int length = tile == 0 ? Tile - Halo : Step;
        if (tile == count - 1) {
            origin = extent - Tile;
            length = extent - tile * Step - Halo;
            crop = Tile - length;
        }
        result.push_back({origin, crop, origin + crop, length});
    }
    return result;
}

cv::Mat infer(adreno::Graph& model, const std::vector<cv::Mat>& frames, const Request& request,
              const Group& group, float norm, Timings& time) {
    const int w = request.width, h = request.height;
    const float a = std::isnan(group.shot_noise) ? request.shot_noise : group.shot_noise;
    const float v = std::isnan(group.read_variance) ? request.read_variance : group.read_variance;
    require(std::isfinite(a) && a > 0 && std::isfinite(v) && v >= 0, "Invalid exposure-group noise");
    const auto noise = nr_noise(a, v);
    std::array<uint16_t,White+1> encode{};
    std::vector<uint16_t> decode(65536);
    for (int i = 0; i <= White; ++i) {
        // Map the portable black-to-white range onto the firmware's NR grid.
        const float signal = std::round(float(i) * nr_signal_range) / White;
        encode[i] = vst_encode(signal, noise, norm);
    }
    for (int i = 0; i < 65536; ++i)
        decode[i] = vst_decode_rgb(uint16_t(i), noise, norm, model.scale, model.zero_point, White);
    const auto orientation = BayerOrientation::from_cfa(request.cfa);
    cv::Mat image(h,w,CV_16UC3);
    const auto horizontal = tile_axis(w);
    const auto vertical = tile_axis(h);
    for (const auto& y : vertical) for (const auto& x : horizontal) {
        const auto pack_start = Clock::now();
        model.pack_bayer(frames, orientation, encode, x.origin, y.origin);
        time.packing += seconds(pack_start);
        auto t = Clock::now();
        const auto output = model.execute();
        time.model += seconds(t);
        t = Clock::now();
        cv::parallel_for_(cv::Range(0,y.length), [&](const cv::Range& range) {
            for (int i = range.start; i < range.end; ++i) {
                auto destination = image.ptr<uint16_t>(y.destination+i)+3*x.destination;
                const auto source = output.data()+size_t(orientation.y(i+y.crop,Tile))*Tile*3;
                const int start = orientation.x(x.crop,Tile);
                const int step = orientation.flip_x ? -3 : 3;
                for (int j = 0; j < x.length; ++j) {
                    const auto pixel = source + start*3+j*step;
                    for (int c = 0; c < 3; ++c) destination[3*j+c] = decode[pixel[c]];
                }
            }
        }, 8);
        time.stitching += seconds(t);
        ++time.tiles;
    }
    return image;
}

void apply_wb(cv::Mat& frame, const cv::Vec3f& wb) {
    if (wb == cv::Vec3f(1,1,1)) return;
    cv::parallel_for_(cv::Range(0,frame.rows), [&](const cv::Range& range) {
        for (int y = range.start; y < range.end; ++y) {
            auto row = frame.ptr<cv::Vec3w>(y);
            for (int x = 0; x < frame.cols; ++x)
                for (int c = 0; c < 3; ++c) row[x][c] = std::min(float(White), row[x][c]*wb[c]);
        }
    });
}

cv::Mat sample_green(const cv::Mat& rgb) {
    cv::Mat green((rgb.rows+3)/4,(rgb.cols+3)/4,CV_16UC1);
    for (int y = 0; y < green.rows; ++y) {
        const auto p = rgb.ptr<cv::Vec3w>(4*y);
        auto g = green.ptr<uint16_t>(y);
        for (int x = 0; x < green.cols; ++x) g[x] = p[4*x][1];
    }
    return green;
}

Brpx::Buffer align_exposure(Brpx& brpx, const Brpx::Buffer& anchor, const cv::Mat& candidate, float ratio) {
    const cv::Size full = candidate.size(), size(full.width/4,full.height/4);
    auto candidate_device = brpx.upload(candidate);
    auto g0 = brpx.grayscale(anchor,full,1), g1 = brpx.grayscale(candidate_device,full,ratio);
    auto matrix = estimate(gamma_gray(g0), gamma_gray(g1), full, true);
    auto aligned = brpx.warp(std::move(candidate_device),full,matrix);
    g1 = brpx.grayscale(aligned,full,ratio);
    cv::Mat a, b, flow;
    cv::resize(g0,a,size,0,0,cv::INTER_AREA);
    cv::resize(g1,b,size,0,0,cv::INTER_AREA);
    cv::DISOpticalFlow::create(cv::DISOpticalFlow::PRESET_MEDIUM)->calc(gamma_gray(a),gamma_gray(b),flow);
    require(cv::checkRange(flow), "DIS returned invalid flow");
    int patches = 0;
    float motion = 0;
    auto repaired = brpx.repair(anchor,std::move(aligned),full,g0,g1,flow,ratio,patches,motion);
    return repaired;
}

float write_mosaic(const cv::Mat& log, const Request& request, const std::vector<float>& inverse) {
    float peak = 1;
    for (int y = 0; y < log.rows; ++y) {
        const auto row = log.ptr<cv::Vec3w>(y);
        for (int x = 0; x < log.cols; ++x)
            for (int c = 0; c < 3; ++c) peak = std::max(peak, inverse[row[x][c]] / request.white_balance[c]);
    }
    std::array<int,4> colors{};
    for (int i = 0; i < 4; ++i) colors[i] = std::string("RGB").find(request.cfa[i]);
    cv::Mat mosaic(log.size(),CV_16UC1);
    cv::parallel_for_(cv::Range(0,log.rows), [&](const cv::Range& range) {
        for (int y = range.start; y < range.end; ++y) {
            const auto row = log.ptr<cv::Vec3w>(y);
            auto out = mosaic.ptr<uint16_t>(y);
            for (int x = 0; x < log.cols; ++x) {
                int color = colors[(y%2)*2+x%2];
                out[x] = std::nearbyint(std::clamp((inverse[row[x][color]] / request.white_balance[color])*(White/peak),
                                                   0.f,float(White)));
            }
        }
    });
    std::ofstream file(request.output, std::ios::binary | std::ios::trunc);
    require(bool(file.write(reinterpret_cast<const char*>(mosaic.data), mosaic.total()*2)), "Write linear Bayer");
    return peak;
}

std::array<float,108> coefficients(const std::string& cfa) {
    std::array<float,108> table{};
    for (int phase = 0; phase < 4; ++phase) for (int color = 0; color < 3; ++color) {
        int best = 8, weight = 0;
        auto channel = "RGB"[color];
        auto index = [&](int y, int x) { return 2*((phase/2+y+2)%2)+(phase%2+x+2)%2; };
        for (int y = -1; y <= 1; ++y) for (int x = -1; x <= 1; ++x)
            if (cfa[index(y,x)] == channel) best = std::min(best,y*y+x*x);
        for (int y = -1; y <= 1; ++y) for (int x = -1; x <= 1; ++x)
            if (y*y+x*x == best && cfa[index(y,x)] == channel) ++weight;
        for (int y = -1; y <= 1; ++y) for (int x = -1; x <= 1; ++x)
            if (y*y+x*x == best && cfa[index(y,x)] == channel) table[phase*27+color*9+(y+1)*3+x+1] = 1.f/weight;
    }
    return table;
}

}  // namespace

Result merge(const std::string& assets, Request request) {
    const auto start = Clock::now();
    require(request.width >= 128 && request.height >= 128 && !(request.width % 2 || request.height % 2) &&
            uint64_t(request.height) * request.width <= 30000000, "Invalid Bayer dimensions");
    require(request.cfa == "RGGB" || request.cfa == "BGGR" || request.cfa == "GRBG" || request.cfa == "GBRG",
            "Invalid Bayer pattern");
    require(std::isfinite(request.shot_noise) && std::isfinite(request.read_variance) &&
            request.shot_noise > 0 && request.read_variance >= 0, "Invalid noise coefficients");
    for (float gain : request.white_balance.val) {
        require(std::isfinite(gain) && gain > 0, "Invalid white balance");
    }
    request.white_balance *= 1.f / request.white_balance[1];
    for (float gain : request.white_balance.val) require(std::isfinite(gain) && gain > 0, "Invalid white balance");
    require(!request.groups.empty() && request.groups.size() <= 3, "Invalid exposure group count");
    bool sf = false, mf = false;
    float previous = INFINITY;
    VstNoise base_noise{INFINITY, 0.f};
    for (const auto& group : request.groups) {
        require(group.exposure > 0 && group.exposure < previous && !group.inputs.empty() &&
                group.inputs.size() <= 4 && std::isfinite(group.exposure_seconds) &&
                group.exposure_seconds >= 0.f, "Invalid exposure group");
        previous = group.exposure;
        const float shot = std::isnan(group.shot_noise) ? request.shot_noise : group.shot_noise;
        const float variance = std::isnan(group.read_variance) ? request.read_variance : group.read_variance;
        require(std::isfinite(shot) && shot > 0 && std::isfinite(variance) && variance >= 0,
                "Invalid exposure-group noise");
        if (shot < base_noise.shot) base_noise = {shot, variance};
        sf |= group.inputs.size() == 1;
        mf |= group.inputs.size() > 1;
    }

    // Reuse the lowest-noise capture group as the portable base-ISO calibration.
    const float norm = vst_norm(nr_noise(base_noise.shot, base_noise.variance));
    require(std::isfinite(norm) && norm > 0, "Invalid NR normalization");

    // OpenCV's thread setting is process-wide. Serialize this runner's calls.
    static std::mutex runner_mutex;
    std::lock_guard<std::mutex> lock(runner_mutex);
    const int prior_threads = cv::getNumThreads();
    struct RestoreThreads {
        int value;
        ~RestoreThreads() { cv::setNumThreads(value); }
    } restore{prior_threads};
    cv::setNumThreads(4);
    Brpx gpu;
    gpu.build(assets + "/hdr_156210_exact_blur.cl", {"demosaicFromUpackRaw", "blurDiff", "sobel",
              "getCoarseMotion", "adaptiveErosion", "adaptiveDilationGuide", "blur", "warpFromFlowWithMotion",
              "patchMatch_calcBox", "patchMatch_propagation", "patchMatch_reconstruction", "patchMatch_fillwarp",
              "rebuildmat", "getfusionmaskFromTwo", "getfusionmaskFromThree", "mergeEv0", "mergeEv0N", "mergeEv0NM"});
    gpu.build(assets + "/libvivo_rawbrpx_align-24dcc8.cl", {"warpLRgb"});
    gpu.build(assets + "/mobile.cl", {"warpCfa", "grayRgb"});
    gpu.build(assets + "/model.cl", {"convolution", "join_activations"});
    std::unique_ptr<adreno::Graph> single, multi;
    if (sf) single = std::make_unique<adreno::Graph>(gpu, assets + "/sf.brpx");
    if (mf) multi = std::make_unique<adreno::Graph>(gpu, assets + "/mf.brpx");
    Timings time;
    const cv::Size size(request.width,request.height);
    std::vector<Brpx::Buffer> aligned;
    std::vector<float> gains{1.f};
    Brpx::Buffer bayer_reference(nullptr,nullptr);
    cv::Mat previous_green;
    for (size_t index = 0; index < request.groups.size(); ++index) {
        const auto& group = request.groups[index];
        auto t = Clock::now();
        auto first = read_raw(group.inputs[0],size);
        time.raw_read += seconds(t);
        if (index == 0 && request.groups.size() > 1) {
            auto rgb = gpu.demosaic(first,coefficients(request.cfa));
            previous_green = sample_green(rgb);
            apply_wb(rgb,request.white_balance);
            bayer_reference = gpu.upload(rgb);
        }
        std::vector<cv::Mat> frames{first};
        if (group.inputs.size() > 1) {
            t = Clock::now();
            auto base = registration_guide(first);
            time.registration += seconds(t);
            for (size_t j = 1; j < group.inputs.size(); ++j) {
                t = Clock::now();
                auto candidate = read_raw(group.inputs[j], size);
                time.raw_read += seconds(t);
                t = Clock::now();
                auto transform = estimate(base,registration_guide(candidate),size,false);
                frames.push_back(gpu.warp_cfa(candidate, transform));
                time.registration += seconds(t);
            }
        }
        auto rgb = infer(*(frames.size() == 1 ? single : multi), frames, request, group, norm, time);
        frames.clear();
        first.release();
        if (index > 0) {
            t = Clock::now();
            auto green = sample_green(rgb);
            const float nominal = request.groups[0].exposure/group.exposure;
            if (group.exposure_seconds < .3f) {
                const float refined = gain_from_green(previous_green.ptr<uint16_t>(), green.ptr<uint16_t>(),
                                                      green.total(), nominal/gains.back(), Brpx::InverseWhite);
                gains.push_back(gains.back()*refined);
            } else {
                gains.push_back(nominal);
            }
            const float gain = gains[index]/gains[index-1];
            previous_green = std::move(green);
            apply_wb(rgb,request.white_balance);
            aligned.emplace_back(align_exposure(gpu,index == 1 ? bayer_reference : aligned.back(),rgb,gain));
            if (index == 1) bayer_reference.reset();
            time.cross += seconds(t);
        } else {
            apply_wb(rgb,request.white_balance);
            aligned.emplace_back(gpu.upload(rgb));
        }
    }
    auto t = Clock::now();
    auto log = gpu.merge(aligned,size,gains);
    aligned.clear();
    time.merge = seconds(t);
    t = Clock::now();
    std::vector<float> inverse(65536);
    for (size_t i = 0; i < inverse.size(); ++i) inverse[i] = std::exp(i/1024.f)/White;
    float white = write_mosaic(log,request,inverse);
    time.output = seconds(t);
    return {white, seconds(start), time.model, time.tiles};
}

namespace {

cv::Mat pack_bayer(const cv::Mat& raw) {
    cv::Mat packed(raw.rows/2, raw.cols/2, CV_16UC4);
    cv::parallel_for_(cv::Range(0, packed.rows), [&](const cv::Range& range) {
        for (int y = range.start; y < range.end; ++y) {
            superraw::pack_bayer_row(raw.ptr<uint16_t>(2*y), raw.ptr<uint16_t>(2*y+1),
                                    packed.ptr<uint16_t>(y), packed.cols);
        }
    });
    return packed;
}

cv::Mat normalized_guide(const cv::Mat& raw, float exposure) {
    cv::Mat normalized;
    raw.convertTo(normalized, CV_16U, 1.f/exposure);
    cv::min(normalized, .85*White, normalized);
    return registration_guide(normalized);
}

cv::Mat warp_packed(const cv::Mat& source, const cv::Matx33d& transform,
                    const superraw::CubicTable& cubic) {
    if (transform == cv::Matx33d::eye()) return source;
    cv::Mat result(source.size(), source.type());
    const auto* pixels = source.ptr<uint16_t>();
    auto* output = result.ptr<uint16_t>();
    const int source_stride = int(source.step1()), output_stride = int(result.step1());
    const int block = superraw::projective_block_size(source.cols, source.rows);
    const int columns = (source.cols + block - 1) / block;
    const int rows = (source.rows + block - 1) / block;
    cv::parallel_for_(cv::Range(0, columns * rows), [&](const cv::Range& range) {
        for (int tile = range.start; tile < range.end; ++tile) {
            const int x = (tile % columns) * block, y = (tile / columns) * block;
            superraw::warp_cubic_block(pixels, output, source.cols, source.rows, source_stride,
                                      output_stride, x, y, block, transform.val, cubic);
        }
    });
    return result;
}

// Portable overlap confidence until the original local-DR-loss producer is
// translated. Only unsaturated measurements can establish inconsistency.
cv::Mat portable_loss(const cv::Mat& previous, const cv::Mat& next, float ratio) {
    cv::Mat loss(previous.size(), CV_8U);
    cv::parallel_for_(cv::Range(0, previous.rows), [&](const cv::Range& range) {
        for (int y = range.start; y < range.end; ++y) {
            const auto* a = previous.ptr<cv::Vec4w>(y);
            const auto* b = next.ptr<cv::Vec4w>(y);
            auto* mask = loss.ptr<uint8_t>(y);
            for (int x = 0; x < previous.cols; ++x) {
                bool conflict = false;
                for (int c = 0; c < 4; ++c) {
                    const float expected = float(a[x][c])*ratio;
                    const float observed = float(b[x][c]);
                    const float tolerance = 36.f + .025f*std::max(expected,observed)
                                            + 3.f*std::sqrt(std::max(expected,observed));
                    if (a[x][c] < .9f*White && observed < .9f*White &&
                        std::abs(expected-observed) > tolerance) conflict = true;
                }
                mask[x] = conflict ? 255 : 0;
            }
        }
    });
    cv::dilate(loss, loss, cv::getStructuringElement(cv::MORPH_RECT, {5,5}));
    return loss;
}

float write_packed_linear(const std::vector<uint16_t>& packed, const Request& request) {
    const auto& inverse = superraw::inverse_log_table();
    const uint16_t maximum = *std::max_element(packed.begin(), packed.end());
    require(maximum < inverse.size(), "RAWBRP log output exceeds inverse-table domain");
    const uint32_t peak = std::max(uint32_t(White), inverse[maximum]);
    const float scale = float(White)/peak;
    std::vector<uint16_t> lut(size_t(maximum)+1);
    for (size_t code = 0; code < lut.size(); ++code) {
        lut[code] = uint16_t(std::min(float(White), std::round(inverse[code]*scale)));
    }
    cv::Mat mosaic(request.height, request.width, CV_16U);
    cv::parallel_for_(cv::Range(0, request.height/2), [&](const cv::Range& range) {
        for (int y = range.start; y < range.end; ++y) {
            const auto* input = packed.data() + size_t(y)*request.width*2;
            auto* top = mosaic.ptr<uint16_t>(2*y);
            auto* bottom = mosaic.ptr<uint16_t>(2*y+1);
            for (int x = 0; x < request.width/2; ++x) {
                top[2*x] = lut[input[4*x]];
                top[2*x+1] = lut[input[4*x+1]];
                bottom[2*x] = lut[input[4*x+2]];
                bottom[2*x+1] = lut[input[4*x+3]];
            }
        }
    });
    std::ofstream file(request.output, std::ios::binary | std::ios::trunc);
    require(bool(file.write(reinterpret_cast<const char*>(mosaic.data), mosaic.total()*2)),
            "Cannot write RAWBRP linear CFA");
    return float(peak)/White;
}

}  // namespace

Result merge_superraw(const std::string& assets, Request request) {
    const auto start = Clock::now();
    require(request.width >= 128 && request.height >= 128 && !(request.width%2 || request.height%2)
            && uint64_t(request.height)*request.width <= 30000000, "Invalid RAWBRP dimensions");
    require(!request.groups.empty() && request.groups.size() <= 3, "Invalid RAWBRP group count");
    require(request.groups.front().exposure == 1.f, "RAWBRP reference exposure must be one");
    float previous_exposure = INFINITY;
    for (const auto& group : request.groups) {
        require(std::isfinite(group.exposure) && group.exposure >= 1.f/128 &&
                group.exposure < previous_exposure && group.inputs.size() == 1,
                "RAWBRP requires one frame per descending exposure group");
        previous_exposure = group.exposure;
    }
    superraw::CubicTable cubic;
    std::ifstream coefficients(assets+"/legacy-cubic-table.bin", std::ios::binary);
    require(bool(coefficients.read(reinterpret_cast<char*>(cubic.data()), sizeof(cubic))) &&
            coefficients.peek() == EOF, "Invalid RAWBRP cubic table");
    const cv::Size size(request.width, request.height);
    auto reference = read_raw(request.groups[0].inputs[0], size);
    auto reference_guide = normalized_guide(reference, 1.f);
    auto previous = pack_bayer(reference);
    reference.release();
    superraw::AlignedMerge merge(previous.cols, previous.rows, White, previous.ptr<uint16_t>(), 1.f);
    previous_exposure = 1.f;
    for (size_t i = 1; i < request.groups.size(); ++i) {
        const auto& group = request.groups[i];
        auto next = read_raw(group.inputs[0], size);
        auto matrix = estimate(reference_guide, normalized_guide(next, group.exposure),
                               previous.size(), true);
        auto aligned = warp_packed(pack_bayer(next), matrix, cubic);
        next.release();
        const auto loss = portable_loss(previous, aligned, group.exposure/previous_exposure);
        merge.append(aligned.ptr<uint16_t>(), 1.f/group.exposure, 0, false, false, loss.ptr<uint8_t>());
        previous = std::move(aligned);
        previous_exposure = group.exposure;
    }
    const float white = write_packed_linear(merge.packed_log(), request);
    return {white, seconds(start), 0, 0};
}

}  // namespace aihdr
