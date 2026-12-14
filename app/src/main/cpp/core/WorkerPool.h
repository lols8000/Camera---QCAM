#pragma once

#include <algorithm>
#include <array>
#include <atomic>
#include <chrono>
#include <condition_variable>
#include <cstdint>
#include <mutex>
#include <thread>
#include <type_traits>
#include <vector>

#if defined(__linux__) || defined(__ANDROID__)
#include <sys/resource.h>
#endif

namespace fireraw::core {

struct PoolJobTelemetry {
    int32_t workerCount = 0;
    int32_t workerNice = 0;
    float pausedForBurstMs = 0.0f;
    std::array<int32_t, 4> workerStrips{0, 0, 0, 0};
};

/**
 * Persistent background C++20 Worker ThreadPool designed for MediaTek Helio G88
 * (2x Cortex-A75 + 6x Cortex-A55) and Android 15:
 *
 *  - Fixed pool of 3-4 persistent worker threads (never spawned/destroyed per stage or photo).
 *  - Each worker lowers its own Linux scheduling priority to `nice +8` (`setpriority(PRIO_PROCESS, 0, 8)`)
 *    so Camera2 capture, ImageReader, and UI/SurfaceFlinger always preempt heavy post-processing.
 *  - Dynamic `std::atomic<int32_t>` strip/tile work-stealing scheduler (`fetch_add(1)`), letting faster
 *    Cortex-A75 cores naturally consume more strips than Cortex-A55 cores with zero tail stall.
 *  - Cooperative burst pause (`setCapturePriority(true/false)`): between strips, workers suspend on a
 *    condition variable while a Camera2 burst is actively capturing, with an 800 ms safety timeout to
 *    guarantee deadlock freedom even if a caller crashes or forgets to reset.
 */
class PersistentWorkerPool {
public:
    static constexpr int32_t kMaxWorkers = 4;
    static constexpr int32_t kTargetWorkerNice = 8;
    static constexpr int64_t kBurstPauseSafetyTimeoutMs = 800;

    explicit PersistentWorkerPool(int32_t requestedWorkers = defaultWorkerCount())
        : workerCount_(std::clamp(requestedWorkers, 2, kMaxWorkers)) {
        workers_.reserve(static_cast<size_t>(workerCount_));
        for (int32_t idx = 0; idx < workerCount_; ++idx) {
            workers_.emplace_back(&PersistentWorkerPool::workerLoop, this, idx);
        }
        // Wait briefly until all workers have initialized their thread nice value.
        std::unique_lock<std::mutex> lk(workMutex_);
        readyCv_.wait(lk, [&]() { return initializedWorkers_ == workerCount_; });
    }

    ~PersistentWorkerPool() {
        {
            std::lock_guard<std::mutex> plk(pauseMutex_);
            stoppingPause_ = true;
            captureInProgress_.store(false, std::memory_order_release);
        }
        pauseCv_.notify_all();

        {
            std::lock_guard<std::mutex> lk(workMutex_);
            stopping_ = true;
            ++generation_;
        }
        workCv_.notify_all();

        for (auto& th : workers_) {
            if (th.joinable()) {
                th.join();
            }
        }
    }

    PersistentWorkerPool(const PersistentWorkerPool&) = delete;
    PersistentWorkerPool& operator=(const PersistentWorkerPool&) = delete;

    static int32_t defaultWorkerCount() noexcept {
        const uint32_t hc = std::thread::hardware_concurrency();
        if (hc == 0) return kMaxWorkers;
        return std::clamp(static_cast<int32_t>(hc), 2, kMaxWorkers);
    }

    [[nodiscard]] int32_t workerCount() const noexcept { return workerCount_; }
    [[nodiscard]] int32_t workerNice() const noexcept { return actualWorkerNice_.load(std::memory_order_acquire); }
    [[nodiscard]] bool isCaptureInProgress() const noexcept {
        return captureInProgress_.load(std::memory_order_acquire);
    }

    /**
     * Cooperative burst priority hook called from Kotlin via JNI:
     *  - capturing = true  -> workers cooperatively pause between strips (max 800 ms safety timeout)
     *  - capturing = false -> immediately wakes all paused workers to resume background processing
     */
    void setCapturePriority(bool capturing) noexcept {
        {
            std::lock_guard<std::mutex> lk(pauseMutex_);
            const bool prev = captureInProgress_.load(std::memory_order_relaxed);
            captureInProgress_.store(capturing, std::memory_order_release);
            if (capturing && !prev) {
                ++pauseEpoch_;
            }
        }
        if (!capturing) {
            pauseCv_.notify_all();
        }
    }

