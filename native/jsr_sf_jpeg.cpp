#include <cstddef>
#include <cstdint>
#include <turbojpeg.h>

extern "C" __attribute__((visibility("default"))) int jsr_jpeg_rgb(
    const uint8_t* rgb, int width, int height, uint8_t** jpeg, size_t* size) {
    tjhandle encoder = tj3Init(TJINIT_COMPRESS);
    if (!encoder) return -1;

    int result = tj3Set(encoder, TJPARAM_QUALITY, 95);
    if (!result) result = tj3Set(encoder, TJPARAM_SUBSAMP, TJSAMP_444);
    if (!result) result = tj3Compress8(encoder, rgb, width, 0, height, TJPF_RGB, jpeg, size);
    tj3Destroy(encoder);
    return result;
}

extern "C" __attribute__((visibility("default"))) void jsr_jpeg_free(uint8_t* jpeg) {
    tj3Free(jpeg);
}
