#include <jni.h>
#include <dlfcn.h>
#include <array>
#include <cstring>
#include <memory>
#include <stdexcept>
#include <string>

#include "litert/c/litert_compiled_model.h"
#include "litert/c/litert_environment.h"
#include "litert/c/litert_model.h"
#include "litert/c/litert_options.h"
#include "litert/c/litert_tensor_buffer.h"

namespace {
// Resolve the standalone runtime privately. Its library also exports Interpreter
// JNI methods, which must continue to resolve to the app's existing runtime.
struct Runtime {
    void* library;
    decltype(&::LiteRtCompiledModelIsNonCpuFullyAccelerated) LiteRtCompiledModelIsNonCpuFullyAccelerated;
    decltype(&::LiteRtCreateCompiledModel) LiteRtCreateCompiledModel;
    decltype(&::LiteRtCreateEnvironment) LiteRtCreateEnvironment;
    decltype(&::LiteRtCreateManagedTensorBufferFromRequirements) LiteRtCreateManagedTensorBufferFromRequirements;
    decltype(&::LiteRtCreateModelFromFd) LiteRtCreateModelFromFd;
    decltype(&::LiteRtCreateOptions) LiteRtCreateOptions;
    decltype(&::LiteRtDestroyCompiledModel) LiteRtDestroyCompiledModel;
    decltype(&::LiteRtDestroyEnvironment) LiteRtDestroyEnvironment;
    decltype(&::LiteRtDestroyModel) LiteRtDestroyModel;
    decltype(&::LiteRtDestroyOptions) LiteRtDestroyOptions;
    decltype(&::LiteRtDestroyTensorBuffer) LiteRtDestroyTensorBuffer;
    decltype(&::LiteRtGetCompiledModelInputBufferRequirements) LiteRtGetCompiledModelInputBufferRequirements;
    decltype(&::LiteRtGetCompiledModelOutputBufferRequirements) LiteRtGetCompiledModelOutputBufferRequirements;
    decltype(&::LiteRtGetMainModelSubgraphIndex) LiteRtGetMainModelSubgraphIndex;
    decltype(&::LiteRtGetModelSubgraph) LiteRtGetModelSubgraph;
    decltype(&::LiteRtGetNumSubgraphInputs) LiteRtGetNumSubgraphInputs;
    decltype(&::LiteRtGetNumSubgraphOutputs) LiteRtGetNumSubgraphOutputs;
    decltype(&::LiteRtGetRankedTensorType) LiteRtGetRankedTensorType;
    decltype(&::LiteRtGetSubgraphInput) LiteRtGetSubgraphInput;
    decltype(&::LiteRtGetSubgraphOutput) LiteRtGetSubgraphOutput;
    decltype(&::LiteRtGetTensorBufferPackedSize) LiteRtGetTensorBufferPackedSize;
    decltype(&::LiteRtLockTensorBuffer) LiteRtLockTensorBuffer;
    decltype(&::LiteRtRunCompiledModel) LiteRtRunCompiledModel;
    decltype(&::LiteRtSetOptionsHardwareAccelerators) LiteRtSetOptionsHardwareAccelerators;
    decltype(&::LiteRtUnlockTensorBuffer) LiteRtUnlockTensorBuffer;
    Runtime() : library(dlopen("libLiteRt.so", RTLD_NOW | RTLD_LOCAL)) {
        if (!library) throw std::runtime_error(std::string("Load LiteRT: ") + dlerror());
        try {
            bind(LiteRtCompiledModelIsNonCpuFullyAccelerated, "LiteRtCompiledModelIsNonCpuFullyAccelerated");
            bind(LiteRtCreateCompiledModel, "LiteRtCreateCompiledModel");
            bind(LiteRtCreateEnvironment, "LiteRtCreateEnvironment");
            bind(LiteRtCreateManagedTensorBufferFromRequirements, "LiteRtCreateManagedTensorBufferFromRequirements");
            bind(LiteRtCreateModelFromFd, "LiteRtCreateModelFromFd");
            bind(LiteRtCreateOptions, "LiteRtCreateOptions");
            bind(LiteRtDestroyCompiledModel, "LiteRtDestroyCompiledModel");
            bind(LiteRtDestroyEnvironment, "LiteRtDestroyEnvironment");
            bind(LiteRtDestroyModel, "LiteRtDestroyModel");
            bind(LiteRtDestroyOptions, "LiteRtDestroyOptions");
            bind(LiteRtDestroyTensorBuffer, "LiteRtDestroyTensorBuffer");
            bind(LiteRtGetCompiledModelInputBufferRequirements, "LiteRtGetCompiledModelInputBufferRequirements");
            bind(LiteRtGetCompiledModelOutputBufferRequirements, "LiteRtGetCompiledModelOutputBufferRequirements");
            bind(LiteRtGetMainModelSubgraphIndex, "LiteRtGetMainModelSubgraphIndex");
            bind(LiteRtGetModelSubgraph, "LiteRtGetModelSubgraph");
            bind(LiteRtGetNumSubgraphInputs, "LiteRtGetNumSubgraphInputs");
            bind(LiteRtGetNumSubgraphOutputs, "LiteRtGetNumSubgraphOutputs");
            bind(LiteRtGetRankedTensorType, "LiteRtGetRankedTensorType");
            bind(LiteRtGetSubgraphInput, "LiteRtGetSubgraphInput");
            bind(LiteRtGetSubgraphOutput, "LiteRtGetSubgraphOutput");
            bind(LiteRtGetTensorBufferPackedSize, "LiteRtGetTensorBufferPackedSize");
            bind(LiteRtLockTensorBuffer, "LiteRtLockTensorBuffer");
            bind(LiteRtRunCompiledModel, "LiteRtRunCompiledModel");
            bind(LiteRtSetOptionsHardwareAccelerators, "LiteRtSetOptionsHardwareAccelerators");
            bind(LiteRtUnlockTensorBuffer, "LiteRtUnlockTensorBuffer");
        } catch (...) {
            dlclose(library);
            throw;
        }
    }

