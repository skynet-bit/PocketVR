#include "udp_tracking_receiver.h"

#include <cstring>

#ifdef _WIN32
#include <winsock2.h>
#include <ws2tcpip.h>
#pragma comment(lib, "ws2_32.lib")
using socklen_t = int;
#else
#include <arpa/inet.h>
#include <netinet/in.h>
#include <sys/socket.h>
#include <sys/time.h>
#include <unistd.h>
#endif

namespace pocketvr {

UdpTrackingReceiver::~UdpTrackingReceiver() {
    Stop();
}

bool UdpTrackingReceiver::Start(uint16_t port) {
    if (running_.exchange(true)) return true;
    thread_ = std::thread(&UdpTrackingReceiver::RunLoop, this, port);
    return true;
}

void UdpTrackingReceiver::Stop() {
    if (!running_.exchange(false)) return;
    if (thread_.joinable()) {
        thread_.join();
    }
}

bool UdpTrackingReceiver::GetLatest(TrackingPacket& out) const {
    if (!hasPacket_.load(std::memory_order_acquire)) return false;
    std::lock_guard<std::mutex> lock(mutex_);
    out = latest_;
    return true;
}

void UdpTrackingReceiver::RunLoop(uint16_t port) {
#ifdef _WIN32
    WSADATA wsa;
    WSAStartup(MAKEWORD(2, 2), &wsa);
    SOCKET fd = socket(AF_INET, SOCK_DGRAM, IPPROTO_UDP);
    if (fd == INVALID_SOCKET) {
        running_ = false;
        return;
    }
    DWORD timeoutMs = 200;
    setsockopt(fd, SOL_SOCKET, SO_RCVTIMEO, reinterpret_cast<const char*>(&timeoutMs), sizeof(timeoutMs));
#else
    int fd = socket(AF_INET, SOCK_DGRAM, 0);
    if (fd < 0) {
        running_ = false;
        return;
    }
    timeval tv{};
    tv.tv_sec = 0;
    tv.tv_usec = 200000;
    setsockopt(fd, SOL_SOCKET, SO_RCVTIMEO, &tv, sizeof(tv));
#endif

    int reuse = 1;
    setsockopt(fd, SOL_SOCKET, SO_REUSEADDR, reinterpret_cast<const char*>(&reuse), sizeof(reuse));

    sockaddr_in addr{};
    addr.sin_family = AF_INET;
    addr.sin_port = htons(port);
    addr.sin_addr.s_addr = INADDR_ANY;

    if (bind(fd, reinterpret_cast<sockaddr*>(&addr), sizeof(addr)) != 0) {
#ifdef _WIN32
        closesocket(fd);
        WSACleanup();
#else
        close(fd);
#endif
        running_ = false;
        return;
    }

    uint8_t buf[512];
    while (running_.load(std::memory_order_relaxed)) {
        sockaddr_in src{};
        socklen_t srcLen = sizeof(src);
        int n = static_cast<int>(recvfrom(fd, reinterpret_cast<char*>(buf), sizeof(buf), 0,
                                          reinterpret_cast<sockaddr*>(&src), &srcLen));
        if (n < static_cast<int>(sizeof(TrackingPacket))) continue;

        TrackingPacket pkt{};
        std::memcpy(&pkt, buf, sizeof(TrackingPacket));
        if (pkt.magic != kMagicTracking || pkt.version != kProtocolVersion) continue;

        {
            std::lock_guard<std::mutex> lock(mutex_);
            latest_ = pkt;
        }
        hasPacket_.store(true, std::memory_order_release);
        packetCount_.fetch_add(1, std::memory_order_relaxed);
    }

#ifdef _WIN32
    closesocket(fd);
    WSACleanup();
#else
    close(fd);
#endif
}

} // namespace pocketvr
