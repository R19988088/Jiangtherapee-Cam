#include <webgpu/wgpu.h>
#include <fcntl.h>
#include <sys/mman.h>
#include <sys/stat.h>
#include <unistd.h>
#if defined(__ANDROID__)
#include <csignal>
#include <sys/prctl.h>
#endif

static WGPUFuture requestClassicDevice(WGPUAdapter adapter, const WGPUDeviceDescriptor* initial,
                                      WGPURequestDeviceCallbackInfo callback) {
    auto limits = WGPU_LIMITS_INIT;
    limits.maxStorageBuffersPerShaderStage = 11;
    limits.maxStorageBufferBindingSize = 128ull << 20;
    limits.maxBufferSize = 128ull << 20;
    auto descriptor = *initial;
    descriptor.requiredLimits = &limits;
    return wgpuAdapterRequestDevice(adapter, &descriptor, callback);
}

#define wgpuAdapterRequestDevice requestClassicDevice
#define K14_ANDROID_APP
#include "k14_runner.cpp"
#undef wgpuAdapterRequestDevice

template <size_t N>
WGPUBindGroupLayout bindingLayout(Gpu& gpu, const std::array<WGPUBufferBindingType, N>& types) {
    std::array<WGPUBindGroupLayoutEntry, N> entries;
    for (size_t i = 0; i < N; ++i) {
        entries[i] = WGPU_BIND_GROUP_LAYOUT_ENTRY_INIT;
        entries[i].binding = i;
        entries[i].visibility = WGPUShaderStage_Compute;
        entries[i].buffer.type = types[i];
    }
    auto desc = WGPU_BIND_GROUP_LAYOUT_DESCRIPTOR_INIT;
    desc.entryCount = N;
    desc.entries = entries.data();
    return wgpuDeviceCreateBindGroupLayout(gpu.device, &desc);
}

template <size_t N>
WGPUBindGroup bindBuffers(Gpu& gpu, WGPUBindGroupLayout layout, const std::array<WGPUBuffer, N>& buffers) {
    std::array<WGPUBindGroupEntry, N> entries;
    for (size_t i = 0; i < N; ++i) {
        entries[i] = WGPU_BIND_GROUP_ENTRY_INIT;
        entries[i].binding = i;
        entries[i].buffer = buffers[i];
        entries[i].size = wgpuBufferGetSize(buffers[i]);
    }
    auto desc = WGPU_BIND_GROUP_DESCRIPTOR_INIT;
    desc.layout = layout;
    desc.entryCount = N;
    desc.entries = entries.data();
    auto group = wgpuDeviceCreateBindGroup(gpu.device, &desc);
    require(group && !gpu.error, "cannot bind JSR buffers");
    return group;
}

void compilePasses(Gpu& gpu, WGPUBindGroupLayout layout, const std::string& wgsl,
                   const std::vector<const char*>& names, Handles<WGPUComputePipeline, wgpuComputePipelineRelease>& passes) {
    auto ld = WGPU_PIPELINE_LAYOUT_DESCRIPTOR_INIT;
    ld.bindGroupLayoutCount = 1;
    ld.bindGroupLayouts = &layout;
    auto pipeLayout = wgpuDeviceCreatePipelineLayout(gpu.device, &ld);
    auto src = WGPU_SHADER_SOURCE_WGSL_INIT;
    src.code = {wgsl.data(), wgsl.size()};
    auto sd = WGPU_SHADER_MODULE_DESCRIPTOR_INIT;
    sd.nextInChain = &src.chain;
    auto shader = wgpuDeviceCreateShaderModule(gpu.device, &sd);
    for (const auto* name : names) {
        auto pd = WGPU_COMPUTE_PIPELINE_DESCRIPTOR_INIT;
        pd.layout = pipeLayout;
        pd.compute.module = shader;
        pd.compute.entryPoint = {name, std::strlen(name)};
        passes.push_back(wgpuDeviceCreateComputePipeline(gpu.device, &pd));
    }
    wgpuShaderModuleRelease(shader);
    wgpuPipelineLayoutRelease(pipeLayout);
    require(!gpu.error, "cannot compile JSR pass");
}

void dispatch(WGPUCommandEncoder encoder, WGPUComputePipeline pipe, WGPUBindGroup group,
              uint32_t width, uint32_t rows, uint32_t divisor = 1) {
    auto pass = wgpuCommandEncoderBeginComputePass(encoder, nullptr);
    wgpuComputePassEncoderSetPipeline(pass, pipe);
    wgpuComputePassEncoderSetBindGroup(pass, 0, group, 0, nullptr);
    wgpuComputePassEncoderDispatchWorkgroups(pass, (width + 16*divisor - 1) / (16*divisor),
                                             (rows + 8*divisor - 1) / (8*divisor), 1);
    wgpuComputePassEncoderEnd(pass);
    wgpuComputePassEncoderRelease(pass);
}

