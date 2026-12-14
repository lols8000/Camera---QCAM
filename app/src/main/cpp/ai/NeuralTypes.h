#pragma once

#include <cstdint>

namespace fireraw::ai {

enum class NeuralBackend : int32_t {
    CPU_NEON = 0,
    VULKAN_GPU = 1
};

/**
 * Tiled inference parameters for Phase 4 NCNN engine.
 * Mandatory tiling prevents OOM on 4 GB Redmi 12 4G devices.
 */
struct TiledInferenceConfig {
    int32_t tileSize = 192;
    int32_t tileOverlap = 16;
    int32_t scaleFactor = 2;
    bool allowVulkan = true;
    int32_t cpuThreads = 4;
};

}  // namespace fireraw::ai
