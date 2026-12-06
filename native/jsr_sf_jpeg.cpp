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

extern "C" __attribute__((visibility("default"))) int jsr_ljpeg_encode_rgb16(
    const uint16_t* rgb, int width, int height, uint8_t** jpeg, size_t* size) {
    tjhandle encoder = tj3Init(TJINIT_COMPRESS);
    if (!encoder) return -1;

    int result = tj3Set(encoder, TJPARAM_LOSSLESS, 1);
    if (!result) result = tj3Set(encoder, TJPARAM_COLORSPACE, TJCS_RGB);
    if (!result) result = tj3Compress16(encoder, rgb, width, 0, height, TJPF_RGB, jpeg, size);
    tj3Destroy(encoder);
    return result;
}

extern "C" __attribute__((visibility("default"))) int jsr_ljpeg_decode_rgb16(
    const uint8_t* jpeg, size_t size, int width, int height, uint16_t* rgb) {
    tjhandle decoder = tj3Init(TJINIT_DECOMPRESS);
    if (!decoder) return -1;

    int result = tj3DecompressHeader(decoder, jpeg, size);
    if (!result && (tj3Get(decoder, TJPARAM_JPEGWIDTH) != width ||
                    tj3Get(decoder, TJPARAM_JPEGHEIGHT) != height ||
                    tj3Get(decoder, TJPARAM_PRECISION) != 16 ||
                    tj3Get(decoder, TJPARAM_COLORSPACE) != TJCS_RGB ||
                    tj3Get(decoder, TJPARAM_LOSSLESS) != 1)) result = -1;
    if (!result) result = tj3Decompress16(decoder, jpeg, size, rgb, 0, TJPF_RGB);
    tj3Destroy(decoder);
    return result;
}
