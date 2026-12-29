package com.pocketvr.app.tracking;

import com.pocketvr.app.model.ControllerState;
import com.pocketvr.app.model.HandDetection;
import com.pocketvr.app.model.HeadPose;

/**
 * On-device rear-camera hand tracker converting YUV_420_888 frames directly into Left/Right
 * OpenVR controller states (6DoF pose, trigger, grip, buttons, thumbstick, finger curls).
 *
 * Works 100% offline with zero external ML model downloads:
 * 1. Downsampled 160x120 YCbCr skin-tone segmentation with configurable sensitivity
 * 2. Fast 4-connected BFS component labeling (preallocated arrays, zero GC)
 * 3. Temporal Left/Right hand persistence + smoothing filter
 * 4. Monocular depth estimation from hand area + HFOV/VFOV ray projection into HMD/world space
 * 5. Covariance principal-axis wrist angle + radial fingertip peak & solidity gesture classifier
 */
public final class HandControllerTracker {
    public static final int W = VisualOdometryTracker.GRID_W;
    public static final int H = VisualOdometryTracker.GRID_H;
    private static final int N = W * H;

    private static final float CAM_HFOV_RAD = (float) Math.toRadians(68.0);
    private static final float CAM_VFOV_RAD = (float) Math.toRadians(52.0);
    private static final float TAN_HALF_H = (float) Math.tan(CAM_HFOV_RAD * 0.5);
    private static final float TAN_HALF_V = (float) Math.tan(CAM_VFOV_RAD * 0.5);

    public final byte[] skinMask = new byte[N];
    private final int[] visited = new int[N];
    private final int[] queue = new int[N];
    private int visitStamp = 1;

    // Temporal smoothing state per hand (0 = left, 1 = right)
    private final boolean[] prevTracked = new boolean[2];
    private final float[] smoothCx = new float[2];
    private final float[] smoothCy = new float[2];
    private final float[] smoothDepth = new float[2];
    private final float[] smoothArea = new float[2];
    private final float[] smoothAngle = new float[2];
    private final float[] smoothTrig = new float[2];
    private final float[] smoothGrip = new float[2];
    private final int[] holdFrames = new int[2];
    private final float[] anchorX = new float[2];
    private final float[] anchorY = new float[2];
    private final float[] tmpVec = new float[3];
    private final float[] tmpQuat = new float[4];

    private static final class Blob {
        int area;
        int minX, minY, maxX, maxY;
        double sumX, sumY, sumXX, sumYY, sumXY;
        int edgeCount;
        int tipCount;
        final float[] tipX = new float[5];
        final float[] tipY = new float[5];
        float cx, cy, angleRad, compactness;

        void reset() {
            area = 0;
            minX = W; minY = H; maxX = 0; maxY = 0;
            sumX = sumY = sumXX = sumYY = sumXY = 0.0;
            edgeCount = 0;
            tipCount = 0;
        }
    }

    private final Blob blobA = new Blob();
    private final Blob blobB = new Blob();
    private final Blob blobTmp = new Blob();

    private final float[] sectorMaxDist = new float[16];
    private final int[] sectorMaxX = new int[16];
    private final int[] sectorMaxY = new int[16];