void submit(WGPUQueue queue, WGPUCommandEncoder encoder) {
    auto command = wgpuCommandEncoderFinish(encoder, nullptr);
    wgpuCommandEncoderRelease(encoder);
    wgpuQueueSubmit(queue, 1, &command);
    wgpuCommandBufferRelease(command);
}

class Fixture {
    void* data_ = nullptr;
    size_t size_ = 0;
    size_t read_ = 0;
public:
    explicit Fixture(const char* path) {
        const int fd = open(path, O_RDONLY | O_CLOEXEC);
        require(fd >= 0, "JSR fixture unavailable");
        struct stat info{};
        const bool valid = fstat(fd, &info) == 0 && info.st_size > 0 && info.st_size <= (340ll << 20);
        if (valid) {
            size_ = static_cast<size_t>(info.st_size);
            data_ = mmap(nullptr, size_, PROT_READ, MAP_PRIVATE, fd, 0);
        }
        close(fd);
        require(valid && data_ != MAP_FAILED, "cannot map JSR fixture");
    }
    Fixture(const Fixture&) = delete;
    Fixture& operator=(const Fixture&) = delete;
    ~Fixture() { munmap(data_, size_); }
    const uint8_t* take(size_t bytes) {
        require(bytes <= size_ - read_, "short JSR fixture");
        const auto* result = static_cast<const uint8_t*>(data_) + read_;
        read_ += bytes;
        return result;
    }
    bool done() const { return read_ == size_; }
};

