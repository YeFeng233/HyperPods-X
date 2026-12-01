#pragma once

#include <stddef.h>
#include <stdint.h>

#include <array>
#include <atomic>
#include <memory>
#include <mutex>

namespace port {

// Binaural rendering before AAC-ELD encoding with the device's own Dolby Spatializer, used as a
// client of the AIDL audio effect HAL (the effect runs in the audio HAL process, as it does for
// the system Spatializer). One FMQ round trip per encoder frame; a frame that cannot be processed
// passes through unchanged.
class DolbyHalStage {
public:
    DolbyHalStage();
    ~DolbyHalStage();

    // Creates and starts the effect for one encoder session.
    bool start(uint32_t sample_rate, size_t frames);
    void stop();
    // In-place on interleaved stereo Q8.23 samples.
    void process(int32_t* pcm, size_t frames);

    void set_enabled(bool enabled);
    void set_pose(const std::array<float, 3>& radians, int64_t captured_ms);
    bool ready() const { return ready_.load(std::memory_order_acquire); }
    bool rendering() const;
    bool tracking() const;

private:
    struct Session;
    std::mutex mutex_;
    std::unique_ptr<Session> session_;
    std::atomic<bool> enabled_{false};
    std::atomic<bool> ready_{false};
    std::atomic<uint32_t> generation_{0};
    std::atomic<int64_t> active_ms_{0};
    std::atomic<int64_t> last_rendered_ms_{0};
    std::atomic<int64_t> last_pose_applied_ms_{0};
    std::mutex pose_mutex_;
    std::array<float, 3> pose_{};
    int64_t captured_ms_ = 0;
};

}  // namespace port