    public void processFrame(
            byte[] y160x120,
            byte[] cb160x120,
            byte[] cr160x120,
            HeadPose headPose,
            float sensitivity,
            float skinMultiplier,
            boolean mirrorHands,
            ControllerState outLeft,
            ControllerState outRight,
            HandDetection outLeftDet,
            HandDetection outRightDet) {

        // Adaptive YCbCr skin-tone segmentation
        float crMin = 132f - (skinMultiplier - 1f) * 18f;
        float crMax = 178f + (skinMultiplier - 1f) * 20f;
        float cbMin = 74f - (skinMultiplier - 1f) * 18f;
        float cbMax = 130f + (skinMultiplier - 1f) * 18f;
        int yMin = Math.max(24, (int) (45f / Math.max(0.4f, skinMultiplier)));

        for (int i = 0; i < N; i++) {
            int y = y160x120[i] & 0xFF;
            int cb = cb160x120[i] & 0xFF;
            int cr = cr160x120[i] & 0xFF;
            boolean skin = (y >= yMin && y <= 245 && cb >= cbMin && cb <= cbMax && cr >= crMin && cr <= crMax);
            skinMask[i] = skin ? (byte) 1 : (byte) 0;
        }

        // Find two largest skin-colored blobs
        visitStamp++;
        if (visitStamp > 1_000_000) {
            for (int i = 0; i < N; i++) visited[i] = 0;
            visitStamp = 1;
        }

        blobA.reset();
        blobB.reset();
        final int minBlobArea = (int) (130f / Math.max(0.6f, sensitivity));

        for (int y = 2; y < H - 2; y += 2) {
            int row = y * W;
            for (int x = 2; x < W - 2; x += 2) {
                int idx = row + x;
                if (skinMask[idx] == 0 || visited[idx] == visitStamp) continue;

                // Quick neighbor support check to reject single-pixel noise
                if (skinMask[idx + 1] == 0 && skinMask[idx - 1] == 0) continue;

                extractBlob(idx, blobTmp);
                if (blobTmp.area < minBlobArea) continue;

                if (blobTmp.area > blobA.area) {
                    copyBlob(blobA, blobB);
                    copyBlob(blobTmp, blobA);
                } else if (blobTmp.area > blobB.area) {
                    copyBlob(blobTmp, blobB);
                }
            }
        }

        // Assign detected blobs to Left (0) and Right (1) hands consistently
        Blob leftBlob = null;
        Blob rightBlob = null;
        boolean hasA = blobA.area >= minBlobArea;
        boolean hasB = blobB.area >= minBlobArea;

        if (hasA && hasB) {
            if (blobA.cx <= blobB.cx) {
                leftBlob = blobA;
                rightBlob = blobB;
            } else {
                leftBlob = blobB;
                rightBlob = blobA;
            }
        } else if (hasA) {
            if (prevTracked[0] && !prevTracked[1]) {
                leftBlob = blobA;
            } else if (prevTracked[1] && !prevTracked[0]) {
                rightBlob = blobA;
            } else if (prevTracked[0] && prevTracked[1]) {
                float dL = Math.abs(blobA.cx - smoothCx[0]);
                float dR = Math.abs(blobA.cx - smoothCx[1]);
                if (dL < dR) leftBlob = blobA;
                else rightBlob = blobA;
            } else {
                if (blobA.cx < 0.5f) leftBlob = blobA;
                else rightBlob = blobA;
            }
        }

        if (mirrorHands) {
            Blob t = leftBlob;
            leftBlob = rightBlob;
            rightBlob = t;
        }

        updateHand(0, false, leftBlob, headPose, sensitivity, outLeft, outLeftDet);
        updateHand(1, true, rightBlob, headPose, sensitivity, outRight, outRightDet);
    }

