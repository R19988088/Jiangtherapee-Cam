#pragma OPENCL EXTENSION cl_khr_integer_dot_product : enable

inline uint requantize(int low, int high, int4 p) {
    const long base = (long)high + (low >> 8) + p.x;
    const ulong shifted = (ulong)base << p.y;
    const bool guard = base >= 0
        ? (shifted & 0xfffffffe00000000UL) != 0
        : (shifted & 0xffffffffffffff00UL) > 0xfffffffdffffffffUL;
    long bits = (long)(shifted & 0x1ffffff00UL) | ((long)(base < 0) << 34) | ((long)guard << 33);
    bits |= (long)(bits != 0) << 7;
    const long value = (bits - ((bits >> 34) << 35)) >> 7;
    return (uint)(clamp(((value * p.z) >> 22) + 16L * p.w, 0L, 0xffffffL) >> 8);
}

inline uint pack_bytes(uint4 a) {
    return a.x | (a.y << 8) | (a.z << 16) | (a.w << 24);
}

inline uint2 encode(int4 low, int4 high, __global const int4* fi) {
    const uint4 code = (uint4)(requantize(low.x, high.x, fi[0]),
                               requantize(low.y, high.y, fi[1]),
                               requantize(low.z, high.z, fi[2]),
                               requantize(low.w, high.w, fi[3]));
    return (uint2)(pack_bytes(code & 255u), pack_bytes(code >> 8));
}

inline void add_dot(uint2 a, uint4 b, __private int4* low, __private int4* high) {
    low->x = dot_acc_sat_4x8packed_us_int(a.x, b.x, low->x);
    low->y = dot_acc_sat_4x8packed_us_int(a.x, b.y, low->y);
    low->z = dot_acc_sat_4x8packed_us_int(a.x, b.z, low->z);
    low->w = dot_acc_sat_4x8packed_us_int(a.x, b.w, low->w);
    high->x = dot_acc_sat_4x8packed_us_int(a.y, b.x, high->x);
    high->y = dot_acc_sat_4x8packed_us_int(a.y, b.y, high->y);
    high->z = dot_acc_sat_4x8packed_us_int(a.y, b.z, high->z);
    high->w = dot_acc_sat_4x8packed_us_int(a.y, b.w, high->w);
}

__kernel void convolution(__global const uint2* input, __global const uint4* weights,
                          __global const int4* params, __global uint2* output,
                          int h, int w, int cin, int cout, int ow, int kernel_size,
                          int stride, int pad) {
    const int thread = get_global_id(0);
    const int ox = 2 * (thread / cout), group = thread % cout;
    const int oy = get_global_id(1);
    const int y0 = oy * stride - pad, x0 = ox * stride - pad;
    const int second_offset = stride * cin;
    __global const uint4* kernel_weights = weights + group * kernel_size * kernel_size * cin;
    int4 low_a = (int4)0, high_a = (int4)0;
    int4 low_b = (int4)0, high_b = (int4)0;
    for (int ky = 0; ky < kernel_size; ++ky) {
        const int iy = y0 + ky;
        if (iy < 0 || iy >= h) continue;
        __global const uint2* row = input + iy * w * cin;
        for (int kx = 0; kx < kernel_size; ++kx) {
            const int ix = x0 + kx;
            const bool valid_a = ix >= 0 && ix < w;
            const bool valid_b = ix + stride >= 0 && ix + stride < w;
            const int start = ix * cin;
            __global const uint4* tap = kernel_weights + (ky * kernel_size + kx) * cin;
            for (int i = 0; i < cin; ++i) {
                const uint4 b = tap[i];
                const uint2 a0 = valid_a ? row[start + i] : (uint2)0;
                const uint2 a1 = valid_b ? row[start + second_offset + i] : (uint2)0;
                add_dot(a0, b, &low_a, &high_a);
                add_dot(a1, b, &low_b, &high_b);
            }
        }
    }
    __global uint2* result = output + (oy * ow + ox) * cout + group;
    __global const int4* fi = params + group * 4;
    result[0] = encode(low_a, high_a, fi);
    result[cout] = encode(low_b, high_b, fi);
}

inline uint2 select_group(__global const uint2* input, int y, int x, int c,
                          int width, int groups, int depth_to_space) {
    if (!depth_to_space) return input[(y * width + x) * groups + c];
    const int phase = ((y & 1) << 1) | (x & 1);
    return input[((y >> 1) * width + (x >> 1)) * groups + phase * (groups / 4) + c];
}

__kernel void join_activations(__global const uint2* first, __global const uint2* second,
                               __global uint2* output, int groups, int split, int aw, int ag,
                               int ad, int bw, int bg, int bd) {
    const int thread = get_global_id(0), x = thread / groups, c = thread % groups;
    const int y = get_global_id(1);
    output[y * get_global_size(0) + thread] = c < split
        ? select_group(first, y, x, c, aw, ag, ad)
        : select_group(second, y, x, c - split, bw, bg, bd);
}
