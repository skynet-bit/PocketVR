"""Exact byte-level wire protocol codec matching Android (Java) and SteamVR driver (C++)."""

from __future__ import annotations

import dataclasses
import struct
from typing import Tuple

DISCOVERY_PORT = 9944
CONTROL_PORT = 9945
TRACKING_PORT = 9946
VIDEO_PORT = 9947

MAGIC_TRACKING = 0x54525650  # "PVRT" little-endian
MAGIC_VIDEO = 0x56525650     # "PVRV" little-endian
VERSION = 1

FLAG_HEAD_VALID = 1
FLAG_LEFT_TRACKED = 1 << 1
FLAG_RIGHT_TRACKED = 1 << 2
FLAG_RECENTER = 1 << 3
FLAG_CAMERA_ACTIVE = 1 << 4

VIDEO_FLAG_KEYFRAME = 1
VIDEO_FLAG_HEVC = 1 << 1
VIDEO_FLAG_CONFIG = 1 << 2

_HAND_FMT = "<BBH16f"   # 1+1+2 + (3+4+1+1+1+1+5)*4 = 68 bytes
_TRK_HDR_FMT = "<IHHIQI" # 4+2+2+4+8+4 = 24 bytes
_HEAD_FMT = "<13f"       # 52 bytes
_FTR_FMT = "<ff"         # 8 bytes
TRACKING_PACKET_FMT = "<IHHIQI13fBBH16fBBH16fff"
TRACKING_PACKET_SIZE = struct.calcsize(TRACKING_PACKET_FMT)
assert TRACKING_PACKET_SIZE == 220, f"Expected 220, got {TRACKING_PACKET_SIZE}"

VIDEO_HEADER_FMT = "<IIHHII4f"
VIDEO_HEADER_SIZE = struct.calcsize(VIDEO_HEADER_FMT)
assert VIDEO_HEADER_SIZE == 36, f"Expected 36, got {VIDEO_HEADER_SIZE}"


@dataclasses.dataclass
class HandState:
    tracked: bool = False
    gesture: int = 0
    buttons: int = 0
    pos: Tuple[float, float, float] = (0.0, 0.0, 0.0)
    quat: Tuple[float, float, float, float] = (0.0, 0.0, 0.0, 1.0)
    trigger: float = 0.0
    grip: float = 0.0
    thumb_x: float = 0.0
    thumb_y: float = 0.0
    finger_curls: Tuple[float, float, float, float, float] = (0.0, 0.0, 0.0, 0.0, 0.0)


@dataclasses.dataclass
class TrackingPacket:
    version: int = VERSION
    flags: int = FLAG_HEAD_VALID
    sequence: int = 0
    timestamp_ns: int = 0
    tracking_mode: int = 0
    head_pos: Tuple[float, float, float] = (0.0, 1.62, 0.0)
    head_quat: Tuple[float, float, float, float] = (0.0, 0.0, 0.0, 1.0)
    head_lin_vel: Tuple[float, float, float] = (0.0, 0.0, 0.0)
    head_ang_vel: Tuple[float, float, float] = (0.0, 0.0, 0.0)
    left: HandState = dataclasses.field(default_factory=HandState)
    right: HandState = dataclasses.field(default_factory=HandState)
    camera_frame_ms: float = 0.0
    battery_pct: float = 100.0


def encode_tracking_packet(pkt: TrackingPacket) -> bytes:
    l = pkt.left
    r = pkt.right
    return struct.pack(
        TRACKING_PACKET_FMT,
        MAGIC_TRACKING,
        pkt.version,
        pkt.flags,
        pkt.sequence,
        pkt.timestamp_ns,
        pkt.tracking_mode,
        *pkt.head_pos,
        *pkt.head_quat,
        *pkt.head_lin_vel,
        *pkt.head_ang_vel,
        1 if l.tracked else 0,
        l.gesture,
        l.buttons,
        *l.pos,
        *l.quat,
        l.trigger,
        l.grip,
        l.thumb_x,
        l.thumb_y,
        *l.finger_curls,
        1 if r.tracked else 0,
        r.gesture,
        r.buttons,
        *r.pos,
        *r.quat,
        r.trigger,
        r.grip,
        r.thumb_x,
        r.thumb_y,
        *r.finger_curls,
        pkt.camera_frame_ms,
        pkt.battery_pct,
    )


def decode_tracking_packet(data: bytes) -> TrackingPacket:
    if len(data) < TRACKING_PACKET_SIZE:
        raise ValueError(f"Packet too short: {len(data)} < {TRACKING_PACKET_SIZE}")
    vals = struct.unpack_from(TRACKING_PACKET_FMT, data, 0)
    magic = vals[0]
    if magic != MAGIC_TRACKING:
        raise ValueError(f"Bad tracking magic: 0x{magic:08x}")

    left = HandState(
        tracked=bool(vals[19]),
        gesture=vals[20],
        buttons=vals[21],
        pos=(vals[22], vals[23], vals[24]),
        quat=(vals[25], vals[26], vals[27], vals[28]),
        trigger=vals[29],
        grip=vals[30],
        thumb_x=vals[31],
        thumb_y=vals[32],
        finger_curls=(vals[33], vals[34], vals[35], vals[36], vals[37]),
    )
    right = HandState(
        tracked=bool(vals[38]),
        gesture=vals[39],
        buttons=vals[40],
        pos=(vals[41], vals[42], vals[43]),
        quat=(vals[44], vals[45], vals[46], vals[47]),
        trigger=vals[48],
        grip=vals[49],
        thumb_x=vals[50],
        thumb_y=vals[51],
        finger_curls=(vals[52], vals[53], vals[54], vals[55], vals[56]),
    )
    return TrackingPacket(
        version=vals[1],
        flags=vals[2],
        sequence=vals[3],
        timestamp_ns=vals[4],
        tracking_mode=vals[5],
        head_pos=(vals[6], vals[7], vals[8]),
        head_quat=(vals[9], vals[10], vals[11], vals[12]),
        head_lin_vel=(vals[13], vals[14], vals[15]),
        head_ang_vel=(vals[16], vals[17], vals[18]),
        left=left,
        right=right,
        camera_frame_ms=vals[57],
        battery_pct=vals[58],
    )


def fragment_video_frame(
    frame_id: int,
    payload: bytes,
    render_quat: Tuple[float, float, float, float] = (0.0, 0.0, 0.0, 1.0),
    is_keyframe: bool = False,
    is_hevc: bool = False,
    is_config: bool = False,
    max_payload: int = 1360,
) -> list[bytes]:
    flags = 0
    if is_keyframe:
        flags |= VIDEO_FLAG_KEYFRAME
    if is_hevc:
        flags |= VIDEO_FLAG_HEVC
    if is_config:
        flags |= VIDEO_FLAG_CONFIG

    total = len(payload)
    frag_count = max(1, (total + max_payload - 1) // max_payload)
    packets: list[bytes] = []
    for idx in range(frag_count):
        start = idx * max_payload
        chunk = payload[start : start + max_payload]
        hdr = struct.pack(
            VIDEO_HEADER_FMT,
            MAGIC_VIDEO,
            frame_id,
            idx,
            frag_count,
            flags,
            len(chunk),
            *render_quat,
        )
        packets.append(hdr + chunk)
    return packets
