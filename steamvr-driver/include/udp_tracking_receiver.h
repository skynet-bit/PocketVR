#pragma once

#include "protocol.h"
#include <atomic>
#include <mutex>
#include <thread>

namespace pocketvr {

class UdpTrackingReceiver {
public:
    UdpTrackingReceiver() = default;
    ~UdpTrackingReceiver();

    bool Start(uint16_t port = kTrackingPort);
    void Stop();

    bool GetLatest(TrackingPacket& out) const;
    uint64_t PacketCount() const { return packetCount_.load(std::memory_order_relaxed); }

private:
    void RunLoop(uint16_t port);

    std::atomic<bool> running_{false};
    std::atomic<bool> hasPacket_{false};
    std::atomic<uint64_t> packetCount_{0};
    std::thread thread_;
    mutable std::mutex mutex_;
    TrackingPacket latest_{};
};

} // namespace pocketvr
