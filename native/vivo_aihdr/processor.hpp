#pragma once

#include <opencv2/core.hpp>
#include <limits>
#include <string>
#include <vector>

namespace aihdr {
struct Group {
    float exposure;
    std::vector<std::string> inputs;
    float shot_noise = std::numeric_limits<float>::quiet_NaN();
    float read_variance = std::numeric_limits<float>::quiet_NaN();
    float exposure_seconds = 0.f;
};

struct Request {
    int width, height;
    std::string cfa;
    std::string output;
    float shot_noise, read_variance;
    cv::Vec3f white_balance;
    std::vector<Group> groups;
};

struct Result {
    float linear_white;
    double wall_seconds, model_seconds;
    int tiles;
};

Result merge(const std::string& assets, Request request);
Result merge_superraw(const std::string& assets, Request request);
}
