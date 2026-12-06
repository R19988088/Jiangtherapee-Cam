#pragma once

#include <array>
#include <chrono>
#include <cstdint>
#include <cstring>
#include <dlfcn.h>
#include <fstream>
#include <stdexcept>
#include <string>
#include <vector>

namespace aihdr {

using Clock = std::chrono::steady_clock;
inline double seconds(Clock::time_point start) {
    return std::chrono::duration<double>(Clock::now() - start).count();
}

inline void require(bool condition, const std::string& message) {
    if (!condition) throw std::runtime_error(message);
}

class Library {
public:
    explicit Library(const std::string& path) {
        handle = dlopen(path.c_str(), RTLD_LOCAL | RTLD_NOW);
        if (!handle) throw std::runtime_error(dlerror());
    }
    ~Library() { dlclose(handle); }
    Library(const Library&) = delete;
    Library& operator=(const Library&) = delete;

    template<class T>
    T symbol(const char* name) const {
        void* address = dlsym(handle, name);
        require(address != nullptr, std::string("Missing runtime function ") + name);
        return reinterpret_cast<T>(address);
    }
private:
    void* handle;
};

}
