#pragma once

#include <cstdint>

namespace fireraw::burst {

/**
 * Configuration for Phase 3 multi-frame alignment and HDR+/MFSR fusion.
 * Defaults tuned for MediaTek Helio G88 (ARM64) and 4 GB RAM ceiling.
 */
struct BurstMergeConfig {
    int32_t tileSize = 32;
    int32_t pyramidLevels = 4;
    int32_t maxSearchRadius = 16;
    float ghostRejectionThreshold = 0.08f;
    int32_t workerThreads = 6;
};

struct FrameQualityMetric {
    int32_t frameIndex = 0;
    double sharpnessScore = 0.0;
    int64_t timestampNs = 0;
};

}  // namespace fireraw::burst
