"""Automated tests for PocketVR wire protocol, TCP/UDP bridge, and H.264 stereo encoding."""

import json
import socket
import struct
import threading
import time
import unittest

from protocol import (
    FLAG_CAMERA_ACTIVE,
    FLAG_HEAD_VALID,
    FLAG_LEFT_TRACKED,
    FLAG_RIGHT_TRACKED,
    MAGIC_VIDEO,
    TRACKING_PACKET_SIZE,
    VIDEO_HEADER_FMT,
    VIDEO_HEADER_SIZE,
    HandState,
    TrackingPacket,
    decode_tracking_packet,
    encode_tracking_packet,
    fragment_video_frame,
)
from pocketvr_server import PocketVrServer, HAS_VIDEO_ENCODER, render_stereo_frame


class TestPocketVrProtocol(unittest.TestCase):
    def test_sizes(self):
        self.assertEqual(TRACKING_PACKET_SIZE, 220)
        self.assertEqual(VIDEO_HEADER_SIZE, 36)

    def test_tracking_round_trip(self):
        pkt = TrackingPacket(
            flags=FLAG_HEAD_VALID | FLAG_LEFT_TRACKED | FLAG_RIGHT_TRACKED | FLAG_CAMERA_ACTIVE,
            sequence=42,
            timestamp_ns=1234567890123,
            tracking_mode=0,
            head_pos=(0.15, 1.64, -0.22),
            head_quat=(0.01, -0.12, 0.03, 0.992),
            head_lin_vel=(0.05, 0.0, -0.02),
            head_ang_vel=(0.1, -0.3, 0.02),
            left=HandState(
                tracked=True,
                gesture=2,
                buttons=0x41,
                pos=(-0.25, 1.32, -0.45),
                quat=(0.0, 0.1, 0.0, 0.995),
                trigger=0.87,
                grip=0.25,
                thumb_x=0.33,
                thumb_y=-0.5,
                finger_curls=(0.7, 0.87, 0.25, 0.1, 0.05),
            ),
            right=HandState(
                tracked=True,
                gesture=4,
                buttons=0x82,
                pos=(0.28, 1.29, -0.42),
                quat=(0.0, -0.1, 0.0, 0.995),
                trigger=0.6,
                grip=0.95,
                thumb_x=0.0,
                thumb_y=0.0,
                finger_curls=(0.9, 0.6, 0.95, 0.9, 0.88),
            ),
            camera_frame_ms=8.4,
            battery_pct=83.5,
        )
        raw = encode_tracking_packet(pkt)
        self.assertEqual(len(raw), 220)
        dec = decode_tracking_packet(raw)

        self.assertEqual(dec.sequence, 42)
        self.assertEqual(dec.timestamp_ns, 1234567890123)
        self.assertAlmostEqual(dec.head_pos[0], 0.15, places=5)
        self.assertAlmostEqual(dec.head_pos[1], 1.64, places=5)
        self.assertTrue(dec.left.tracked)
        self.assertEqual(dec.left.gesture, 2)
        self.assertEqual(dec.left.buttons, 0x41)
        self.assertAlmostEqual(dec.left.trigger, 0.87, places=5)
        self.assertTrue(dec.right.tracked)
        self.assertEqual(dec.right.gesture, 4)
        self.assertAlmostEqual(dec.right.grip, 0.95, places=5)
        self.assertAlmostEqual(dec.camera_frame_ms, 8.4, places=4)
        self.assertAlmostEqual(dec.battery_pct, 83.5, places=4)

    def test_video_fragmentation_and_atw_quat(self):
        payload = bytes(range(256)) * 16  # 4096 bytes -> 4 fragments at 1360
        frags = fragment_video_frame(
            frame_id=7,
            payload=payload,
            render_quat=(0.1, 0.2, 0.3, 0.9),
            is_keyframe=True,
            max_payload=1360,
        )
        self.assertEqual(len(frags), 4)
        reassembled = bytearray()
        for idx, dgram in enumerate(frags):
            hdr = struct.unpack_from(VIDEO_HEADER_FMT, dgram, 0)
            self.assertEqual(hdr[0], MAGIC_VIDEO)
            self.assertEqual(hdr[1], 7)
            self.assertEqual(hdr[2], idx)
            self.assertEqual(hdr[3], 4)
            self.assertEqual(hdr[4], 1)
            self.assertAlmostEqual(hdr[6], 0.1, places=5)
            self.assertAlmostEqual(hdr[9], 0.9, places=5)
            reassembled.extend(dgram[VIDEO_HEADER_SIZE:])
        self.assertEqual(bytes(reassembled), payload)

    def test_server_handshake_and_tracking(self):
        srv = PocketVrServer(
            host="127.0.0.1",
            control_port=19945,
            tracking_port=19946,
            video_port=19947,
            enable_stream=False,
            verbose=False,
        )
        srv.start()
        time.sleep(0.15)
        try:
            # 1. Send UDP tracking packet
            udp = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
            pkt = TrackingPacket(sequence=99, head_pos=(0.3, 1.7, -0.1))
            udp.sendto(encode_tracking_packet(pkt), ("127.0.0.1", 19946))
            udp.close()
            time.sleep(0.1)
            self.assertEqual(srv.packets_received, 1)
            self.assertAlmostEqual(srv.latest_tracking.head_pos[0], 0.3, places=4)

            # 2. TCP control hello/welcome + ping/pong
            sock = socket.create_connection(("127.0.0.1", 19945), timeout=2.0)
            sock.sendall((json.dumps({"type": "hello", "width": 1280, "height": 720, "fps": 30}) + "\n").encode())
            f = sock.makefile("r", encoding="utf-8")
            welcome = json.loads(f.readline())
            self.assertEqual(welcome["type"], "welcome")
            sock.sendall((json.dumps({"type": "ping", "t": 12345}) + "\n").encode())
            pong = json.loads(f.readline())
            self.assertEqual(pong["type"], "pong")
            self.assertEqual(pong["t"], 12345)
            sock.sendall((json.dumps({"type": "stop"}) + "\n").encode())
            sock.close()
        finally:
            srv.stop()

    @unittest.skipUnless(HAS_VIDEO_ENCODER, "PyAV/Pillow not installed")
    def test_synthetic_stereo_h264_encode(self):
        import av  # type: ignore

        pkt = TrackingPacket(
            left=HandState(tracked=True, pos=(-0.2, 1.5, -0.4), trigger=0.9),
            right=HandState(tracked=True, pos=(0.2, 1.5, -0.4), trigger=0.2),
        )
        img = render_stereo_frame(640, 360, 0.5, pkt)
        self.assertEqual(img.size, (640, 360))

        codec = av.CodecContext.create("libx264", "w")
        codec.width = 640
        codec.height = 360
        codec.pix_fmt = "yuv420p"
        codec.options = {"preset": "ultrafast", "tune": "zerolatency"}
        codec.open()

        frame = av.VideoFrame.from_image(img).reformat(width=640, height=360, format="yuv420p")
        out = codec.encode(frame) + codec.encode(None)
        total_bytes = sum(len(bytes(p)) for p in out)
        self.assertGreater(total_bytes, 100)


if __name__ == "__main__":
    unittest.main()
