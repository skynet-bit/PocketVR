# PocketVR

Turn any Android phone into a wireless or USB-connected **PCVR / SteamVR / OpenVR headset** using the **rear camera** for both **6DoF inside-out head tracking** and **hand-tracked VR controllers**.

## What's Included

| Folder | Description |
|--------|-------------|
| [`android/`](android/) | Native Android app (zero external deps): stereo OpenGL ES 3.0 renderer, Brown-Conrady barrel distortion + chromatic aberration, Asynchronous Timewarp (ATW), hardware `MediaCodec` H.264/HEVC decoder, Camera2 rear-camera VIO + YCbCr hand controller tracker, IMU sensor fusion, LAN discovery, MR passthrough, and calibration UI. |
| [`pc-server/`](pc-server/) | Python PC companion bridge server: UDP host discovery (`9944`), TCP control channel (`9945`), 90 Hz tracking receiver (`9946`), SteamVR driver forwarder, and reactive stereo H.264 test stream (`9947`). |
| [`steamvr-driver/`](steamvr-driver/) | C++ OpenVR / SteamVR driver (`IServerTrackedDeviceProvider`): registers an HMD (`IVRDisplayComponent`) and Left/Right hand VR controllers driven by UDP `9946`. |
| [`PROTOCOL.md`](PROTOCOL.md) | Exact little-endian wire protocol shared byte-for-byte across Android (Java), PC server (Python), and SteamVR driver (C++). |
| [`.github/workflows/build-apk.yml`](.github/workflows/build-apk.yml) | GitHub Actions workflow that compiles and signs `PocketVR-debug.apk`, runs Python protocol tests, and builds the SteamVR driver. |

---

## Quick Start

### 1. Build or Download the Android APK

**Option A — GitHub Actions (Automatic):**
Push to `main` or open the **Actions** tab → **Build PocketVR APK & Drivers** → download the **`PocketVR-debug-apk`** artifact.

**Option B — Local CLI build:**
```bash
chmod +x build_apk.sh
./build_apk.sh
adb install -r dist/PocketVR-debug.apk
```

**Option C — Android Studio:**
Open `android/` directly in Android Studio. Optional online upgrades for **ARCore 6DoF** and **MediaPipe 21-joint Hand Landmarker** can be plugged directly into [`TrackingBackend.java`](android/app/src/main/java/com/pocketvr/app/tracking/TrackingBackend.java).

### 2. Run the PC Companion Server

```bash
cd pc-server
pip install -r requirements.txt
python pocketvr_server.py
```

The Android app will automatically discover your PC over Wi-Fi (UDP port `9944`), or tap **USB Mode (`127.0.0.1`)** after running:
```bash
adb reverse tcp:9945 tcp:9945
```
*(For USB tethering UDP streaming, enter the PC's USB tethering IP address in the app.)*

### 3. Build & Register the SteamVR / OpenVR Driver

For full SteamVR game support, build against Valve's [OpenVR SDK](https://github.com/ValveSoftware/openvr):

```bash
cmake -S steamvr-driver -B build/driver \
  -DUSE_REAL_OPENVR=ON \
  -DOPENVR_SDK_DIR=/path/to/openvr
cmake --build build/driver --config Release
```

Register with SteamVR:
```bash
vrpathreg adddriver /path/to/PocketVR/steamvr-driver
```

Then run `pocketvr_server.py --forward-steamvr 127.0.0.1:9946` (or let SteamVR receive UDP `9946` directly from your phone).

---

## Meta Quest-Style VR / MR Home (Before Connecting)

Launching **Enter VR Home** places you in a stereoscopic 3D sanctuary **before** connecting to a PC:
- **Virtual ↔ Mixed Reality toggle:** Switch anytime between 3 virtual environments (**Horizon**, **Midnight**, **Solar**) and live rear-camera **Mixed Reality (MR)** passthrough — right from the launch hub, Quick Settings panel, bottom Dock bar, or **Volume Up**.
- **Move panels with hands:** Pinch or make a fist on any panel's **bottom grab pill** or **top header bar** to drag it smoothly in 3D space (panels automatically face you).
- **Scale panels with hands:** Either drag the **bottom-right corner grip (`↘`)** with one hand, OR **pinch with both hands** simultaneously to scale smoothly (`55%–185%`).
- **Click & Connect:** Point and pinch buttons on the **SteamVR / PC Connect** panel to pick a LAN-discovered PC, switch to USB mode, choose resolution/FPS presets, and click **CONNECT TO PC**.

## Rear-Camera Controls

| Gesture / Action | VR Home / Controller Mapping |
|------------------|------------------------------|
| **Head rotation + room optical flow** | 6DoF HMD pose (OpenVR `+X` right, `+Y` up, `-Z` forward) |
| **Index pinch (2 tips / contraction)** | Click Home UI / Trigger (`0..1` + click) + virtual thumbstick drag |
| **Pinch panel grab bar / header** | Move floating UI panel in 3D space |
| **Corner grip `↘` or 2-hand pinch** | Scale floating UI panel (`55%–185%`) |
| **Fist (closed hand)** | Grip / Grab (`0..1` + click) |
| **Point (1 extended tip)** | Laser aim / ready trigger |
| **Open palm raised high** | System / Menu button |
| **Volume Down / Double-tap in VR** | Recenter orientation, playspace & Home panel layout |
| **Volume Up in VR** | Toggle Virtual Home (VR) ↔ Mixed Reality (MR) passthrough |