    template<class Function>
    void bind(Function& function, const char* name) {
        function = reinterpret_cast<Function>(dlsym(library, name));
        if (!function) throw std::runtime_error(std::string("Missing LiteRT symbol ") + name);
    }
};

Runtime& runtime() {
    static Runtime instance;
    return instance;
}

void check(LiteRtStatus status, const char* operation) {
    if (status != kLiteRtStatusOk)
        throw std::runtime_error(std::string(operation) + " (LiteRT " + std::to_string(status) + ")");
}

std::string text(JNIEnv* env, jstring value) {
    const char* chars = env->GetStringUTFChars(value, nullptr);
    if (!chars) throw std::runtime_error("Cannot read LiteRT library directory");
    std::string result(chars);
    env->ReleaseStringUTFChars(value, chars);
    return result;
}

void fail(JNIEnv* env, const std::exception& error) {
    if (!env->ExceptionCheck())
        env->ThrowNew(env->FindClass("java/lang/IllegalStateException"), error.what());
}

class Model {
    Runtime& api = runtime();
public:
    void open(int fd, size_t offset, size_t length, const std::string& libraries, bool npu) {
        const auto hardware = npu ? kLiteRtHwAcceleratorNpu : kLiteRtHwAcceleratorGpu;
        LiteRtAny path{};
        path.type = kLiteRtAnyTypeString;
        path.str_value = libraries.c_str();
        LiteRtAny mask{};
        mask.type = kLiteRtAnyTypeInt;
        mask.int_value = hardware;
        const LiteRtEnvOption config[] = {
            {kLiteRtEnvOptionTagCompilerPluginLibraryDir, path},
            {kLiteRtEnvOptionTagDispatchLibraryDir, path},
            {kLiteRtEnvOptionTagRuntimeLibraryDir, path},
            {kLiteRtEnvOptionTagAutoRegisterAccelerators, mask},
        };
        check(api.LiteRtCreateEnvironment(4, config, &environment), "Create accelerator environment");
        check(api.LiteRtCreateModelFromFd(environment, fd, offset, length, &model), "Load model");
        LiteRtOptions options = nullptr;
        check(api.LiteRtCreateOptions(&options), "Create compilation options");
        std::unique_ptr<LiteRtOptionsT, decltype(api.LiteRtDestroyOptions)> owned(options, api.LiteRtDestroyOptions);
        check(api.LiteRtSetOptionsHardwareAccelerators(options, hardware), "Select accelerator");
        check(api.LiteRtCreateCompiledModel(environment, model, options, &compiled), "Compile model");
        bool accelerated = false;
        check(api.LiteRtCompiledModelIsNonCpuFullyAccelerated(compiled, &accelerated), "Inspect model placement");
        if (!accelerated) throw std::runtime_error("LiteRT could not place the full model on this accelerator");

        LiteRtParamIndex main = 0;
        LiteRtSubgraph graph = nullptr;
        check(api.LiteRtGetMainModelSubgraphIndex(model, &main), "Read primary subgraph index");
        check(api.LiteRtGetModelSubgraph(model, main, &graph), "Read primary subgraph");
        check(api.LiteRtGetNumSubgraphInputs(graph, &inputCount), "Read input count");
        check(api.LiteRtGetNumSubgraphOutputs(graph, &outputCount), "Read output count");
        if (inputCount < 1 || outputCount < 1 || inputCount > 2 || outputCount > 2)
            throw std::runtime_error("Unexpected N7 tensor count");
        for (LiteRtParamIndex i = 0; i < inputCount; ++i) createBuffer(graph, i, true, inputs[i]);
        for (LiteRtParamIndex i = 0; i < outputCount; ++i) createBuffer(graph, i, false, outputs[i]);
    }

