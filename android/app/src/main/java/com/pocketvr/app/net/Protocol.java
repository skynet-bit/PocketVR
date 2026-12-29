package com.pocketvr.app.net;

import com.pocketvr.app.model.ControllerState;
import com.pocketvr.app.model.TrackingSnapshot;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;

/**
 * Exact byte-level binary protocol encoder/decoder matching PROTOCOL.md, Python, and C++ driver.
 */
public final class Protocol {
    public static final int DISCOVERY_PORT = 9944;
    public static final int CONTROL_PORT = 9945;
    public static final int TRACKING_PORT = 9946;
    public static final int VIDEO_PORT = 9947;

    public static final int MAGIC_TRACKING = 0x54525650; // "PVRT" LE
    public static final int MAGIC_VIDEO = 0x56525650;    // "PVRV" LE
    public static final int VERSION = 1;

    public static final int TRACKING_PACKET_SIZE = 220;
    public static final int VIDEO_HEADER_SIZE = 36;

    public static final int FLAG_HEAD_VALID = 1;
    public static final int FLAG_LEFT_TRACKED = 1 << 1;
    public static final int FLAG_RIGHT_TRACKED = 1 << 2;
    public static final int FLAG_RECENTER = 1 << 3;
    public static final int FLAG_CAMERA_ACTIVE = 1 << 4;

    public static final int VIDEO_FLAG_KEYFRAME = 1;
    public static final int VIDEO_FLAG_HEVC = 1 << 1;
    public static final int VIDEO_FLAG_CONFIG = 1 << 2;

    private Protocol() {}

    public static void encodeTrackingPacket(TrackingSnapshot snap, int sequence, ByteBuffer buf) {
        buf.clear();
        buf.order(ByteOrder.LITTLE_ENDIAN);

        int flags = 0;
        if (snap.head.valid) flags |= FLAG_HEAD_VALID;
        if (snap.left.tracked) flags |= FLAG_LEFT_TRACKED;
        if (snap.right.tracked) flags |= FLAG_RIGHT_TRACKED;
        if (snap.recenterPulse) flags |= FLAG_RECENTER;
        if (snap.cameraActive) flags |= FLAG_CAMERA_ACTIVE;

        // Header: 24 bytes
        buf.putInt(MAGIC_TRACKING);           // 0..3
        buf.putShort((short) VERSION);        // 4..5
        buf.putShort((short) flags);          // 6..7
        buf.putInt(sequence);                 // 8..11
        buf.putLong(snap.head.timestampNs);   // 12..19
        buf.putInt(snap.trackingMode);        // 20..23

        // HeadPose: 52 bytes (13 floats)
        buf.putFloat(snap.head.px);           // 24..27
        buf.putFloat(snap.head.py);           // 28..31
        buf.putFloat(snap.head.pz);           // 32..35
        buf.putFloat(snap.head.qx);           // 36..39
        buf.putFloat(snap.head.qy);           // 40..43
        buf.putFloat(snap.head.qz);           // 44..47
        buf.putFloat(snap.head.qw);           // 48..51
        buf.putFloat(snap.head.vx);           // 52..55
        buf.putFloat(snap.head.vy);           // 56..59
        buf.putFloat(snap.head.vz);           // 60..63
        buf.putFloat(snap.head.wx);           // 64..67
        buf.putFloat(snap.head.wy);           // 68..71
        buf.putFloat(snap.head.wz);           // 72..75

        // Left & Right HandStates: 68 bytes each
        encodeHand(snap.left, buf);           // 76..143
        encodeHand(snap.right, buf);          // 144..211

        // Footer: 8 bytes
        buf.putFloat(snap.cameraFrameMs);     // 212..215
        buf.putFloat(snap.batteryPct);        // 216..219
        buf.flip();
    }

    private static void encodeHand(ControllerState h, ByteBuffer buf) {
        buf.put((byte) (h.tracked ? 1 : 0));
        buf.put((byte) h.gesture);
        buf.putShort((short) h.buttons);
        buf.putFloat(h.px);
        buf.putFloat(h.py);
        buf.putFloat(h.pz);
        buf.putFloat(h.qx);
        buf.putFloat(h.qy);
        buf.putFloat(h.qz);
        buf.putFloat(h.qw);
        buf.putFloat(h.trigger);
        buf.putFloat(h.grip);
        buf.putFloat(h.thumbX);
        buf.putFloat(h.thumbY);
        for (int i = 0; i < 5; i++) {
            buf.putFloat(h.fingerCurls[i]);
        }
    }
}
