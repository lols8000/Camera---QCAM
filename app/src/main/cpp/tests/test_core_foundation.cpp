#include <cassert>
#include <cmath>
#include <cstdint>
#include <iostream>
#include <vector>

#include "LinearImage.h"

int main() {
    constexpr int32_t W = 64;
    constexpr int32_t H = 64;

    // Flat field should have zero sharpness score
    std::vector<uint16_t> flat(W * H, 512);
    const double flatScore = fireraw::core::computeRawCenterSharpness(flat.data(), W, H, W);
    assert(flatScore == 0.0);

    // High-contrast Bayer checkerboard should have strong positive sharpness score
    std::vector<uint16_t> sharp(W * H, 100);
    for (int32_t y = 0; y < H; ++y) {
        for (int32_t x = 0; x < W; ++x) {
            if (((x / 2) + (y / 2)) % 2 == 0) {
                sharp[y * W + x] = 900;
            }
        }
    }
    const double sharpScore = fireraw::core::computeRawCenterSharpness(sharp.data(), W, H, W);
    assert(sharpScore > 1000.0);

    std::cout << "FireRAW Phase 1 C++ core foundation test PASSED (sharpScore="
              << sharpScore << ")\n";
    return 0;
}
