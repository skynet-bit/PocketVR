#include "openvr_compat.h"
#include "protocol.h"
#include "udp_tracking_receiver.h"

#include <cmath>
#include <cstdio>
#include <cstring>

#if defined(_WIN32)
#define HMD_DLL_EXPORT extern "C" __declspec(dllexport)
#else
#define HMD_DLL_EXPORT extern "C" __attribute__((visibility("default")))
#endif

namespace pocketvr {

static vr::DriverPose_t MakeDefaultPose() {
    vr::DriverPose_t p{};
    p.poseTimeOffset = 0.011; // ~11ms prediction offset
    p.qWorldFromDriverRotation = {1.0, 0.0, 0.0, 0.0};
    p.qDriverFromHeadRotation = {1.0, 0.0, 0.0, 0.0};
    p.qRotation = {1.0, 0.0, 0.0, 0.0};
    p.result = vr::TrackingResult_Running_OK;
    p.poseIsValid = true;
    p.deviceIsConnected = true;
    return p;
}

class PocketVrHmd final : public vr::ITrackedDeviceServerDriver, public vr::IVRDisplayComponent {
public:
    explicit PocketVrHmd(UdpTrackingReceiver* rx) : rx_(rx) {}

    vr::EVRInitError Activate(uint32_t unObjectId) override {
        objectId_ = unObjectId;
        return vr::VRInitError_None;
    }

    void Deactivate() override { objectId_ = vr::k_unTrackedDeviceIndexInvalid; }
    void EnterStandby() override {}

    void* GetComponent(const char* name) override {
        if (std::strcmp(name, vr::IVRDisplayComponent_Version) == 0) {
            return static_cast<vr::IVRDisplayComponent*>(this);
        }
        return nullptr;
    }

    void DebugRequest(const char*, char* resp, uint32_t size) override {
        if (resp && size > 0) resp[0] = '\0';
    }

    vr::DriverPose_t GetPose() override {
        vr::DriverPose_t pose = MakeDefaultPose();
        TrackingPacket pkt{};
        if (rx_ && rx_->GetLatest(pkt)) {
            pose.vecPosition[0] = pkt.headPos[0];
            pose.vecPosition[1] = pkt.headPos[1];
            pose.vecPosition[2] = pkt.headPos[2];
            pose.qRotation.x = pkt.headQuat[0];
            pose.qRotation.y = pkt.headQuat[1];
            pose.qRotation.z = pkt.headQuat[2];
            pose.qRotation.w = pkt.headQuat[3];
            pose.vecVelocity[0] = pkt.headLinVel[0];
            pose.vecVelocity[1] = pkt.headLinVel[1];
            pose.vecVelocity[2] = pkt.headLinVel[2];
            pose.vecAngularVelocity[0] = pkt.headAngVel[0];
            pose.vecAngularVelocity[1] = pkt.headAngVel[1];
            pose.vecAngularVelocity[2] = pkt.headAngVel[2];
            pose.poseIsValid = (pkt.flags & kFlagHeadValid) != 0;
        } else {
            pose.vecPosition[1] = 1.62;
        }
        return pose;
    }

    // IVRDisplayComponent
    void GetWindowBounds(int32_t* x, int32_t* y, uint32_t* w, uint32_t* h) override {
        *x = 0; *y = 0; *w = renderWidth_; *h = renderHeight_;
    }
    bool IsDisplayOnDesktop() override { return false; }
    bool IsDisplayRealDisplay() override { return false; }
    void GetRecommendedRenderTargetSize(uint32_t* w, uint32_t* h) override {
        *w = renderWidth_ / 2; *h = renderHeight_;
    }
    void GetEyeOutputViewport(vr::EVREye eye, uint32_t* x, uint32_t* y, uint32_t* w, uint32_t* h) override {
        *y = 0; *w = renderWidth_ / 2; *h = renderHeight_;
        *x = (eye == vr::Eye_Left) ? 0 : (renderWidth_ / 2);
    }
    void GetProjectionRaw(vr::EVREye, float* l, float* r, float* t, float* b) override {
        // ~95 deg symmetric FOV
        *l = -1.09f; *r = 1.09f; *t = -1.09f; *b = 1.09f;
    }
    vr::DistortionCoordinates_t ComputeDistortion(vr::EVREye, float u, float v) override {
        // Distortion is applied on Android GPU shader to preserve bandwidth and support ATW
        vr::DistortionCoordinates_t out{};
        out.rfRed[0] = u;   out.rfRed[1] = v;
        out.rfGreen[0] = u; out.rfGreen[1] = v;
        out.rfBlue[0] = u;  out.rfBlue[1] = v;
        return out;
    }

private:
    UdpTrackingReceiver* rx_;
    uint32_t objectId_ = vr::k_unTrackedDeviceIndexInvalid;
    uint32_t renderWidth_ = 1920;
    uint32_t renderHeight_ = 1080;
};

class PocketVrController final : public vr::ITrackedDeviceServerDriver {
public:
    PocketVrController(UdpTrackingReceiver* rx, bool isRight) : rx_(rx), isRight_(isRight) {}

