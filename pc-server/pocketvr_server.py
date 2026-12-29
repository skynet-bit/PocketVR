#!/usr/bin/env python3
"""PocketVR PC Companion Server.

Features:
1. Broadcasts UDP discovery beacon on port 9944 so the Android app finds this PC automatically.
2. Accepts TCP control sessions on port 9945 (handshake, ping/pong RTT, recenter).
3. Receives 90Hz 6DoF head + L/R hand controller tracking packets on UDP port 9946,
   prints live telemetry, and optionally forwards raw tracking packets to the SteamVR driver.
4. Streams low-latency side-by-side stereo H.264 video (using PyAV libx264 zerolatency) to UDP 9947:
   - Built-in reactive stereo VR horizon + hand-controller test scene (works immediately!)
   - Extensible capture hook for SteamVR desktop/window mirroring via ffmpeg or DXGI.
"""

from __future__ import annotations

import argparse
import json
import math
import socket
import threading
import time
import uuid
from typing import Optional, Tuple

from protocol import (
    CONTROL_PORT,
    DISCOVERY_PORT,
    TRACKING_PORT,
    VIDEO_PORT,
    TrackingPacket,
    decode_tracking_packet,
    fragment_video_frame,
)

try:
    import av  # type: ignore
    from PIL import Image, ImageDraw  # type: ignore
    HAS_VIDEO_ENCODER = True
except Exception:
    HAS_VIDEO_ENCODER = False


def render_stereo_frame(
    width: int,
    height: int,
    t: float,
    tracking: TrackingPacket,
) -> "Image.Image":
    """Render a lightweight reactive SBS stereo VR calibration room showing live head/hand pose."""
    img = Image.new("RGB", (width, height), (9, 13, 22))
    draw = ImageDraw.Draw(img)
    half_w = width // 2

    qx, qy, qz, qw = tracking.head_quat
    yaw = math.atan2(2.0 * (qw * qy + qz * qx), 1.0 - 2.0 * (qx * qx + qy * qy))
    sinp = max(-1.0, min(1.0, 2.0 * (qw * qx - qy * qz)))
    pitch = math.asin(sinp)

    for eye_idx in (0, 1):
        ox = eye_idx * half_w
        eye_shift = -18 if eye_idx == 0 else 18
        cx = ox + half_w // 2 + int(-yaw * 220) + eye_shift
        cy = height // 2 + int(pitch * 220)

        # Sky gradient horizon band
        horizon_y = max(40, min(height - 40, cy))
        draw.rectangle([ox, 0, ox + half_w - 1, horizon_y], fill=(12, 22, 42))
        draw.rectangle([ox, horizon_y, ox + half_w - 1, height], fill=(8, 12, 22))

        # Perspective floor grid
        for z in range(1, 10):
            ratio = (z + (t * 0.8) % 1.0) / 10.0
            y = horizon_y + int((ratio ** 1.8) * (height - horizon_y))
            draw.line([ox, y, ox + half_w, y], fill=(0, int(90 + 130 * ratio), int(140 + 100 * ratio)), width=1)
        for g in range(-6, 7):
            bx = cx + g * 120
            draw.line([cx + g * 18, horizon_y, bx, height], fill=(0, 165, 220), width=1)

        # Forward target reticle & floating VR cube
        sz = 46 + int(math.sin(t * 2.0) * 6)
        draw.rectangle([cx - sz, cy - sz, cx + sz, cy + sz], outline=(0, 229, 255), width=3)
        draw.ellipse([cx - 6, cy - 6, cx + 6, cy + 6], fill=(255, 255, 255))

        # Left & Right hand controller indicators projected into view
        for hand, color, label in (
            (tracking.left, (0, 229, 255), "L"),
            (tracking.right, (124, 77, 255), "R"),
        ):
            if not hand.tracked:
                continue
            hx = ox + int(half_w * (0.5 + (hand.pos[0] - tracking.head_pos[0]) * 0.9)) + eye_shift
            hy = int(height * (0.5 - (hand.pos[1] - tracking.head_pos[1]) * 0.9))
            rad = int(18 + (1.0 - hand.trigger) * 14)
            outline = (255, 209, 102) if hand.trigger > 0.5 else color
            draw.ellipse([hx - rad, hy - rad, hx + rad, hy + rad], outline=outline, width=4)
            draw.text((hx - 4, hy - 6), label, fill=outline)

        # Minimal eye label
        draw.text((ox + 18, 16), f"PocketVR {'LEFT' if eye_idx == 0 else 'RIGHT'}", fill=(160, 220, 255))
        draw.text(
            (ox + 18, 36),
            f"POS ({tracking.head_pos[0]:+.2f}, {tracking.head_pos[1]:+.2f}, {tracking.head_pos[2]:+.2f})m  "
            f"L:{'ON' if tracking.left.tracked else '--'} R:{'ON' if tracking.right.tracked else '--'}",
            fill=(140, 165, 200),
        )

    # Center divider line
    draw.line([half_w, 0, half_w, height], fill=(40, 60, 95), width=2)
    return img


