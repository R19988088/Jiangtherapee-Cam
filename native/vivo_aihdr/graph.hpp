#pragma once

#include "brpx.hpp"
#include "bayer_tensor.hpp"

namespace aihdr::adreno {
using aihdr::Brpx;
using aihdr::Clock;
using aihdr::require;
using aihdr::seconds;

struct Shape {
    int height, width, channels;
    size_t samples() const { return size_t(height) * width * channels; }
    int groups() const { return (channels + 3) / 4; }
    size_t words() const { return size_t(height) * width * groups() * 2; }
};

struct Parent {
    int index, depth_to_space, count;
};

struct Layer {
    int kernel, stride, padding;
    Shape source, output;
    std::vector<Parent> parents;
    Brpx::Buffer weights, params;
};

template<class T>
void read_exact(std::istream& file, T* data, size_t count) {
    require(bool(file.read(reinterpret_cast<char*>(data), count * sizeof(T))), "Truncated model or tensor");
}

template<class T>
std::vector<T> read_vector(std::istream& file, size_t count) {
    std::vector<T> result(count);
    read_exact(file, result.data(), count);
    return result;
}

inline int number(std::istream& file) {
    uint32_t value;
    read_exact(file, &value, 1);
    require(value <= 4096, "Model field out of range");
    return static_cast<int>(value);
}

inline Shape shape(std::istream& file) {
    Shape result{number(file), number(file), number(file)};
    require(result.height > 0 && result.height <= 544 && result.width > 0 && result.width <= 544 &&
            result.channels > 0 && result.channels <= 256, "Unsupported model tensor dimensions");
    return result;
}

class Graph {
public:
    Graph(Brpx& device, const std::string& filename) : device(device) {
        std::ifstream file(filename, std::ios::binary);
        char magic[8];
        read_exact(file, magic, sizeof(magic));
        require(std::string(magic, sizeof(magic)) == "BRPXCL02", "Invalid BRPX model");
        model_input = shape(file);
        require(model_input.height == 544 && model_input.width == 544 &&
                (model_input.channels == 3 || model_input.channels == 12), "Invalid model input");
        space_to_depth = number(file) != 0;
        depth_to_space = number(file) != 0;
        require(space_to_depth == (model_input.channels == 3) && depth_to_space == space_to_depth,
                "Invalid model rearrangement");
        read_exact(file, &scale, 1);
        uint32_t zero;
        read_exact(file, &zero, 1);
        require(std::isfinite(scale) && scale > 0 && zero <= 65535, "Invalid output quantization");
        zero_point = int(zero);
        const int count = number(file);
        require(count > 0 && count <= 64, "Invalid layer count");
        shapes.push_back(model_input);
        if (space_to_depth) shapes[0] = {model_input.height / 2, model_input.width / 2, model_input.channels * 4};
        last_use.resize(count + 1);
        for (int index = 1; index <= count; ++index) {
            (void)number(file);  // Original graph variant ID
            const int parents = number(file);
            const Shape src = shape(file), dst = shape(file);
            const int kernel = number(file), stride = number(file), pad = number(file);
            require((kernel == 1 || kernel == 3) && (stride == 1 || stride == 2) &&
                    pad == kernel / 2 && parents > 0 && parents <= 2 && src.channels % 4 == 0 && dst.width % 2 == 0 &&
                    dst.height == (src.height + 2 * pad - kernel) / stride + 1 &&
                    dst.width == (src.width + 2 * pad - kernel) / stride + 1, "Invalid convolution geometry");
            std::vector<Parent> connections;
            int groups = 0;
            for (int i = 0; i < parents; ++i) {
                const Parent parent{number(file), number(file), number(file)};
                require(parent.index < index && parent.depth_to_space <= 1 && parent.count > 0,
                        "Invalid parent");
                const Shape from = shapes[parent.index];
                const int factor = 1 + parent.depth_to_space;
                require(src.height == from.height * factor && src.width == from.width * factor &&
                        parent.count * 4 * factor * factor <= from.channels &&
                        (!parent.depth_to_space || from.channels % 16 == 0), "Invalid activation join");
                groups += parent.count;
                connections.push_back(parent);
                last_use[parent.index] = index;
            }
            require(groups == src.groups(), "Input group count mismatch");
            auto weights = read_vector<uint32_t>(file, size_t(kernel) * kernel * groups * dst.groups() * 4);
            auto params = read_vector<int32_t>(file, dst.groups() * 16);
            for (size_t i = 1; i < params.size(); i += 4) {
                require(params[i] >= 0 && params[i] < 32, "Invalid requantization shift");
            }
            layers.push_back({kernel, stride, pad, src, dst, std::move(connections),
                              device.buffer(weights.size() * 4, weights.data()),
                              device.buffer(params.size() * 4, params.data())});
            shapes.push_back(dst);
        }
        require(file.peek() == EOF, "Unexpected trailing model bytes");
        const auto final = shapes.back();
        const int factor = 1 + depth_to_space;
        require(final.height * factor == model_input.height && final.width * factor == model_input.width &&
                final.channels == 3 * factor * factor, "Invalid output shape");
        last_use.back() = count + 1;
        packed_input.resize(shapes[0].words());
    }