    /**
     * Resets per-photo telemetry counters (pausedForBurstMs and per-worker strip counts).
     * Call once at the start of each native photo job.
     */
    void resetJobTelemetry() noexcept {
        for (auto& c : workerStripCounts_) {
            c.store(0, std::memory_order_relaxed);
        }
        std::lock_guard<std::mutex> lk(pauseMutex_);
        pausedWallNs_ = 0;
    }

    [[nodiscard]] PoolJobTelemetry getJobTelemetry() const noexcept {
        PoolJobTelemetry t{};
        t.workerCount = workerCount_;
        t.workerNice = actualWorkerNice_.load(std::memory_order_acquire);
        for (int32_t i = 0; i < kMaxWorkers; ++i) {
            t.workerStrips[static_cast<size_t>(i)] = workerStripCounts_[static_cast<size_t>(i)].load(std::memory_order_relaxed);
        }
        {
            std::lock_guard<std::mutex> lk(pauseMutex_);
            t.pausedForBurstMs = static_cast<float>(pausedWallNs_) / 1.0e6f;
        }
        return t;
    }

    /**
     * Executes `fn(int32_t workerIdx, int32_t start, int32_t end)` across dynamic strips of
     * `stripSize` items in `[0, totalItems)` using atomic `fetch_add(1)` scheduling.
     *
     * - Zero thread creation/destruction.
     * - Zero heap allocation per dispatch.
     * - Cooperative pause check between every strip.
     * - If `maxThreads <= 1` or only 1 strip exists, runs inline on the caller thread (`workerIdx = 0`).
     */
    template <typename Fn>
    void parallelForStrips(
        int32_t totalItems,
        int32_t stripSize,
        int32_t maxThreads,
        Fn&& fn
    ) {
        if (totalItems <= 0) return;
        const int32_t safeStrip = std::max(1, stripSize);
        const int32_t totalStrips = (totalItems + safeStrip - 1) / safeStrip;
        const int32_t participants = std::clamp(maxThreads, 1, workerCount_);

        if (participants <= 1 || totalStrips <= 1) {
            for (int32_t s = 0; s < totalStrips; ++s) {
                waitIfCaptureInProgress();
                const int32_t start = s * safeStrip;
                const int32_t end = std::min(totalItems, start + safeStrip);
                fn(0, start, end);
                workerStripCounts_[0].fetch_add(1, std::memory_order_relaxed);
            }
            return;
        }

        using FnType = std::remove_reference_t<Fn>;
        auto trampoline = [](void* ctx, int32_t workerIdx, int32_t start, int32_t end) {
            (*static_cast<FnType*>(ctx))(workerIdx, start, end);
        };

        std::lock_guard<std::mutex> dispatchLock(dispatchMutex_);
        activeTaskCtx_ = static_cast<void*>(&fn);
        activeTaskTrampoline_ = trampoline;
        activeTotalItems_ = totalItems;
        activeStripSize_ = safeStrip;
        activeTotalStrips_ = totalStrips;
        activeParticipants_ = participants;
        nextStrip_.store(0, std::memory_order_relaxed);

        {
            std::lock_guard<std::mutex> lk(workMutex_);
            remainingWorkers_ = participants;
            ++generation_;
        }
        workCv_.notify_all();

        {
            std::unique_lock<std::mutex> lk(workMutex_);
            doneCv_.wait(lk, [&]() { return remainingWorkers_ == 0; });
        }

        activeTaskCtx_ = nullptr;
        activeTaskTrampoline_ = nullptr;
    }

    /**
     * Convenience wrapper for row-oriented passes that do not need `workerIdx`.
     */
    template <typename Fn>
    void parallelForRows(
        int32_t totalRows,
        int32_t stripSize,
        int32_t maxThreads,
        Fn&& fn
    ) {
        parallelForStrips(totalRows, stripSize, maxThreads, [&](int32_t /*workerIdx*/, int32_t y0, int32_t y1) {
            fn(y0, y1);
        });
    }

private:
    static int64_t nowSteadyNs() noexcept {
        return std::chrono::duration_cast<std::chrono::nanoseconds>(
            std::chrono::steady_clock::now().time_since_epoch()
        ).count();
    }

