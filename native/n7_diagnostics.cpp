#include <android/NeuralNetworks.h>
#include <dlfcn.h>
#include <jni.h>

#include <cstdint>
#include <memory>
#include <sstream>
#include <string>
#include <vector>

namespace {
using Library = std::unique_ptr<void, decltype(&dlclose)>;
using Handle = void*;
using UInt = unsigned;

std::string openClDevices() {
    Library library(dlopen("libOpenCL.so", RTLD_NOW | RTLD_LOCAL), dlclose);
    if (!library) return "应用无法加载 libOpenCL.so";
    auto platforms = reinterpret_cast<int(*)(UInt, Handle*, UInt*)>(dlsym(library.get(), "clGetPlatformIDs"));
    auto devices = reinterpret_cast<int(*)(Handle, uint64_t, UInt, Handle*, UInt*)>(
            dlsym(library.get(), "clGetDeviceIDs"));
    auto info = reinterpret_cast<int(*)(Handle, UInt, size_t, void*, size_t*)>(
            dlsym(library.get(), "clGetDeviceInfo"));
    if (!platforms || !devices || !info) return "OpenCL 设备枚举接口不完整";
    constexpr uint64_t gpu = 1u << 2;
    constexpr UInt deviceName = 0x102b;
    constexpr UInt deviceVersion = 0x102f;
    constexpr UInt driverVersion = 0x102d;
    auto attribute = [&](Handle device, UInt field) {
        size_t bytes = 0;
        if (info(device, field, 0, nullptr, &bytes) != 0 || bytes == 0 || bytes > 4096)
            return std::string("未知");
        std::string value(bytes, '\0');
        if (info(device, field, bytes, &value[0], nullptr) != 0) return std::string("未知");
        value.resize(value.find('\0') == std::string::npos ? bytes : value.find('\0'));
        return value;
    };
    UInt count = 0;
    int status = platforms(0, nullptr, &count);
    if (status != 0) return "OpenCL 平台查询失败 " + std::to_string(status);
    if (count == 0) return "未枚举到 OpenCL 平台";
    std::vector<Handle> entries(count);
    status = platforms(count, entries.data(), nullptr);
    if (status != 0) return "OpenCL 平台读取失败 " + std::to_string(status);
    std::ostringstream report;
    for (UInt i = 0; i < count; ++i) {
        if (i > 0) report << '\n';
        report << "平台 " << i + 1;
        if (i == 0) report << "（N7 首选）";
        UInt gpuCount = 0;
        status = devices(entries[i], gpu, 0, nullptr, &gpuCount);
        if (status == -1 || (status == 0 && gpuCount == 0)) {
            report << " · 无 GPU";
            continue;
        }
        if (status != 0) {
            report << " · GPU 查询失败 " << status;
            continue;
        }
        std::vector<Handle> found(gpuCount);
        status = devices(entries[i], gpu, gpuCount, found.data(), nullptr);
        if (status != 0) {
            report << " · GPU 读取失败 " << status;
            continue;
        }
        for (UInt j = 0; j < gpuCount; ++j) {
            Handle device = found[j];
            report << '\n' << attribute(device, deviceName);
            if (i == 0 && j == 0) report << "（N7 首选）";
            report << " · " << attribute(device, deviceVersion) << " · 驱动 " << attribute(device, driverVersion);
        }
    }
    return report.str();
}

const char* neuralType(int32_t type) {
    switch (type) {
        case ANEURALNETWORKS_DEVICE_CPU: return "CPU";
        case ANEURALNETWORKS_DEVICE_GPU: return "GPU";
        case ANEURALNETWORKS_DEVICE_ACCELERATOR: return "硬件加速器";
        default: return "类型未知";
    }
}

std::string neuralDevices() {
    uint32_t count = 0;
    const int result = ANeuralNetworks_getDeviceCount(&count);
    if (result != ANEURALNETWORKS_NO_ERROR) return "设备查询失败 " + std::to_string(result);
    if (count == 0) return "未枚举到设备";
    std::ostringstream report;
    for (uint32_t i = 0; i < count; ++i) {
        if (i > 0) report << '\n';
        ANeuralNetworksDevice* device = nullptr;
        if (ANeuralNetworks_getDevice(i, &device) != ANEURALNETWORKS_NO_ERROR || !device) {
            report << "无法读取第 " << i + 1 << " 个设备";
            continue;
        }
        const char* name = nullptr;
        const char* version = nullptr;
        int32_t type = ANEURALNETWORKS_DEVICE_UNKNOWN;
        ANeuralNetworksDevice_getName(device, &name);
        ANeuralNetworksDevice_getVersion(device, &version);
        ANeuralNetworksDevice_getType(device, &type);
        report << (name ? name : "未知设备") << " · " << neuralType(type);
        if (version && *version) report << " · " << version;
    }
    return report.str();
}
}

extern "C" JNIEXPORT jstring JNICALL
Java_com_prismraw_camera_N7Diagnostics_openClDevices(JNIEnv* env, jclass) {
    try {
        return env->NewStringUTF(openClDevices().c_str());
    } catch (const std::exception&) {
        return env->NewStringUTF("OpenCL 设备枚举失败");
    }
}

extern "C" JNIEXPORT jstring JNICALL
Java_com_prismraw_camera_N7Diagnostics_neuralDevices(JNIEnv* env, jclass) {
    try {
        return env->NewStringUTF(neuralDevices().c_str());
    } catch (const std::exception&) {
        return env->NewStringUTF("NNAPI 设备枚举失败");
    }
}

extern "C" JNIEXPORT jstring JNICALL
Java_com_prismraw_camera_N7Diagnostics_fastRpc(JNIEnv* env, jclass) {
    Library library(dlopen("libcdsprpc.so", RTLD_NOW | RTLD_LOCAL), dlclose);
    return env->NewStringUTF(library ? "应用可加载 libcdsprpc.so" : "应用无法加载 libcdsprpc.so");
}