    int zero_point = 0;
    float scale = 0;

    void pack_bayer(const std::vector<cv::Mat>& frames, BayerOrientation orientation,
                    const std::array<uint16_t,Brpx::White+1>& encode, int left, int top) {
        const auto size = cv::Size(model_input.width, model_input.height);
        if (space_to_depth) pack_bayer_tensor<true>(frames, orientation, encode, left, top, size, packed_input);
        else pack_bayer_tensor<false>(frames, orientation, encode, left, top, size, packed_input);
    }
    std::vector<uint16_t> execute() {
        for (auto& buffer : scratch) buffer.used = false;
        std::vector<size_t> images;
        images.reserve(shapes.size());
        images.push_back(acquire(packed_input.size() * sizeof(uint32_t)));
        device.write(scratch[images[0]].buffer, packed_input.data(), packed_input.size() * sizeof(uint32_t));

        for (const auto& layer : layers) {
            const auto& a = layer.parents.front();
            const auto sa = shapes[a.index];
            const auto source = layer.source, output = layer.output;
            size_t src = images[a.index], joined = NoSlot;

            if (layer.parents.size() == 2 || a.depth_to_space || a.count != sa.groups()) {
                const auto& b = layer.parents.back();
                const auto sb = shapes[b.index];
                joined = acquire(source.words() * sizeof(uint32_t));
                device.call("join_activations", source.width * source.groups(), source.height,
                            scratch[src].buffer, scratch[images[b.index]].buffer, scratch[joined].buffer,
                            source.groups(), a.count, sa.width, sa.groups(), a.depth_to_space,
                            sb.width, sb.groups(), b.depth_to_space);
                src = joined;
            }

            const auto dst = acquire(output.words() * sizeof(uint32_t));
            device.call("convolution", output.width * output.groups() / 2, output.height,
                        scratch[src].buffer, layer.weights, layer.params, scratch[dst].buffer,
                        source.height, source.width, source.groups(), output.groups(),
                        output.width, layer.kernel, layer.stride, layer.padding);
            // The command queue is in order, so later dispatches may reuse this storage.
            if (joined != NoSlot) scratch[joined].used = false;
            for (const auto& parent : layer.parents) {
                if (last_use[parent.index] == int(images.size())) scratch[images[parent.index]].used = false;
            }
            images.push_back(dst);
        }

        const Shape final = shapes.back();
        const auto codes = device.read(scratch[images.back()].buffer,
                                       {final.width * final.groups(), final.height}, CV_32SC2);
        return unpack(codes.ptr<uint32_t>());
    }

private:
    struct ScratchBuffer {
        size_t bytes;
        bool used;
        Brpx::Buffer buffer;
    };
    static constexpr size_t NoSlot = size_t(-1);

    size_t acquire(size_t bytes) {
        size_t best = NoSlot;
        for (size_t index = 0; index < scratch.size(); ++index) {
            const auto& entry = scratch[index];
            if (!entry.used && entry.bytes >= bytes && (best == NoSlot || entry.bytes < scratch[best].bytes)) {
                best = index;
            }
        }
        if (best != NoSlot) {
            scratch[best].used = true;
            return best;
        }
        scratch.push_back({bytes, true, device.buffer(bytes)});
        return scratch.size() - 1;
    }

    std::vector<uint16_t> unpack(const uint32_t* codes) const {
        const Shape packed = shapes.back();
        std::vector<uint16_t> output(size_t(model_input.height) * model_input.width * 3);
        for (int y = 0; y < model_input.height; ++y) {
            for (int x = 0; x < model_input.width; ++x) {
                const int phase = depth_to_space ? (y % 2) * 2 + x % 2 : 0;
                const int factor = 1 + depth_to_space;
                const size_t pixel = (y / factor * packed.width + x / factor) * packed.groups();
                for (int c = 0; c < 3; ++c) {
                    const int channel = phase * 3 + c;
                    const size_t group = (pixel + channel / 4) * 2;
                    const int shift = (channel % 4) * 8;
                    const uint32_t lo = (codes[group] >> shift) & 255u;
                    const uint32_t hi = (codes[group + 1] >> shift) & 255u;
                    output[(y * model_input.width + x) * 3 + c] = uint16_t(lo | (hi << 8));
                }
            }
        }
        return output;
    }

    Brpx& device;
    Shape model_input{};
    bool space_to_depth, depth_to_space;
    std::vector<Shape> shapes;
    std::vector<uint32_t> packed_input;
    std::vector<int> last_use;
    std::vector<Layer> layers;
    std::vector<ScratchBuffer> scratch;
};

}
