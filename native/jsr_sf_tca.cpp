#include <algorithm>
#include <array>
#include <cmath>
#include <thread>

namespace {
constexpr int patch = 20, pad = 4, window = patch + 2 * pad, margin = patch / 2 + pad + 2;
constexpr int step = 32;

struct Weights {
    int start;
    std::array<double, 4> weights;
};

Weights cubic(double displacement) {
    int whole = static_cast<int>(std::floor(displacement));
    double x = displacement - whole, x2 = x*x, x3 = x2*x;
    return {pad + whole - 1, {-0.5*x+x2-0.5*x3, 1-2.5*x2+1.5*x3,
                              0.5*x+2*x2-1.5*x3, -0.5*x2+0.5*x3}};
}

using Window = std::array<float, window * window>;
using Horizontal = std::array<double, window * patch>;

void horizontal(const Window& image, const Weights& shift, Horizontal& out) {
    const auto& k = shift.weights;
    for (int y = 0; y < window; ++y) {
        const float* p = image.data() + y * window + shift.start;
        for (int x = 0; x < patch; ++x)
            out[y * patch + x] = k[0]*p[x] + k[1]*p[x+1] + k[2]*p[x+2] + k[3]*p[x+3];
    }
}

double ncc(const Window& green, const Window& colour, double s, double ux, double uy) {
    const auto gY = cubic(-s * uy * 0.5), cY = cubic(s * uy * 0.5);
    const auto& g = gY.weights;
    const auto& c = cY.weights;
    Horizontal hg, hc;
    horizontal(green, cubic(-s * ux * 0.5), hg);
    horizontal(colour, cubic(s * ux * 0.5), hc);
    double sg = 0, sc = 0, sgg = 0, scc = 0, sgc = 0;
    for (int y = 0; y < patch; ++y) {
        auto a = hg.data() + (y + gY.start) * patch;
        auto b = hc.data() + (y + cY.start) * patch;
        for (int x = 0; x < patch; ++x) {
            double vg = g[0]*a[x] + g[1]*a[x+patch] + g[2]*a[x+2*patch] + g[3]*a[x+3*patch];
            double vc = c[0]*b[x] + c[1]*b[x+patch] + c[2]*b[x+2*patch] + c[3]*b[x+3*patch];
            sg += vg; sc += vc; sgg += vg*vg; scc += vc*vc; sgc += vg*vc;
        }
    }
    constexpr double pixels = patch * patch;
    const double mg = sg / pixels, mc = sc / pixels;
    const double vg = sgg - pixels*mg*mg, vc = scc - pixels*mc*mc;
    return vg <= 1e-6 || vc <= 1e-6 ? -1 : (sgc - pixels*mg*mc)/std::sqrt(vg*vc);
}

template<size_t N>
int best_shift(std::array<double, N>& scores, const Window& green, const Window& colour,
               double first, double spacing, double ux, double uy) {
    for (size_t i = 0; i < N; ++i) scores[i] = ncc(green, colour, first + spacing * i, ux, uy);
    return static_cast<int>(std::max_element(scores.begin(), scores.end()) - scores.begin());
}

double refine(double left, double mid, double right, double minCurvature) {
    double denom = left - 2*mid + right;
    return denom < minCurvature ? std::clamp(0.5*(left-right)/denom, -0.75, 0.75) : 0.0;
}
}  // namespace

// Compare radial derivatives on the same patch lattice as classic_tca.py.
extern "C" void jsr_tca_patches(const float* cx, const float* cy, const float* gx, const float* gy,
                                const float* peaks, int py, int px, int h, int w, double saturation,
                                double* radii, double* shifts, double* weights) {
    const int width = w / 2, height = h / 2;
    if (width <= 2 * margin || height <= 2 * margin) return;
    const int nx = (width - 2 * margin) / step + 1, ny = (height - 2 * margin) / step + 1;
    const double ox = 0.5*(w-1), oy = 0.5*(h-1), limit = std::hypot(ox, oy);
    constexpr int workers = 4;
    auto scan = [&](int lane) {
        for (int cell = lane; cell < nx * ny; cell += workers) {
            const int x = margin + cell % nx * step, y = margin + cell / nx * step;
            const double dx = 2.0*x + px - ox, dy = 2.0*y + py - oy;
            const double radius = std::hypot(dx, dy);
            if (radius < 0.18*limit) continue;
            const double ux = dx/radius, uy = dy/radius;
            double peak = 0, radial = 0, tangential = 0;
            for (int j = y - patch/2; j < y + patch/2; ++j) {
                for (int i = x - patch/2; i < x + patch/2; ++i) {
                    int k = j*width+i;
                    peak = std::max(peak, double(peaks[k]));
                    double r = gx[k]*ux + gy[k]*uy, t = -gx[k]*uy + gy[k]*ux;
                    radial += r*r;
                    tangential += t*t;
                }
            }
            if (peak > saturation || radial < 48.0*patch*patch || radial < 0.5*tangential) continue;
            Window green, colour;
            const float a = ux, b = uy;
            for (int j = 0; j < window; ++j) {
                for (int i = 0; i < window; ++i) {
                    int k = (y-patch/2-pad+j)*width + x-patch/2-pad+i;
                    green[j*window+i] = gx[k]*a + gy[k]*b;
                    colour[j*window+i] = cx[k]*a + cy[k]*b;
                }
            }
            std::array<double, 17> coarse;
            int best = best_shift(coarse, green, colour, -2.0, 0.25, ux, uy);
            if (best == 0 || best == 16 || coarse[best] < 0.90) continue;
            const double left = coarse[best-1], mid = coarse[best], right = coarse[best+1];
            if (left - 2*mid + right >= -1e-7) continue;
            double s = -2.0 + 0.25*(best + refine(left, mid, right, -1e-7));
            std::array<double, 5> fine;
            best = best_shift(fine, green, colour, s - 0.08, 0.04, ux, uy);
            double fraction = best > 0 && best < 4 ? refine(fine[best-1], fine[best], fine[best+1], -1e-9) : 0.0;
            s += 0.04*(best - 2 + fraction);
            radii[cell] = radius/limit;
            shifts[cell] = 2.0*s;
            weights[cell] = fine[best]*std::sqrt(radial/(patch*patch));
        }
    };
    std::array<std::thread, workers-1> threads;
    for (int i = 1; i < workers; ++i) threads[i-1] = std::thread(scan, i);
    scan(0);
    for (auto& thread : threads) thread.join();
}