    private void extractBlob(int seedIdx, Blob out) {
        out.reset();
        int head = 0, tail = 0;
        queue[tail++] = seedIdx;
        visited[seedIdx] = visitStamp;

        while (head < tail) {
            int idx = queue[head++];
            int x = idx % W;
            int y = idx / W;

            out.area++;
            if (x < out.minX) out.minX = x;
            if (x > out.maxX) out.maxX = x;
            if (y < out.minY) out.minY = y;
            if (y > out.maxY) out.maxY = y;

            out.sumX += x;
            out.sumY += y;
            out.sumXX += (double) x * x;
            out.sumYY += (double) y * y;
            out.sumXY += (double) x * y;

            boolean isEdge = false;
            if (x > 0) {
                int n = idx - 1;
                if (skinMask[n] == 0) isEdge = true;
                else if (visited[n] != visitStamp) { visited[n] = visitStamp; queue[tail++] = n; }
            }
            if (x < W - 1) {
                int n = idx + 1;
                if (skinMask[n] == 0) isEdge = true;
                else if (visited[n] != visitStamp) { visited[n] = visitStamp; queue[tail++] = n; }
            }
            if (y > 0) {
                int n = idx - W;
                if (skinMask[n] == 0) isEdge = true;
                else if (visited[n] != visitStamp) { visited[n] = visitStamp; queue[tail++] = n; }
            }
            if (y < H - 1) {
                int n = idx + W;
                if (skinMask[n] == 0) isEdge = true;
                else if (visited[n] != visitStamp) { visited[n] = visitStamp; queue[tail++] = n; }
            }
            if (isEdge) out.edgeCount++;
        }

        if (out.area <= 0) return;

        double mx = out.sumX / out.area;
        double my = out.sumY / out.area;
        out.cx = (float) (mx / W);
        out.cy = (float) (my / H);

        // Principal wrist/hand axis from 2nd central moments
        double mu20 = out.sumXX / out.area - mx * mx;
        double mu02 = out.sumYY / out.area - my * my;
        double mu11 = out.sumXY / out.area - mx * my;
        out.angleRad = (float) (0.5 * Math.atan2(2.0 * mu11, mu20 - mu02));

        // Bounding-box fill compactness proxy (high for fist, lower for splayed open hand)
        float bw = Math.max(1f, out.maxX - out.minX + 1f);
        float bh = Math.max(1f, out.maxY - out.minY + 1f);
        out.compactness = Math.min(1f, out.area / (bw * bh));

        // Find up to 5 radial fingertip peaks in upper 16 polar sectors around centroid
        for (int s = 0; s < 16; s++) {
            sectorMaxDist[s] = 0f;
            sectorMaxX[s] = (int) mx;
            sectorMaxY[s] = (int) my;
        }
        int step = Math.max(1, tail / 260);
        for (int i = 0; i < tail; i += step) {
            int idx = queue[i];
            float dx = (idx % W) - (float) mx;
            float dy = (idx / W) - (float) my;
            float d2 = dx * dx + dy * dy;
            if (d2 < 36f) continue;
            float ang = (float) Math.atan2(dy, dx); // -pi..pi
            int sec = (int) (((ang + Math.PI) / (2.0 * Math.PI)) * 16.0) & 15;
            if (d2 > sectorMaxDist[sec]) {
                sectorMaxDist[sec] = d2;
                sectorMaxX[sec] = idx % W;
                sectorMaxY[sec] = idx / W;
            }
        }

        // Peak-pick local maxima significantly beyond mean radius
        float meanR = 0f;
        int nonzero = 0;
        for (int s = 0; s < 16; s++) {
            if (sectorMaxDist[s] > 0f) {
                meanR += (float) Math.sqrt(sectorMaxDist[s]);
                nonzero++;
            }
        }
        meanR = nonzero > 0 ? (meanR / nonzero) : 10f;
        float threshR = meanR * 1.12f;

        out.tipCount = 0;
        for (int s = 0; s < 16 && out.tipCount < 5; s++) {
            float d = (float) Math.sqrt(sectorMaxDist[s]);
            if (d < threshR) continue;
            float prev = (float) Math.sqrt(sectorMaxDist[(s + 15) & 15]);
            float next = (float) Math.sqrt(sectorMaxDist[(s + 1) & 15]);
            if (d >= prev && d >= next) {
                out.tipX[out.tipCount] = (float) sectorMaxX[s] / W;
                out.tipY[out.tipCount] = (float) sectorMaxY[s] / H;
                out.tipCount++;
            }
        }
    }