    vr::EVRInitError Activate(uint32_t unObjectId) override {
        objectId_ = unObjectId;
        return vr::VRInitError_None;
    }
    void Deactivate() override { objectId_ = vr::k_unTrackedDeviceIndexInvalid; }
    void EnterStandby() override {}
    void* GetComponent(const char*) override { return nullptr; }
    void DebugRequest(const char*, char* resp, uint32_t size) override {
        if (resp && size > 0) resp[0] = '\0';
    }

    vr::DriverPose_t GetPose() override {
        vr::DriverPose_t pose = MakeDefaultPose();
        TrackingPacket pkt{};
        if (rx_ && rx_->GetLatest(pkt)) {
            const HandState& h = isRight_ ? pkt.right : pkt.left;
            pose.poseIsValid = (h.tracked != 0);
            pose.vecPosition[0] = h.pos[0];
            pose.vecPosition[1] = h.pos[1];
            pose.vecPosition[2] = h.pos[2];
            pose.qRotation.x = h.quat[0];
            pose.qRotation.y = h.quat[1];
            pose.qRotation.z = h.quat[2];
            pose.qRotation.w = h.quat[3];
            pose.result = h.tracked ? vr::TrackingResult_Running_OK : vr::TrackingResult_Uninitialized;
        } else {
            pose.poseIsValid = false;
            pose.result = vr::TrackingResult_Uninitialized;
        }
        return pose;
    }

    bool IsRight() const { return isRight_; }

private:
    UdpTrackingReceiver* rx_;
    bool isRight_;
    uint32_t objectId_ = vr::k_unTrackedDeviceIndexInvalid;
};

class PocketVrProvider final : public vr::IServerTrackedDeviceProvider {
public:
    vr::EVRInitError Init(vr::IVRDriverContext*) override {
        rx_.Start(kTrackingPort);
        hmd_ = new PocketVrHmd(&rx_);
        left_ = new PocketVrController(&rx_, false);
        right_ = new PocketVrController(&rx_, true);
        // When built with USE_REAL_OPENVR, register devices with vr::VRServerDriverHost()->TrackedDeviceAdded(...)
        // and update poses + VRDriverInput() components each RunFrame().
        return vr::VRInitError_None;
    }

    void Cleanup() override {
        rx_.Stop();
        delete hmd_; hmd_ = nullptr;
        delete left_; left_ = nullptr;
        delete right_; right_ = nullptr;
    }

    const char* const* GetInterfaceVersions() override {
        static const char* const versions[] = {
            vr::IServerTrackedDeviceProvider_Version,
            nullptr,
        };
        return versions;
    }

    void RunFrame() override {
        // Real SteamVR builds push updated poses & hand-controller trigger/grip/button states via:
        //   vr::VRServerDriverHost()->TrackedDevicePoseUpdated(id, dev->GetPose(), sizeof(vr::DriverPose_t));
        //   vr::VRDriverInput()->UpdateScalarComponent(triggerHandle, hand.trigger, 0);
        //   vr::VRDriverInput()->UpdateBooleanComponent(menuHandle, (hand.buttons & kBtnMenu) != 0, 0);
    }

    bool ShouldBlockStandbyMode() override { return false; }
    void EnterStandby() override {}
    void LeaveStandby() override {}

private:
    UdpTrackingReceiver rx_;
    PocketVrHmd* hmd_ = nullptr;
    PocketVrController* left_ = nullptr;
    PocketVrController* right_ = nullptr;
};

} // namespace pocketvr

static pocketvr::PocketVrProvider g_provider;

HMD_DLL_EXPORT void* HmdDriverFactory(const char* interfaceName, int* returnCode) {
    if (std::strcmp(interfaceName, vr::IServerTrackedDeviceProvider_Version) == 0) {
        if (returnCode) *returnCode = vr::VRInitError_None;
        return &g_provider;
    }
    if (returnCode) *returnCode = vr::VRInitError_IPC_InterfaceNotFound;
    return nullptr;
}
