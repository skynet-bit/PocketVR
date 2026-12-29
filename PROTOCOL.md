# PocketVR Wire Protocol (v1)

All multi-byte integers and IEEE-754 floats are **little-endian**.

## Network Ports

| Port | Transport | Direction | Purpose |
|------|-----------|-----------|---------|
| `9944` | UDP | PC → Broadcast / Android | Host discovery beacon (JSON every 1s) |
| `9945` | TCP | Bidirectional | Control channel (newline-delimited JSON) |
| `9946` | UDP | Android → PC | 6DoF Head + L/R Hand controller tracking (90 Hz) |
| `9947` | UDP | PC → Android | Fragmented H.264/HEVC stereo video stream + render quaternion |

> **USB Wired Low-Latency Mode:** Connect phone via USB, enable USB debugging, run:
> `adb reverse tcp:9945 tcp:9945` and use **USB Tethering** (or forward LAN IP) for UDP `9946`/`9947`. The app also supports direct USB tethering host IP auto-selection (`127.0.0.1` TCP / gateway IP UDP).

---

## 1. Discovery Beacon (`UDP 9944`)

UTF-8 JSON payload broadcast once per second by the PC companion server:

```json
{
  "magic": "POCKETVR",
  "version": 1,
  "name": "GAMING-PC",
  "controlPort": 9945,
  "trackingPort": 9946,
  "videoPort": 9947,
  "codec": "h264",
  "steamvr": false
}
```

---

## 2. Control Channel (`TCP 9945`)

Newline-delimited JSON messages (`\n`).

### Client → Server
- `hello`:
  ```json
  {"type":"hello","version":1,"device":"Pixel 8","width":1920,"height":1080,"fps":60,"bitrate":12000000,"codec":"h264","ipd":0.064,"fov":95.0,"videoPort":9947}
  ```
- `recenter`: `{"type":"recenter"}`
- `ping`: `{"type":"ping","t":123456789}`
- `config`: `{"type":"config","bitrate":15000000,"fps":72}`
- `stop`: `{"type":"stop"}`

### Server → Client
- `welcome`:
  ```json
  {"type":"welcome","version":1,"sessionId":"abc123","width":1920,"height":1080,"fps":60,"codec":"h264","mode":"synthetic_vr"}
  ```
- `pong`: `{"type":"pong","t":123456789}`
- `status`: `{"type":"status","steamvr":false,"fps":60.0,"bitrateMbps":8.2}`

---

## 3. Tracking Packet (`UDP 9946`, 220 bytes fixed)

Coordinate system matches **OpenVR right-handed space**: `+X` right, `+Y` up, `-Z` forward, units in **meters** and **radians/s**.

Struct layout (`<IHHII` wait — exact: `<IHHQI 13f BBH13f BBH13f IF`? Let's list exact offsets):

| Offset | Size | Type | Field |
|--------|------|------|-------|
| 0 | 4 | `uint32` | `magic` = `0x54525650` (ASCII `PVRT`) |
| 4 | 2 | `uint16` | `version` = `1` |
| 6 | 2 | `uint16` | `flags` (bit0=headValid, bit1=leftTracked, bit2=rightTracked, bit3=recenter, bit4=cameraActive) |
| 8 | 4 | `uint32` | `sequence` |
| 12 | 8 | `uint64` | `timestampNs` |
| 20 | 4 | `uint32` | `trackingMode` (0=VIO+Hands, 1=IMU+Hands, 2=IMU Only, 3=ARCore+MediaPipe) |
| 24 | 12 | `float[3]` | `headPos` (x, y, z meters) |
| 36 | 16 | `float[4]` | `headQuat` (qx, qy, qz, qw) |
| 52 | 12 | `float[3]` | `headLinVel` (m/s) |
| 64 | 12 | `float[3]` | `headAngVel` (rad/s) |
| 76 | 68 | `HandState` | `leftHand` |
| 144 | 68 | `HandState` | `rightHand` |
| 212 | 4 | `float` | `cameraFrameMs` |
| 216 | 4 | `float` | `batteryPct` (0..100) |
| **Total** | **220 bytes** | | |

### `HandState` (68 bytes)

| Offset | Size | Type | Field |
|--------|------|------|-------|
| 0 | 1 | `uint8` | `tracked` (0 or 1) |
| 1 | 1 | `uint8` | `gesture` (0=none, 1=open, 2=pinch_index, 3=pinch_middle, 4=fist, 5=point, 6=palm_menu) |
| 2 | 2 | `uint16` | `buttons` (bit0=triggerClick, bit1=gripClick, bit2=primary(A/X), bit3=secondary(B/Y), bit4=menu, bit5=thumbClick, bit6=triggerTouch, bit7=gripTouch) |
| 4 | 12 | `float[3]` | `pos` (x, y, z meters in OpenVR world space) |
| 16 | 16 | `float[4]` | `quat` (qx, qy, qz, qw) |
| 32 | 4 | `float` | `trigger` (0.0..1.0) |
| 36 | 4 | `float` | `grip` (0.0..1.0) |
| 40 | 4 | `float` | `thumbX` (-1.0..1.0) |
| 44 | 4 | `float` | `thumbY` (-1.0..1.0) |
| 48 | 20 | `float[5]` | `fingerCurls` (thumb, index, middle, ring, pinky; 0=open, 1=curled) |

---

## 4. Video Fragment Packet (`UDP 9947`, 36-byte header + payload)

| Offset | Size | Type | Field |
|--------|------|------|-------|
| 0 | 4 | `uint32` | `magic` = `0x56525650` (ASCII `PVRV`) |
| 4 | 4 | `uint32` | `frameId` |
| 8 | 2 | `uint16` | `fragIndex` |
| 10 | 2 | `uint16` | `fragCount` |
| 12 | 4 | `uint32` | `flags` (bit0=keyframe, bit1=hevc, bit2=config_nal) |
| 16 | 4 | `uint32` | `payloadLen` |
| 20 | 16 | `float[4]` | `renderQuat` (qx, qy, qz, qw used when rendering this frame, for ATW) |
| 36 | `payloadLen` | `bytes` | H.264/HEVC Annex-B fragment (max ~1360 bytes per datagram) |