    private void updateHand(
            int idx,
            boolean isRight,
            Blob blob,
            HeadPose headPose,
            float sensitivity,
            ControllerState outCtrl,
            HandDetection outDet) {

        if (blob == null) {
            holdFrames[idx] = Math.max(0, holdFrames[idx] - 1);
            if (holdFrames[idx] == 0) {
                prevTracked[idx] = false;
                outCtrl.reset();
                outDet.clear();
            } else {
                // Keep short coasting pose to avoid flicker on fast movement
                outCtrl.tracked = true;
            }
            return;
        }

        float areaRatio = (float) blob.area / N;
        // Monocular depth estimate: hand occupying ~6% frame ≈ 0.35m, ~1.5% ≈ 0.72m
        float estDepth = clamp(0.088f / (float) Math.sqrt(Math.max(0.004f, areaRatio)), 0.24f, 0.95f);

        float alpha = prevTracked[idx] ? 0.35f : 1.0f;
        smoothCx[idx] = lerp(smoothCx[idx], blob.cx, alpha);
        smoothCy[idx] = lerp(smoothCy[idx], blob.cy, alpha);
        smoothDepth[idx] = lerp(smoothDepth[idx], estDepth, alpha * 0.7f);
        smoothArea[idx] = lerp(smoothArea[idx], areaRatio, 0.2f);
        smoothAngle[idx] = lerp(smoothAngle[idx], blob.angleRad, alpha);
        prevTracked[idx] = true;
        holdFrames[idx] = 5;

        // Classify hand gesture -> VR controller trigger/grip/buttons
        float rawTrigger = 0f;
        float rawGrip = 0f;
        int gesture = ControllerState.GESTURE_OPEN;
        int buttons = 0;

        float aspect = (float) (blob.maxY - blob.minY + 1) / Math.max(1f, blob.maxX - blob.minX + 1);
        boolean areaDrop = areaRatio < smoothArea[idx] * 0.82f;

        if (blob.compactness > 0.66f && blob.tipCount <= 1) {
            // Compact rounded silhouette -> Fist / Grab
            gesture = ControllerState.GESTURE_FIST;
            rawGrip = clamp((blob.compactness - 0.50f) * 3.0f, 0f, 1f);
            rawTrigger = 0.65f * rawGrip;
            buttons |= ControllerState.BTN_GRIP_TOUCH | ControllerState.BTN_GRIP_CLICK;
            if (rawTrigger > 0.5f) buttons |= ControllerState.BTN_TRIGGER_TOUCH;
        } else if (blob.tipCount == 1 && aspect > 1.1f) {
            // Single extended fingertip -> Point / aim trigger
            gesture = ControllerState.GESTURE_POINT;
            rawTrigger = areaDrop ? 0.95f : 0.45f;
            buttons |= ControllerState.BTN_TRIGGER_TOUCH;
            if (rawTrigger > 0.75f) buttons |= ControllerState.BTN_TRIGGER_CLICK;
        } else if (blob.tipCount == 2 || (blob.compactness > 0.54f && blob.tipCount <= 3)) {
            // Two peaks or pinching contraction -> Index pinch (Trigger!)
            gesture = ControllerState.GESTURE_PINCH_INDEX;
            rawTrigger = clamp(0.65f + (blob.compactness - 0.48f) * 2.0f, 0.5f, 1f);
            buttons |= ControllerState.BTN_TRIGGER_TOUCH | ControllerState.BTN_TRIGGER_CLICK;
        } else if (smoothCy[idx] < 0.20f && blob.tipCount >= 4) {
            // Open palm held high in view -> Menu / System toggle gesture
            gesture = ControllerState.GESTURE_PALM_MENU;
            buttons |= ControllerState.BTN_MENU;
        } else if (blob.tipCount == 3) {
            // Three extended peaks -> Middle pinch / secondary button
            gesture = ControllerState.GESTURE_PINCH_MIDDLE;
            rawGrip = 0.85f;
            buttons |= ControllerState.BTN_GRIP_TOUCH | ControllerState.BTN_GRIP_CLICK | ControllerState.BTN_PRIMARY;
        } else {
            gesture = ControllerState.GESTURE_OPEN;
        }

        // Virtual thumbstick when pinching index and moving laterally relative to pinch anchor
        if ((buttons & ControllerState.BTN_TRIGGER_CLICK) != 0) {
            if (smoothTrig[idx] < 0.5f) {
                anchorX[idx] = smoothCx[idx];
                anchorY[idx] = smoothCy[idx];
            }
            outCtrl.thumbX = clamp((smoothCx[idx] - anchorX[idx]) * 8f * sensitivity, -1f, 1f);
            outCtrl.thumbY = clamp((anchorY[idx] - smoothCy[idx]) * 8f * sensitivity, -1f, 1f);
        } else {
            outCtrl.thumbX *= 0.6f;
            outCtrl.thumbY *= 0.6f;
        }

        smoothTrig[idx] = lerp(smoothTrig[idx], rawTrigger, 0.45f);
        smoothGrip[idx] = lerp(smoothGrip[idx], rawGrip, 0.45f);

        // Project normalized 2D image coordinates to HMD-local OpenVR coordinates (+X right, +Y up, -Z forward)
        float ndcX = (smoothCx[idx] - 0.5f) * 2f;
        float ndcY = (0.5f - smoothCy[idx]) * 2f;
        float d = smoothDepth[idx];
        float localX = ndcX * TAN_HALF_H * d * (0.85f + 0.15f * sensitivity);
        float localY = ndcY * TAN_HALF_V * d * (0.85f + 0.15f * sensitivity) - 0.04f; // offset below eye line
        float localZ = -d;

        headPose.rotateVector(localX, localY, localZ, tmpVec);
        outCtrl.tracked = true;
        outCtrl.gesture = gesture;
        outCtrl.buttons = buttons;
        outCtrl.px = headPose.px + tmpVec[0];
        outCtrl.py = headPose.py + tmpVec[1];
        outCtrl.pz = headPose.pz + tmpVec[2];

        // Controller orientation = head orientation * small local wrist tilt quaternion
        float pitch = clamp(ndcY * 0.35f, -0.5f, 0.5f);
        float yaw = clamp(-ndcX * 0.45f, -0.6f, 0.6f);
        float roll = clamp(smoothAngle[idx] * 0.5f, -0.8f, 0.8f);
        eulerToQuat(pitch, yaw, roll, tmpQuat);
        float[] worldQ = new float[4];
        HeadPose.quatMul(
                headPose.qx, headPose.qy, headPose.qz, headPose.qw,
                tmpQuat[0], tmpQuat[1], tmpQuat[2], tmpQuat[3],
                worldQ);
        outCtrl.qx = worldQ[0];
        outCtrl.qy = worldQ[1];
        outCtrl.qz = worldQ[2];
        outCtrl.qw = worldQ[3];

        outCtrl.trigger = smoothTrig[idx];
        outCtrl.grip = smoothGrip[idx];

        // Finger curl estimates for SteamVR skeletal input
        float baseCurl = gesture == ControllerState.GESTURE_FIST ? 0.95f : (1f - Math.min(1f, blob.tipCount / 5f));
        outCtrl.fingerCurls[0] = clamp(gesture == ControllerState.GESTURE_PINCH_INDEX ? 0.7f : baseCurl, 0f, 1f);
        outCtrl.fingerCurls[1] = clamp(smoothTrig[idx], 0f, 1f);
        outCtrl.fingerCurls[2] = clamp(smoothGrip[idx], 0f, 1f);
        outCtrl.fingerCurls[3] = clamp(baseCurl, 0f, 1f);
        outCtrl.fingerCurls[4] = clamp(baseCurl, 0f, 1f);

        // Fill 2D overlay metadata for preview / HUD
        outDet.active = true;
        outDet.isRight = isRight;
        outDet.cx = smoothCx[idx];
        outDet.cy = smoothCy[idx];
        outDet.minX = (float) blob.minX / W;
        outDet.minY = (float) blob.minY / H;
        outDet.maxX = (float) blob.maxX / W;
        outDet.maxY = (float) blob.maxY / H;
        outDet.areaRatio = areaRatio;
        outDet.compactness = blob.compactness;
        outDet.wristAngleRad = smoothAngle[idx];
        outDet.estimatedDepthM = d;
        outDet.gesture = gesture;
        outDet.trigger = outCtrl.trigger;
        outDet.grip = outCtrl.grip;
        outDet.tipCount = blob.tipCount;
        System.arraycopy(blob.tipX, 0, outDet.tipX, 0, blob.tipCount);
        System.arraycopy(blob.tipY, 0, outDet.tipY, 0, blob.tipCount);
    }