class PocketVrServer:
    def __init__(
        self,
        host: str = "0.0.0.0",
        control_port: int = CONTROL_PORT,
        tracking_port: int = TRACKING_PORT,
        video_port: int = VIDEO_PORT,
        forward_steamvr_addr: Optional[Tuple[str, int]] = None,
        enable_stream: bool = True,
        verbose: bool = True,
    ) -> None:
        self.host = host
        self.control_port = control_port
        self.tracking_port = tracking_port
        self.video_port = video_port
        self.forward_addr = forward_steamvr_addr
        self.enable_stream = enable_stream and HAS_VIDEO_ENCODER
        self.verbose = verbose

        self.running = False
        self.latest_tracking = TrackingPacket()
        self.tracking_lock = threading.Lock()
        self.packets_received = 0

        self.client_addr: Optional[Tuple[str, int]] = None
        self.stream_cfg = {"width": 1280, "height": 720, "fps": 30, "bitrate": 4_000_000}

    def start(self) -> None:
        self.running = True
        threads = [
            threading.Thread(target=self._discovery_loop, daemon=True, name="discovery"),
            threading.Thread(target=self._tracking_loop, daemon=True, name="tracking"),
            threading.Thread(target=self._control_loop, daemon=True, name="control"),
        ]
        for th in threads:
            th.start()

        if self.verbose:
            print(f"[PocketVR] Server running on {self.host}")
            print(f"  Discovery UDP: {DISCOVERY_PORT}")
            print(f"  Control   TCP: {self.control_port}")
            print(f"  Tracking  UDP: {self.tracking_port}")
            print(f"  Video     UDP: {self.video_port} (encoder={'PyAV H.264' if self.enable_stream else 'disabled'})")
            if self.forward_addr:
                print(f"  SteamVR forward -> {self.forward_addr[0]}:{self.forward_addr[1]}")

    def stop(self) -> None:
        self.running = False

    def _discovery_loop(self) -> None:
        sock = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
        sock.setsockopt(socket.SOL_SOCKET, socket.SO_BROADCAST, 1)
        beacon = json.dumps({
            "magic": "POCKETVR",
            "version": 1,
            "name": socket.gethostname(),
            "controlPort": self.control_port,
            "trackingPort": self.tracking_port,
            "videoPort": self.video_port,
            "codec": "h264",
            "steamvr": bool(self.forward_addr),
        }).encode("utf-8")

        while self.running:
            try:
                sock.sendto(beacon, ("255.255.255.255", DISCOVERY_PORT))
            except OSError:
                pass
            time.sleep(1.0)
        sock.close()

    def _tracking_loop(self) -> None:
        sock = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
        sock.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
        sock.bind((self.host, self.tracking_port))
        sock.settimeout(0.5)

        fwd_sock = socket.socket(socket.AF_INET, socket.SOCK_DGRAM) if self.forward_addr else None
        last_print = time.time()
        pps = 0

        while self.running:
            try:
                data, addr = sock.recvfrom(2048)
            except socket.timeout:
                continue
            except OSError:
                break

            try:
                pkt = decode_tracking_packet(data)
            except ValueError:
                continue

            with self.tracking_lock:
                self.latest_tracking = pkt
                self.packets_received += 1
                pps += 1

            if fwd_sock and self.forward_addr:
                try:
                    fwd_sock.sendto(data, self.forward_addr)
                except OSError:
                    pass

            now = time.time()
            if self.verbose and now - last_print >= 1.0:
                print(
                    f"[TRK {pps:3d}Hz] {addr[0]} "
                    f"HEAD=({pkt.head_pos[0]:+.2f},{pkt.head_pos[1]:+.2f},{pkt.head_pos[2]:+.2f}) "
                    f"L={'TRK' if pkt.left.tracked else '---'}(T={pkt.left.trigger:.2f},G={pkt.left.grip:.2f}) "
                    f"R={'TRK' if pkt.right.tracked else '---'}(T={pkt.right.trigger:.2f},G={pkt.right.grip:.2f}) "
                    f"BAT={pkt.battery_pct:.0f}%"
                )
                pps = 0
                last_print = now

        sock.close()
        if fwd_sock:
            fwd_sock.close()

    def _control_loop(self) -> None:
        srv = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
        srv.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
        srv.bind((self.host, self.control_port))
        srv.listen(4)
        srv.settimeout(0.5)

        while self.running:
            try:
                conn, addr = srv.accept()
            except socket.timeout:
                continue
            except OSError:
                break
            threading.Thread(
                target=self._handle_client, args=(conn, addr), daemon=True
            ).start()
        srv.close()

    def _handle_client(self, conn: socket.socket, addr: Tuple[str, int]) -> None:
        session_id = uuid.uuid4().hex[:8]
        conn.setsockopt(socket.IPPROTO_TCP, socket.TCP_NODELAY, 1)
        if self.verbose:
            print(f"[CTRL] Client connected: {addr[0]}:{addr[1]} (session {session_id})")

        stream_stop = threading.Event()
        stream_thread: Optional[threading.Thread] = None

        try:
            f = conn.makefile("r", encoding="utf-8", newline="\n")
            for line in f:
                if not self.running:
                    break
                line = line.strip()
                if not line:
                    continue
                msg = json.loads(line)
                mtype = msg.get("type")

                if mtype == "hello":
                    width = int(msg.get("width", 1280))
                    height = int(msg.get("height", 720))
                    fps = max(15, min(90, int(msg.get("fps", 30))))
                    bitrate = int(msg.get("bitrate", 6_000_000))
                    video_port = int(msg.get("videoPort", self.video_port))
                    # Clamp synthetic encoder resolution for smooth CPU encoding
                    enc_w = min(width, 1280)
                    enc_h = min(height, 720)
                    enc_fps = min(fps, 30)
                    self.stream_cfg = {
                        "width": enc_w,
                        "height": enc_h,
                        "fps": enc_fps,
                        "bitrate": bitrate,
                    }
                    welcome = json.dumps({
                        "type": "welcome",
                        "version": 1,
                        "sessionId": session_id,
                        "width": enc_w,
                        "height": enc_h,
                        "fps": enc_fps,
                        "codec": "h264",
                        "mode": "steamvr_bridge" if self.forward_addr else "synthetic_vr",
                    }) + "\n"
                    conn.sendall(welcome.encode("utf-8"))

                    if self.enable_stream and stream_thread is None:
                        stream_thread = threading.Thread(
                            target=self._video_stream_loop,
                            args=((addr[0], video_port), enc_w, enc_h, enc_fps, bitrate, stream_stop),
                            daemon=True,
                        )
                        stream_thread.start()

                elif mtype == "ping":
                    pong = json.dumps({"type": "pong", "t": msg.get("t", 0)}) + "\n"
                    conn.sendall(pong.encode("utf-8"))

                elif mtype == "recenter":
                    if self.verbose:
                        print("[CTRL] Recenter requested by headset")

                elif mtype == "stop":
                    break
        except Exception as exc:
            if self.verbose:
                print(f"[CTRL] Client error: {exc}")
        finally:
            stream_stop.set()
            conn.close()
            if self.verbose:
                print(f"[CTRL] Client disconnected: {addr[0]}")

    def _video_stream_loop(
        self,
        target: Tuple[str, int],
        width: int,
        height: int,
        fps: int,
        bitrate: int,
        stop_evt: threading.Event,
    ) -> None:
        udp = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
        codec = av.CodecContext.create("libx264", "w")
        codec.width = width
        codec.height = height
        codec.pix_fmt = "yuv420p"
        codec.time_base = av.Rational(1, fps) if hasattr(av, "Rational") else None
        codec.bit_rate = min(bitrate, 8_000_000)
        codec.options = {
            "preset": "ultrafast",
            "tune": "zerolatency",
            "g": str(fps),
            "bf": "0",
            "repeat-headers": "1",
        }
        codec.open()

        frame_id = 0
        start = time.time()
        interval = 1.0 / fps

        try:
            while self.running and not stop_evt.is_set():
                t0 = time.time()
                with self.tracking_lock:
                    trk = self.latest_tracking

                pil_img = render_stereo_frame(width, height, t0 - start, trk)
                vframe = av.VideoFrame.from_image(pil_img)
                vframe = vframe.reformat(width=width, height=height, format="yuv420p")
                vframe.pts = frame_id

                for enc_pkt in codec.encode(vframe):
                    payload = bytes(enc_pkt)
                    if not payload:
                        continue
                    frags = fragment_video_frame(
                        frame_id=frame_id,
                        payload=payload,
                        render_quat=trk.head_quat,
                        is_keyframe=bool(enc_pkt.is_keyframe),
                    )
                    for dgram in frags:
                        udp.sendto(dgram, target)
                frame_id += 1

                elapsed = time.time() - t0
                if elapsed < interval:
                    time.sleep(interval - elapsed)
        finally:
            udp.close()


