#include "processor.hpp"
#include "runtime.hpp"

#include <jni.h>

namespace {
std::string utf8(JNIEnv* env, jstring value) {
    aihdr::require(value != nullptr, "Missing AIHDR path or CFA");
    const char* text = env->GetStringUTFChars(value, nullptr);
    aihdr::require(text != nullptr, "Cannot read AIHDR path");
    try {
        std::string result(text);
        env->ReleaseStringUTFChars(value, text);
        return result;
    } catch (...) {
        env->ReleaseStringUTFChars(value, text);
        throw;
    }
}
}

static jdoubleArray fuse_impl(bool superraw,
    JNIEnv* env, jclass, jstring assets, jstring output, jint width, jint height, jstring cfa,
    jfloatArray shot_noise, jfloatArray read_variance, jfloat red, jfloat green, jfloat blue,
    jobjectArray frames, jintArray counts, jfloatArray exposure, jfloatArray exposure_seconds) {
    try {
        aihdr::require(frames && counts && exposure && shot_noise && read_variance, "Missing AIHDR bracket");
        const jsize groups = env->GetArrayLength(counts);
        const jsize frame_count = env->GetArrayLength(frames);
        aihdr::require(groups >= 1 && groups <= 3 && groups == env->GetArrayLength(exposure) &&
                       groups == env->GetArrayLength(shot_noise) && groups == env->GetArrayLength(read_variance) &&
                       (!exposure_seconds || groups == env->GetArrayLength(exposure_seconds)) &&
                       frame_count >= 1 && frame_count <= 12, "Invalid AIHDR bracket");
        jint sizes[3]{};
        jfloat ratios[3]{}, shot[3]{}, read[3]{}, seconds[3]{};
        env->GetIntArrayRegion(counts, 0, groups, sizes);
        env->GetFloatArrayRegion(exposure, 0, groups, ratios);
        env->GetFloatArrayRegion(shot_noise, 0, groups, shot);
        env->GetFloatArrayRegion(read_variance, 0, groups, read);
        if (exposure_seconds) env->GetFloatArrayRegion(exposure_seconds, 0, groups, seconds);
        if (env->ExceptionCheck()) return nullptr;
        aihdr::Request request{width, height, utf8(env, cfa), utf8(env, output), shot[0], read[0],
                               {red, green, blue}, {}};
        int frame = 0;
        for (int group = 0; group < groups; ++group) {
            aihdr::require(sizes[group] > 0 && sizes[group] <= 4 && sizes[group] <= frame_count - frame,
                           "Invalid AIHDR frame count");
            aihdr::Group bracket{ratios[group], {}, shot[group], read[group], seconds[group]};
            for (int i = 0; i < sizes[group]; ++i) {
                auto path = static_cast<jstring>(env->GetObjectArrayElement(frames, frame++));
                if (env->ExceptionCheck()) return nullptr;
                bracket.inputs.push_back(utf8(env, path));
                env->DeleteLocalRef(path);
            }
            request.groups.push_back(std::move(bracket));
        }
        aihdr::require(frame == frame_count, "Unused AIHDR frames");
        const auto result = superraw ? aihdr::merge_superraw(utf8(env, assets), std::move(request))
                                     : aihdr::merge(utf8(env, assets), std::move(request));
        const jdouble metrics[] = {result.linear_white, result.wall_seconds, result.model_seconds,
                                   double(result.tiles)};
        auto values = env->NewDoubleArray(4);
        if (values) env->SetDoubleArrayRegion(values, 0, 4, metrics);
        return values;
    } catch (const std::exception& error) {
        if (!env->ExceptionCheck()) {
            jclass exception = env->FindClass("java/io/IOException");
            if (exception) env->ThrowNew(exception, error.what());
        }
        return nullptr;
    }
}

extern "C" JNIEXPORT jdoubleArray JNICALL Java_com_prismraw_camera_VivoAihdr_fuse(
    JNIEnv* env, jclass type, jstring assets, jstring output, jint width, jint height, jstring cfa,
    jfloatArray shot_noise, jfloatArray read_variance, jfloat red, jfloat green, jfloat blue,
    jobjectArray frames, jintArray counts, jfloatArray exposure, jfloatArray exposure_seconds) {
    return fuse_impl(false, env, type, assets, output, width, height, cfa, shot_noise, read_variance,
                     red, green, blue, frames, counts, exposure, exposure_seconds);
}

extern "C" JNIEXPORT jdoubleArray JNICALL Java_com_prismraw_camera_VivoAihdr_fuseSuperRaw(
    JNIEnv* env, jclass type, jstring assets, jstring output, jint width, jint height, jstring cfa,
    jfloatArray shot_noise, jfloatArray read_variance, jfloat red, jfloat green, jfloat blue,
    jobjectArray frames, jintArray counts, jfloatArray exposure) {
    return fuse_impl(true, env, type, assets, output, width, height, cfa, shot_noise, read_variance,
                     red, green, blue, frames, counts, exposure, nullptr);
}