int main(int argc, char** argv) {
    try {
        const bool preload = argc > 1 && std::strcmp(argv[argc - 1], "--wait-input") == 0;
        if (preload) {
            --argc;
#if defined(__ANDROID__)
            const auto parent = getppid();
            require(parent != 1 && prctl(PR_SET_PDEATHSIG, SIGKILL) == 0 && getppid() == parent,
                    "JSR worker lost its parent");
#endif
        }
        require(argc == 4 || argc == 8, "usage: classic_gpu_replay fixture.bin classic.wgsl output.u16 [guides.wgsl guides.bin reference.u16 advanced.u16]");
        const bool dual = argc == 8;
        auto started = Clock::now();
        const auto source = load(argv[2], 1 << 20);
        std::string wgsl(source.begin(), source.end());
        const std::string sample = "return f32(pick16(raw[i>>1u],i));";
        const auto sampleOffset = wgsl.find(sample);
        require(sampleOffset != wgsl.npos, "unexpected JSR shader version");
        wgsl.replace(sampleOffset, sample.size(),
            "let half_words=p.h*p.w*(p.n/2u);\n"
            "  if i>=half_words { return f32(pick16(raw_second[(i-half_words)>>1u],i)); }\n"
            "  return f32(pick16(raw[i>>1u],i));");
        wgsl += "\n@group(0) @binding(11) var<storage,read> raw_second:array<u32>;\n";

        struct Readback {
            WGPUBuffer staging = nullptr;
            size_t pixels = 0;
            std::atomic<WGPUMapAsyncStatus> status{static_cast<WGPUMapAsyncStatus>(0)};
        };
        std::array<Readback, 2> readback{};
        Gpu gpu;
        gpu.init();
        const auto initialized = Clock::now();
        constexpr auto un = WGPUBufferBindingType_Uniform;
        constexpr auto ro = WGPUBufferBindingType_ReadOnlyStorage;
        constexpr auto rw = WGPUBufferBindingType_Storage;
        Handles<WGPUBindGroupLayout, wgpuBindGroupLayoutRelease> layouts;
        auto layout = bindingLayout(gpu, std::array{un, ro, ro, ro, ro, rw, rw, rw, rw, rw, rw, ro});
        layouts.push_back(layout);
        Handles<WGPUComputePipeline, wgpuComputePipelineRelease> passes;
        std::vector<const char*> names{"pass1_project", "pass2_recenter"};
        if (dual) names.insert(names.end(), {"pass_motion_filter", "pass_motion_colour", "motion_sites",
                                            "motion_smooth", "motion_chroma", "motion_bases", "motion_finish"});
        const size_t firstCommon = names.size();
        names.insert(names.end(), {"pass_phase_input", "pass4b_prelpf", "pass4c_hpf1", "pass_stage6_mix",
                                   "pass_green_detail", "pass_green_phase", "pass5_finish"});
        compilePasses(gpu, layout, wgsl, names, passes);
        const auto compiled = Clock::now();
        if (preload) require(std::getchar() == '1', "JSR input cancelled");
        const auto inputStart = Clock::now();
        Fixture reader(argv[1]);
        std::array<uint32_t, 24> uniform{};
        std::memcpy(uniform.data(), reader.take(sizeof uniform), sizeof uniform);
        const uint32_t width = uniform[0], height = uniform[1], count = uniform[2];
        require(width >= 256 && height >= 256 && width <= 6000 && height <= 6000 &&
                ((width | height) & 1) == 0 && count == 10 && uniform[3] == 0, "invalid input shape");
        const size_t chunkBytes = size_t(width) * height * 2 * (count / 2);
        const size_t tableBytes = (352 + count) * 4;
        const size_t meshBytes = uint64_t(count) * uniform[4] * uniform[5] * 8;
        require(meshBytes > 0 && meshBytes <= 16 << 20, "invalid mesh shape");
        const auto* table = reader.take(tableBytes);
        const auto* mesh = reader.take(meshBytes);
        const auto* first = reader.take(chunkBytes);
        const auto* second = reader.take(chunkBytes);
        require(reader.done(), "invalid fixture size");
        uint32_t referenceOffset;
        std::memcpy(&referenceOffset, table + 301*4, 4);
        const bool nativeMotion = dual && referenceOffset != 0;
        require(!nativeMotion || referenceOffset * 4 == tableBytes, "invalid reference offset");

        auto limits = WGPU_LIMITS_INIT;
        require(wgpuDeviceGetLimits(gpu.device, &limits) == WGPUStatus_Success, "missing GPU limits");
        require(chunkBytes <= limits.maxStorageBufferBindingSize, "five RAW frames exceed GPU buffer limit");
        require(limits.maxStorageBuffersPerShaderStage >= 11, "GPU requires eleven storage bindings");
        constexpr uint32_t stripe = 144, halo = 24;
        const uint32_t w2 = 2 * width, h2 = 2 * height;
        const size_t cells = size_t(width / 2) * (height / 2);
        const size_t referenceBytes = nativeMotion ? 2ull * width * std::min(height, (stripe + 2*halo)/2 + 28) : 0;
        const size_t workBytes = size_t(w2) * (stripe + 2 * halo) * 16;
        const size_t resultBytes = size_t(w2) * stripe * 4;
        Handles<WGPUBuffer, wgpuBufferRelease> buffers;
        auto make = [&](size_t bytes, WGPUBufferUsage usage) {
            auto desc = WGPU_BUFFER_DESCRIPTOR_INIT;
            desc.size = bytes;
            desc.usage = usage;
            auto b = wgpuDeviceCreateBuffer(gpu.device, &desc);
            require(b && !gpu.error, "GPU buffer creation failed");
            buffers.push_back(b);
            return b;
        };
        constexpr auto storage = WGPUBufferUsage_Storage;
        constexpr auto upload = storage | WGPUBufferUsage_CopyDst;
        make(sizeof uniform, WGPUBufferUsage_Uniform | WGPUBufferUsage_CopyDst);
        make(chunkBytes, upload);
        make(meshBytes, upload);
        make(dual ? cells * 8 : 4, storage);
        make(tableBytes + referenceBytes, upload);
        for (int i = 0; i < 5; ++i) make(workBytes, storage);
        make(resultBytes, storage | WGPUBufferUsage_CopySrc);
        make(chunkBytes, upload);
        for (auto& slot : readback)
            slot.staging = make(resultBytes, WGPUBufferUsage_MapRead | WGPUBufferUsage_CopyDst);

        std::array<WGPUBuffer, 12> reconstructBuffers{};
        for (size_t i = 0; i < reconstructBuffers.size(); ++i) reconstructBuffers[i] = buffers[i];
        auto group = bindBuffers(gpu, layout, reconstructBuffers);
        const auto uploadStart = Clock::now();
        wgpuQueueWriteBuffer(gpu.queue, buffers[1], 0, first, chunkBytes);
        wgpuQueueWriteBuffer(gpu.queue, buffers[11], 0, second, chunkBytes);
        wgpuQueueWriteBuffer(gpu.queue, buffers[2], 0, mesh, meshBytes);
        wgpuQueueWriteBuffer(gpu.queue, buffers[4], 0, table, tableBytes);
        wgpuQueueSubmit(gpu.queue, 0, nullptr);
        wgpuDevicePoll(gpu.device, true, nullptr);
        const auto computeStart = Clock::now();
        auto render = [&](const char* path, bool advanced, const std::vector<uint8_t>& ref) {
        auto began = Clock::now();
        std::ofstream out(path, std::ios::binary);
        require(out.good(), "cannot open output");
        uniform[3] = advanced;
        std::vector<uint16_t> codes(size_t(w2) * stripe);
        uint64_t holes = 0;
        auto drain = [&](Readback& slot) {
            const size_t bytes = slot.pixels * sizeof(uint32_t);
            const auto deadline = Clock::now() + std::chrono::seconds(30);
            while (slot.status.load() == 0) {
                wgpuDevicePoll(gpu.device, false, nullptr);
                require(!gpu.error && Clock::now() < deadline, "JSR GPU readback timed out");
                if (slot.status.load() == 0) std::this_thread::sleep_for(std::chrono::microseconds(250));
            }
            require(!gpu.error && slot.status.load() == WGPUMapAsyncStatus_Success, "JSR GPU execution failed");
            auto* words = static_cast<const uint32_t*>(wgpuBufferGetConstMappedRange(slot.staging, 0, bytes));
            require(words, "cannot read JSR output");
            for (size_t k = 0; k < slot.pixels; ++k) {
                codes[k] = static_cast<uint16_t>(words[k]);
                holes += (words[k] >> 16) != 0;
            }
            wgpuBufferUnmap(slot.staging);
            out.write(reinterpret_cast<const char*>(codes.data()), slot.pixels * sizeof(uint16_t));
            require(out.good(), "could not write RAW stripe");
        };
        size_t submitted = 0;
        for (uint32_t y = 0; y < h2;) {
            const bool reverse = (uniform[11] & 2) != 0;
            uint32_t rows = std::min(stripe, h2 - y);
            if (reverse && y == 0 && h2 % stripe) rows = h2 % stripe;
            uniform[6] = y > halo ? y - halo : 0;
            uniform[7] = std::min(h2, y + rows + halo) - uniform[6];
            uniform[8] = y;
            uniform[9] = rows;
            if (advanced && nativeMotion) {
                const uint32_t band = (reverse ? h2 - uniform[6] - uniform[7] : uniform[6]) / 2;
                const uint32_t firstRow = band > 14 ? band - 14 : 0;
                const uint32_t lastRow = std::min(height, band + uniform[7]/2 + 14);
                const size_t pitch = 2ull * width;
                wgpuQueueWriteBuffer(gpu.queue, buffers[4], tableBytes, ref.data() + firstRow * pitch,
                                     (lastRow - firstRow) * pitch);
            }
            wgpuQueueWriteBuffer(gpu.queue, buffers[0], 0, uniform.data(), sizeof uniform);
            auto encoder = wgpuDeviceCreateCommandEncoder(gpu.device, nullptr);
            for (size_t i = 0; i < passes.size(); ++i) {
                if (!advanced && i >= 2 && i < firstCommon) continue;
                if (advanced && !nativeMotion && i >= 4 && i < firstCommon) continue;
                const bool referencePass = nativeMotion && i >= 4 && i < 8;
                auto rowsForPass = i + 1 == passes.size() ? rows : referencePass ? uniform[7]/2 + 28 : uniform[7];
                dispatch(encoder, passes[i], group, referencePass ? width : w2, rowsForPass);
            }
            auto& slot = readback[submitted % readback.size()];
            slot.pixels = size_t(w2) * rows;
            const size_t bytes = slot.pixels * sizeof(uint32_t);
            wgpuCommandEncoderCopyBufferToBuffer(encoder, buffers[10], 0, slot.staging, 0, bytes);
            submit(gpu.queue, encoder);
            auto cb = WGPU_BUFFER_MAP_CALLBACK_INFO_INIT;
            cb.mode = WGPUCallbackMode_AllowSpontaneous;
            cb.userdata1 = &slot;
            cb.callback = [](WGPUMapAsyncStatus status, WGPUStringView message, void* user, void*) {
                if (status != WGPUMapAsyncStatus_Success) logmsg(message);
                static_cast<Readback*>(user)->status.store(status);
            };
            slot.status.store(static_cast<WGPUMapAsyncStatus>(0));
            wgpuBufferMapAsync(slot.staging, WGPUMapMode_Read, 0, bytes, cb);
            if (submitted) drain(readback[(submitted - 1) % readback.size()]);
            ++submitted;
            y += rows;
        }
        drain(readback[(submitted - 1) % readback.size()]);
        out.close();
        require(out.good(), "could not finalize RAW output");
        std::printf("JSR_STAGE %sRender=%.3f holes=%llu\n", advanced ? "advanced" : "standard",
                    elapsed(began), (unsigned long long)holes);
        };
        render(argv[3], false, {});
        if (dual) {
            auto guideStart = Clock::now();
            const auto guideSource = load(argv[4], 1 << 20);
            std::string guideCode(guideSource.begin(), guideSource.end());
            for (const std::string address : {"base", "base+p.w"}) {
                std::string sample = "raw[" + address + "]";
                auto offset = guideCode.find(sample);
                require(offset != guideCode.npos, "unexpected JSR guide shader version");
                guideCode.replace(offset, sample.size(), "guide_raw(" + address + ")");
            }
            guideCode += "\n@group(0) @binding(9) var<storage,read> raw_second:array<u32>;\n"
                         "fn guide_raw(i:u32)->u32{ let split=p.w*p.h*2u*(p.n/2u);"
                         " if i>=split {return raw_second[i-split];} return raw[i]; }\n";
            const auto guides = load(argv[5], 1 << 20);
            constexpr size_t guideUniform = 64;
            const size_t guideOffset = count * guideUniform;
            require(guides.size() == guideOffset + (4096+25+9+18+count*256*3)*4, "invalid JSR guide table");
            auto guideLayout = bindingLayout(gpu, std::array{un, ro, ro, ro, rw, rw, rw, rw, rw, ro});
            Handles<WGPUComputePipeline, wgpuComputePipelineRelease> guidePasses;
            compilePasses(gpu, guideLayout, guideCode, {"guide", "compare", "coarse_pool", "coarse_filter",
                                                        "final_mask"}, guidePasses);
            auto params = make(guides.size()-guideOffset, upload);
            auto referenceGuide = make(cells*16, storage), currentGuide = make(cells*16, storage);
            auto top = make(cells*8, storage), stats = make(8, storage);
            wgpuQueueWriteBuffer(gpu.queue, params, 0, guides.data()+guideOffset, guides.size()-guideOffset);
            Handles<WGPUBindGroup, wgpuBindGroupRelease> guideGroups;
            auto encoder = wgpuDeviceCreateCommandEncoder(gpu.device, nullptr);
            for (uint32_t frame = 0; frame < count; ++frame) {
                uint32_t valid;
                std::memcpy(&valid, table + (352+frame)*4, 4);
                if (!valid) continue;
                auto u = make(guideUniform, WGPUBufferUsage_Uniform | WGPUBufferUsage_CopyDst);
                wgpuQueueWriteBuffer(gpu.queue, u, 0, guides.data()+guideUniform*frame, guideUniform);
                auto gb = bindBuffers(gpu, guideLayout, std::array{u, buffers[1], buffers[2], params,
                    referenceGuide, currentGuide, top, buffers[3], stats, buffers[11]});
                guideGroups.push_back(gb);
                dispatch(encoder, guidePasses[0], gb, width/2, height/2);
                if (frame) dispatch(encoder, guidePasses[1], gb, width/2, height/2);
            }
            wgpuBindGroupLayoutRelease(guideLayout);
            require(guideGroups.size() != 0, "no accepted frames for guides");
            auto last = guideGroups[guideGroups.size()-1];
            dispatch(encoder, guidePasses[2], last, width/2, height/2, 4);
            dispatch(encoder, guidePasses[3], last, width/2, height/2, 4);
            dispatch(encoder, guidePasses[4], last, width/2, height/2);
            submit(gpu.queue, encoder);
            wgpuDevicePoll(gpu.device, true, nullptr);
            require(!gpu.error, "JSR guide execution failed");
            for (auto b : {referenceGuide, currentGuide, top}) wgpuBufferDestroy(b);
            std::printf("JSR_STAGE guides=%.3f\n", elapsed(guideStart));
            auto ref = nativeMotion ? load(argv[6], 2ull * width * height) : std::vector<uint8_t>{};
            require(!nativeMotion || ref.size() == 2ull * width * height, "invalid reference size");
            render(argv[7], true, ref);
        }
        wgpuBindGroupRelease(group);
        std::printf("size=%ux%u init_s=%.3f compile_s=%.3f wait_input_s=%.3f input_s=%.3f upload_s=%.3f render_s=%.3f\n",
            w2, h2, std::chrono::duration<double>(initialized-started).count(),
            std::chrono::duration<double>(compiled-initialized).count(),
            std::chrono::duration<double>(inputStart-compiled).count(),
            std::chrono::duration<double>(uploadStart-inputStart).count(),
            std::chrono::duration<double>(computeStart-uploadStart).count(), elapsed(computeStart));
    } catch (const std::exception& e) {
        std::fprintf(stderr, "%s\n", e.what());
        return 1;
    }
}