def main() -> None:
    parser = argparse.ArgumentParser(description="PocketVR PC Companion & SteamVR Bridge Server")
    parser.add_argument("--host", default="0.0.0.0", help="Bind IP")
    parser.add_argument("--control-port", type=int, default=CONTROL_PORT)
    parser.add_argument("--tracking-port", type=int, default=TRACKING_PORT)
    parser.add_argument("--video-port", type=int, default=VIDEO_PORT)
    parser.add_argument("--forward-steamvr", default="", help="Forward UDP tracking to driver host:port (e.g. 127.0.0.1:9950)")
    parser.add_argument("--no-stream", action="store_true", help="Disable synthetic stereo H.264 stream")
    args = parser.parse_args()

    fwd = None
    if args.forward_steamvr:
        h, p = args.forward_steamvr.rsplit(":", 1)
        fwd = (h, int(p))

    srv = PocketVrServer(
        host=args.host,
        control_port=args.control_port,
        tracking_port=args.tracking_port,
        video_port=args.video_port,
        forward_steamvr_addr=fwd,
        enable_stream=not args.no_stream,
    )
    srv.start()
    try:
        while True:
            time.sleep(1.0)
    except KeyboardInterrupt:
        print("\n[PocketVR] Shutting down...")
        srv.stop()


if __name__ == "__main__":
    main()