    ~Model() {
        for (auto buffer : outputs) if (buffer) api.LiteRtDestroyTensorBuffer(buffer);
        for (auto buffer : inputs) if (buffer) api.LiteRtDestroyTensorBuffer(buffer);
        if (compiled) api.LiteRtDestroyCompiledModel(compiled);
        if (model) api.LiteRtDestroyModel(model);
        if (environment) api.LiteRtDestroyEnvironment(environment);
    }

    void run(JNIEnv* env, jobject first, jobject second, jobject third) {
        const std::array<jobject, 3> args{first, second, third};
        if (inputCount + outputCount != (third ? 3u : 2u))
            throw std::runtime_error("Unexpected inference tensor layout");
        for (LiteRtParamIndex i = 0; i < inputCount; ++i) transfer(env, args[i], inputs[i], true);
        check(api.LiteRtRunCompiledModel(compiled, 0, inputCount, inputs.data(), outputCount, outputs.data()),
              "Run accelerator");
        for (LiteRtParamIndex i = 0; i < outputCount; ++i) transfer(env, args[inputCount + i], outputs[i], false);
    }

private:
    LiteRtEnvironment environment = nullptr;
    LiteRtModel model = nullptr;
    LiteRtCompiledModel compiled = nullptr;
    std::array<LiteRtTensorBuffer, 2> inputs{}, outputs{};
    LiteRtParamIndex inputCount = 0, outputCount = 0;

    void createBuffer(LiteRtSubgraph graph, LiteRtParamIndex index, bool input, LiteRtTensorBuffer& buffer) {
        LiteRtTensor tensor = nullptr;
        LiteRtRankedTensorType type{};
        LiteRtTensorBufferRequirements requirements = nullptr;
        check(input ? api.LiteRtGetSubgraphInput(graph, index, &tensor) : api.LiteRtGetSubgraphOutput(graph, index, &tensor),
              "Read tensor");
        check(api.LiteRtGetRankedTensorType(tensor, &type), "Read tensor layout");
        if (type.element_type != kLiteRtElementTypeFloat32) throw std::runtime_error("Unexpected N7 tensor type");
        check(input ? api.LiteRtGetCompiledModelInputBufferRequirements(compiled, 0, index, &requirements)
                    : api.LiteRtGetCompiledModelOutputBufferRequirements(compiled, 0, index, &requirements),
              "Get accelerator buffer requirements");
        check(api.LiteRtCreateManagedTensorBufferFromRequirements(environment, &type, requirements, &buffer),
              "Allocate accelerator tensor");
    }

    void transfer(JNIEnv* env, jobject javaBuffer, LiteRtTensorBuffer tensor, bool input) {
        auto* direct = env->GetDirectBufferAddress(javaBuffer);
        const auto capacity = env->GetDirectBufferCapacity(javaBuffer);
        size_t bytes = 0;
        check(api.LiteRtGetTensorBufferPackedSize(tensor, &bytes), "Read tensor byte count");
        if (!direct || capacity < 0 || bytes != static_cast<size_t>(capacity))
            throw std::runtime_error("LiteRT tensor size does not match the N7 buffer");
        void* host = nullptr;
        check(api.LiteRtLockTensorBuffer(tensor, &host, input ? kLiteRtTensorBufferLockModeWrite
                                                         : kLiteRtTensorBufferLockModeRead), "Map accelerator tensor");
        if (input) std::memcpy(host, direct, bytes);
        else std::memcpy(direct, host, bytes);
        check(api.LiteRtUnlockTensorBuffer(tensor), "Unmap accelerator tensor");
    }
};
}

extern "C" JNIEXPORT jlong JNICALL
Java_com_prismraw_camera_N7LiteRt_open(JNIEnv* env, jclass, jint fd, jlong offset, jlong size,
                                    jstring libraryDir, jboolean npu) {
    try {
        auto model = std::make_unique<Model>();
        model->open(fd, offset, size, text(env, libraryDir), npu);
        return reinterpret_cast<jlong>(model.release());
    } catch (const std::exception& error) {
        fail(env, error);
        return 0;
    }
}

extern "C" JNIEXPORT void JNICALL
Java_com_prismraw_camera_N7LiteRt_run(JNIEnv* env, jclass, jlong model, jobject a, jobject b, jobject c) {
    try {
        reinterpret_cast<Model*>(model)->run(env, a, b, c);
    } catch (const std::exception& error) {
        fail(env, error);
    }
}

extern "C" JNIEXPORT void JNICALL
Java_com_prismraw_camera_N7LiteRt_close(JNIEnv*, jclass, jlong model) {
    delete reinterpret_cast<Model*>(model);
}
