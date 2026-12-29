#pragma once

// Minimal OpenVR driver compatibility header used ONLY when compiling without Valve's OpenVR SDK.
// Pass -DUSE_REAL_OPENVR=ON with -DOPENVR_SDK_DIR=/path/to/openvr to link against SteamVR directly.

#ifdef USE_REAL_OPENVR
#include <openvr_driver.h>
#else

#include <cstdint>
#include <cstring>

namespace vr {

using TrackedDeviceIndex_t = uint32_t;
using PropertyContainerHandle_t = uint64_t;
using VRInputComponentHandle_t = uint64_t;

static constexpr uint32_t k_unTrackedDeviceIndexInvalid = 0xFFFFFFFFu;
static constexpr uint32_t k_unTrackedDeviceIndex_Hmd = 0;

enum EVRInitError {
    VRInitError_None = 0,
    VRInitError_Driver_Failed = 200,
    VRInitError_IPC_InterfaceNotFound = 105,
};

enum ETrackedDeviceClass {
    TrackedDeviceClass_Invalid = 0,
    TrackedDeviceClass_HMD = 1,
    TrackedDeviceClass_Controller = 2,
};

enum ETrackedControllerRole {
    TrackedControllerRole_Invalid = 0,
    TrackedControllerRole_LeftHand = 1,
    TrackedControllerRole_RightHand = 2,
};

enum EVREye {
    Eye_Left = 0,
    Eye_Right = 1,
};

enum ETrackingResult {
    TrackingResult_Running_OK = 200,
    TrackingResult_Calibrating_InProgress = 100,
    TrackingResult_Uninitialized = 1,
};

struct HmdQuaternion_t { double w, x, y, z; };
struct HmdVector2_t { float v[2]; };
struct HmdVector3_t { float v[3]; };
struct HmdMatrix34_t { float m[3][4]; };

struct DistortionCoordinates_t {
    float rfRed[2];
    float rfGreen[2];
    float rfBlue[2];
};

struct DriverPose_t {
    double poseTimeOffset = 0.0;
    HmdQuaternion_t qWorldFromDriverRotation{1, 0, 0, 0};
    double vecWorldFromDriverTranslation[3]{0, 0, 0};
    HmdQuaternion_t qDriverFromHeadRotation{1, 0, 0, 0};
    double vecDriverFromHeadTranslation[3]{0, 0, 0};
    double vecPosition[3]{0, 0, 0};
    double vecVelocity[3]{0, 0, 0};
    double vecAcceleration[3]{0, 0, 0};
    HmdQuaternion_t qRotation{1, 0, 0, 0};
    double vecAngularVelocity[3]{0, 0, 0};
    double vecAngularAcceleration[3]{0, 0, 0};
    ETrackingResult result = TrackingResult_Running_OK;
    bool poseIsValid = false;
    bool willDriftInYaw = false;
    bool shouldApplyHeadModel = false;
    bool deviceIsConnected = false;
};

struct VREvent_t {
    uint32_t eventType = 0;
    TrackedDeviceIndex_t trackedDeviceIndex = 0;
};

enum ETrackedDeviceProperty {
    Prop_ModelNumber_String = 1001,
    Prop_SerialNumber_String = 1002,
    Prop_RenderModelName_String = 1003,
    Prop_ControllerRoleHint_Int32 = 3007,
    Prop_InputProfilePath_String = 1037,
    Prop_UserIpdMeters_Float = 2003,
    Prop_SecondsFromVsyncToPhotons_Float = 2011,
    Prop_DisplayFrequency_Float = 2002,
    Prop_CurrentUniverseId_Uint64 = 2004,
    Prop_IsOnDesktop_Bool = 2007,
};

static constexpr const char* IVRDisplayComponent_Version = "IVRDisplayComponent_002";
static constexpr const char* IServerTrackedDeviceProvider_Version = "IServerTrackedDeviceProvider_004";

class IVRDisplayComponent {
public:
    virtual ~IVRDisplayComponent() = default;
    virtual void GetWindowBounds(int32_t* pnX, int32_t* pnY, uint32_t* pnWidth, uint32_t* pnHeight) = 0;
    virtual bool IsDisplayOnDesktop() = 0;
    virtual bool IsDisplayRealDisplay() = 0;
    virtual void GetRecommendedRenderTargetSize(uint32_t* pnWidth, uint32_t* pnHeight) = 0;
    virtual void GetEyeOutputViewport(EVREye eEye, uint32_t* pnX, uint32_t* pnY, uint32_t* pnWidth, uint32_t* pnHeight) = 0;
    virtual void GetProjectionRaw(EVREye eEye, float* pfLeft, float* pfRight, float* pfTop, float* pfBottom) = 0;
    virtual DistortionCoordinates_t ComputeDistortion(EVREye eEye, float fU, float fV) = 0;
};

class ITrackedDeviceServerDriver {
public:
    virtual ~ITrackedDeviceServerDriver() = default;
    virtual EVRInitError Activate(uint32_t unObjectId) = 0;
    virtual void Deactivate() = 0;
    virtual void EnterStandby() = 0;
    virtual void* GetComponent(const char* pchComponentNameAndVersion) = 0;
    virtual void DebugRequest(const char* pchRequest, char* pchResponseBuffer, uint32_t unResponseBufferSize) = 0;
    virtual DriverPose_t GetPose() = 0;
};

class IVRDriverContext {
public:
    virtual ~IVRDriverContext() = default;
    virtual void* GetGenericInterface(const char*, EVRInitError* peError = nullptr) {
        if (peError) *peError = VRInitError_None;
        return nullptr;
    }
};

class IServerTrackedDeviceProvider {
public:
    virtual ~IServerTrackedDeviceProvider() = default;
    virtual EVRInitError Init(IVRDriverContext* pDriverContext) = 0;
    virtual void Cleanup() = 0;
    virtual const char* const* GetInterfaceVersions() = 0;
    virtual void RunFrame() = 0;
    virtual bool ShouldBlockStandbyMode() = 0;
    virtual void EnterStandby() = 0;
    virtual void LeaveStandby() = 0;
};

} // namespace vr
#endif
