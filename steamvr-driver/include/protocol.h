#pragma once

#include <cstdint>

namespace pocketvr {

constexpr uint16_t kDiscoveryPort = 9944;
constexpr uint16_t kControlPort   = 9945;
constexpr uint16_t kTrackingPort  = 9946;
constexpr uint16_t kVideoPort     = 9947;

constexpr uint32_t kMagicTracking = 0x54525650u; // "PVRT"
constexpr uint32_t kMagicVideo    = 0x56525650u; // "PVRV"
constexpr uint16_t kProtocolVersion = 1;

constexpr uint16_t kFlagHeadValid    = 1u << 0;
constexpr uint16_t kFlagLeftTracked  = 1u << 1;
constexpr uint16_t kFlagRightTracked = 1u << 2;
constexpr uint16_t kFlagRecenter     = 1u << 3;
constexpr uint16_t kFlagCameraActive = 1u << 4;

constexpr uint16_t kBtnTriggerClick = 1u << 0;
constexpr uint16_t kBtnGripClick    = 1u << 1;
constexpr uint16_t kBtnPrimary      = 1u << 2;
constexpr uint16_t kBtnSecondary    = 1u << 3;
constexpr uint16_t kBtnMenu         = 1u << 4;
constexpr uint16_t kBtnThumbClick   = 1u << 5;
constexpr uint16_t kBtnTriggerTouch = 1u << 6;
constexpr uint16_t kBtnGripTouch    = 1u << 7;

#pragma pack(push, 1)

struct HandState {
    uint8_t tracked;
    uint8_t gesture;
    uint16_t buttons;
    float pos[3];
    float quat[4]; // x, y, z, w
    float trigger;
    float grip;
    float thumbX;
    float thumbY;
    float fingerCurls[5];
};
static_assert(sizeof(HandState) == 68, "HandState must be 68 bytes");

struct TrackingPacket {
    uint32_t magic;
    uint16_t version;
    uint16_t flags;
    uint32_t sequence;
    uint64_t timestampNs;
    uint32_t trackingMode;
    float headPos[3];
    float headQuat[4];   // x, y, z, w
    float headLinVel[3];
    float headAngVel[3];
    HandState left;
    HandState right;
    float cameraFrameMs;
    float batteryPct;
};
static_assert(sizeof(TrackingPacket) == 220, "TrackingPacket must be 220 bytes");

struct VideoPacketHeader {
    uint32_t magic;
    uint32_t frameId;
    uint16_t fragIndex;
    uint16_t fragCount;
    uint32_t flags;
    uint32_t payloadLen;
    float renderQuat[4];
};
static_assert(sizeof(VideoPacketHeader) == 36, "VideoPacketHeader must be 36 bytes");

#pragma pack(pop)

} // namespace pocketvr