    void waitIfCaptureInProgress() noexcept {
        if (!captureInProgress_.load(std::memory_order_acquire)) {
            return;
        }

        std::unique_lock<std::mutex> lk(pauseMutex_);
        if (!captureInProgress_.load(std::memory_order_acquire) || stoppingPause_) {
            return;
        }
        const uint64_t epoch = pauseEpoch_;
        if (epoch == timedOutEpoch_) {
            // Safety timeout already elapsed for this burst epoch; avoid stalling every strip.
            return;
        }

        if (activePausedWorkers_ == 0) {
            pauseWindowStartNs_ = nowSteadyNs();
        }
        ++activePausedWorkers_;

        const bool resumedNormally = pauseCv_.wait_for(
            lk,
            std::chrono::milliseconds(kBurstPauseSafetyTimeoutMs),
            [&]() {
                return !captureInProgress_.load(std::memory_order_acquire)
                    || stoppingPause_
                    || pauseEpoch_ != epoch;
            }
        );

        if (!resumedNormally && captureInProgress_.load(std::memory_order_acquire) && pauseEpoch_ == epoch) {
            timedOutEpoch_ = epoch;
        }

        --activePausedWorkers_;
        if (activePausedWorkers_ == 0) {
            const int64_t elapsedNs = nowSteadyNs() - pauseWindowStartNs_;
            if (elapsedNs > 0) {
                pausedWallNs_ += elapsedNs;
            }
        }
    }

    void workerLoop(int32_t workerIdx) {
#if defined(__linux__) || defined(__ANDROID__)
        setpriority(PRIO_PROCESS, 0, kTargetWorkerNice);
        const int actual = getpriority(PRIO_PROCESS, 0);
        if (workerIdx == 0) {
            actualWorkerNice_.store(actual, std::memory_order_release);
        }
#else
        if (workerIdx == 0) {
            actualWorkerNice_.store(kTargetWorkerNice, std::memory_order_release);
        }
#endif

        {
            std::lock_guard<std::mutex> lk(workMutex_);
            ++initializedWorkers_;
            if (initializedWorkers_ == workerCount_) {
                readyCv_.notify_all();
            }
        }

        uint64_t seenGen = 0;
        while (true) {
            int32_t participants = 0;
            {
                std::unique_lock<std::mutex> lk(workMutex_);
                workCv_.wait(lk, [&]() { return generation_ != seenGen || stopping_; });
                if (stopping_) return;
                seenGen = generation_;
                participants = activeParticipants_;
            }

            if (workerIdx < participants) {
                const auto trampoline = activeTaskTrampoline_;
                void* const ctx = activeTaskCtx_;
                const int32_t totalItems = activeTotalItems_;
                const int32_t stripSize = activeStripSize_;
                const int32_t totalStrips = activeTotalStrips_;

                while (true) {
                    waitIfCaptureInProgress();
                    const int32_t stripIdx = nextStrip_.fetch_add(1, std::memory_order_relaxed);
                    if (stripIdx >= totalStrips) break;
                    const int32_t start = stripIdx * stripSize;
                    const int32_t end = std::min(totalItems, start + stripSize);
                    trampoline(ctx, workerIdx, start, end);
                    workerStripCounts_[static_cast<size_t>(workerIdx)].fetch_add(1, std::memory_order_relaxed);
                }

                std::lock_guard<std::mutex> lk(workMutex_);
                --remainingWorkers_;
                if (remainingWorkers_ == 0) {
                    doneCv_.notify_one();
                }
            }
        }
    }

    int32_t workerCount_ = kMaxWorkers;
    std::atomic<int32_t> actualWorkerNice_{kTargetWorkerNice};
    std::vector<std::thread> workers_;

    // Dispatch serialization (single active native job; mutex also guards nested/concurrent calls)
    std::mutex dispatchMutex_;
    void* activeTaskCtx_ = nullptr;
    void (*activeTaskTrampoline_)(void*, int32_t, int32_t, int32_t) = nullptr;
    int32_t activeTotalItems_ = 0;
    int32_t activeStripSize_ = 32;
    int32_t activeTotalStrips_ = 0;
    int32_t activeParticipants_ = 0;
    std::atomic<int32_t> nextStrip_{0};

    // Worker synchronization
    std::mutex workMutex_;
    std::condition_variable readyCv_;
    std::condition_variable workCv_;
    std::condition_variable doneCv_;
    int32_t initializedWorkers_ = 0;
    int32_t remainingWorkers_ = 0;
    uint64_t generation_ = 0;
    bool stopping_ = false;

    // Cooperative burst pause state
    std::atomic<bool> captureInProgress_{false};
    mutable std::mutex pauseMutex_;
    std::condition_variable pauseCv_;
    bool stoppingPause_ = false;
    uint64_t pauseEpoch_ = 0;
    uint64_t timedOutEpoch_ = 0;
    int32_t activePausedWorkers_ = 0;
    int64_t pauseWindowStartNs_ = 0;
    int64_t pausedWallNs_ = 0;

    // Per-worker dynamic strip telemetry (proves big.LITTLE load balancing)
    std::array<std::atomic<int32_t>, kMaxWorkers> workerStripCounts_{};
};

inline PersistentWorkerPool& getGlobalWorkerPool() {
    static PersistentWorkerPool pool;
    return pool;
}

}  // namespace fireraw::core
