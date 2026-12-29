package com.pocketvr.app.model;

/**
 * 6DoF HMD pose in OpenVR right-handed coordinates (+X right, +Y up, -Z forward).
 */
public final class HeadPose {
    public boolean valid = true;
    public float px, py = 1.62f, pz;
    public float qx, qy, qz, qw = 1f;
    public float vx, vy, vz;
    public float wx, wy, wz;
    public long timestampNs;

    public void copyFrom(HeadPose other) {
        this.valid = other.valid;
        this.px = other.px;
        this.py = other.py;
        this.pz = other.pz;
        this.qx = other.qx;
        this.qy = other.qy;
        this.qz = other.qz;
        this.qw = other.qw;
        this.vx = other.vx;
        this.vy = other.vy;
        this.vz = other.vz;
        this.wx = other.wx;
        this.wy = other.wy;
        this.wz = other.wz;
        this.timestampNs = other.timestampNs;
    }

    /** Rotate a local vector (lx, ly, lz) by this pose's quaternion into world space. */
    public void rotateVector(float lx, float ly, float lz, float[] out) {
        float x = qx, y = qy, z = qz, w = qw;
        float tx = 2f * (y * lz - z * ly);
        float ty = 2f * (z * lx - x * lz);
        float tz = 2f * (x * ly - y * lx);
        out[0] = lx + w * tx + (y * tz - z * ty);
        out[1] = ly + w * ty + (z * tx - x * tz);
        out[2] = lz + w * tz + (x * ty - y * tx);
    }

    /** Compute Euler angles (pitch, yaw, roll) in degrees for diagnostics HUD. */
    public void toEulerDegrees(float[] outPitchYawRoll) {
        // Pitch (X-axis)
        double sinp = 2.0 * (qw * qx - qy * qz);
        double pitch = Math.abs(sinp) >= 1.0 ? Math.copySign(Math.PI / 2.0, sinp) : Math.asin(sinp);
        // Yaw (Y-axis)
        double siny = 2.0 * (qw * qy + qz * qx);
        double cosy = 1.0 - 2.0 * (qx * qx + qy * qy);
        double yaw = Math.atan2(siny, cosy);
        // Roll (Z-axis)
        double sinr = 2.0 * (qw * qz + qx * qy);
        double cosr = 1.0 - 2.0 * (qz * qz + qx * qx);
        double roll = Math.atan2(sinr, cosr);
        outPitchYawRoll[0] = (float) Math.toDegrees(pitch);
        outPitchYawRoll[1] = (float) Math.toDegrees(yaw);
        outPitchYawRoll[2] = (float) Math.toDegrees(roll);
    }

    /** Multiply two quaternions: out = a * b. */
    public static void quatMul(
            float ax, float ay, float az, float aw,
            float bx, float by, float bz, float bw,
            float[] out) {
        out[0] = aw * bx + ax * bw + ay * bz - az * by;
        out[1] = aw * by - ax * bz + ay * bw + az * bx;
        out[2] = aw * bz + ax * by - ay * bx + az * bw;
        out[3] = aw * bw - ax * bx - ay * by - az * bz;
    }

    /** Compute relative rotation delta = current * inverse(rendered) for ATW reprojection. */
    public static void computeDeltaQuat(
            float curX, float curY, float curZ, float curW,
            float renX, float renY, float renZ, float renW,
            float[] out) {
        quatMul(curX, curY, curZ, curW, -renX, -renY, -renZ, renW, out);
        float len = (float) Math.sqrt(
                out[0] * out[0] + out[1] * out[1] + out[2] * out[2] + out[3] * out[3]);
        if (len > 1e-6f) {
            out[0] /= len;
            out[1] /= len;
            out[2] /= len;
            out[3] /= len;
        } else {
            out[0] = 0f; out[1] = 0f; out[2] = 0f; out[3] = 1f;
        }
    }
}