    private static void copyBlob(Blob src, Blob dst) {
        dst.area = src.area;
        dst.minX = src.minX;
        dst.minY = src.minY;
        dst.maxX = src.maxX;
        dst.maxY = src.maxY;
        dst.cx = src.cx;
        dst.cy = src.cy;
        dst.angleRad = src.angleRad;
        dst.compactness = src.compactness;
        dst.edgeCount = src.edgeCount;
        dst.tipCount = src.tipCount;
        System.arraycopy(src.tipX, 0, dst.tipX, 0, 5);
        System.arraycopy(src.tipY, 0, dst.tipY, 0, 5);
    }

    private static void eulerToQuat(float pitch, float yaw, float roll, float[] out) {
        float cp = (float) Math.cos(pitch * 0.5f), sp = (float) Math.sin(pitch * 0.5f);
        float cy = (float) Math.cos(yaw * 0.5f), sy = (float) Math.sin(yaw * 0.5f);
        float cr = (float) Math.cos(roll * 0.5f), sr = (float) Math.sin(roll * 0.5f);
        out[3] = cr * cp * cy + sr * sp * sy;
        out[0] = cr * sp * cy + sr * cp * sy;
        out[1] = cr * cp * sy - sr * sp * cy;
        out[2] = sr * cp * cy - cr * sp * sy;
    }

    private static float lerp(float a, float b, float t) {
        return a + (b - a) * t;
    }

    private static float clamp(float v, float min, float max) {
        return v < min ? min : (v > max ? max : v);
    }
}
