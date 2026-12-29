package com.pocketvr.app.tracking;

import com.pocketvr.app.model.ControllerState;
import com.pocketvr.app.model.HandDetection;
import com.pocketvr.app.model.HeadPose;

/**
 * Upgraded offline rear-camera hand tracker converting upright 160x120 Y/Cb/Cr frames into
 * Left/Right OpenVR controller states AND anatomical 5-finger curl poses for the 3D Virtual Hand.
 *
 * Key real-device improvements:
 * 1. Inclusive multi-illuminant YCbCr + RGB skin detection (works across diverse skin tones
 *    and indoor warm/cool/dim lighting while rejecting neutral walls and shadows).
 * 2. Subtle temporal motion assist so moving hands stand out even against warm backgrounds.
 * 3. Fast 3x3 morphological hole-fill/bridge pass so thin fingers stay connected to the palm.
 * 4. Lower area threshold + 8-frame temporal coasting to eliminate hand flicker.
 * 5. Anatomical fingertip sorting & per-finger curl estimation (Thumb..Pinky) + handScale.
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
    private final byte[] rawMask = new byte[N];
    private final byte[] prevLuma = new byte[N];
    private boolean hasPrevLuma = false;

    private final int[] visited = new int[N];
    private final int[] queue = new int[N];
    private int visitStamp = 1;

    public volatile int lastSkinPixelCount = 0;

    // Temporal smoothing state per hand (0 = left, 1 = right)
    private final boolean[] prevTracked = new boolean[2];
    private final float[] smoothCx = new float[2];
    private final float[] smoothCy = new float[2];
    private final float[] smoothDepth = new float[2];
    private final float[] smoothArea = new float[2];
    private final float[] smoothAngle = new float[2];
    private final float[] smoothTrig = new float[2];
    private final float[] smoothGrip = new float[2];
    private final float[] smoothScale = new float[]{1f, 1f};
    private final float[][] smoothCurls = new float[2][5];
    private final int[] holdFrames = new int[2];
    private final float[] anchorX = new float[2];
    private final float[] anchorY = new float[2];
    private final float[] tmpVec = new float[3];
    private final float[] tmpQuat = new float[4];
    private final float[] worldQ = new float[4];

    private static final class Blob {
        int area;
        int minX, minY, maxX, maxY;
        double sumX, sumY, sumXX, sumYY, sumXY;
        int tipCount;
        final float[] tipX = new float[5];
        final float[] tipY = new float[5];
        final float[] tipAng = new float[5];
        float cx, cy, angleRad, compactness;

        void reset() {
            area = 0;
            minX = W; minY = H; maxX = 0; maxY = 0;
            sumX = sumY = sumXX = sumYY = sumXY = 0.0;
            tipCount = 0;
        }
    }

    private final Blob blobA = new Blob();
    private final Blob blobB = new Blob();
    private final Blob blobTmp = new Blob();

    private final float[] sectorMaxDist = new float[20];
    private final int[] sectorMaxX = new int[20];
    private final int[] sectorMaxY = new int[20];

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

        float mult = Math.max(0.5f, Math.min(2.0f, skinMultiplier));

        // Broad, inclusive YCbCr bounds calibrated for diverse skin tones & indoor lighting
        float crMin = 124f - (mult - 1f) * 18f;
        float crMax = 186f + (mult - 1f) * 18f;
        float cbMin = 68f - (mult - 1f) * 16f;
        float cbMax = 136f + (mult - 1f) * 16f;
        int yMin = Math.max(20, (int) (34f / mult));

        // Slightly tighter secondary core for dim/moving boost
        float crCoreMin = crMin + 5f;
        float cbCoreMax = cbMax - 5f;

        int rawCount = 0;
        for (int i = 0; i < N; i++) {
            int y = y160x120[i] & 0xFF;
            int cb = cb160x120[i] & 0xFF;
            int cr = cr160x120[i] & 0xFF;

            boolean yOk = (y >= yMin && y <= 248);
            boolean skin = false;

            if (yOk && cb >= cbMin && cb <= cbMax && cr >= crMin && cr <= crMax) {
                // Convert chrominance to approximate RGB differences to reject neutral beige/grey walls
                int u = cb - 128;
                int v = cr - 128;
                int r = y + ((359 * v) >> 8);
                int g = y - ((88 * u + 183 * v) >> 8);
                int b = y + ((454 * u) >> 8);
                if (r > g + 6 && r > b + 12 && r > 45) {
                    skin = true;
                } else if (hasPrevLuma && Math.abs(y - (prevLuma[i] & 0xFF)) > 14
                        && cr >= crCoreMin && cb <= cbCoreMax) {
                    // Motion-assisted rescue in dim/warm lighting
                    skin = true;
                }
            }
            rawMask[i] = skin ? (byte) 1 : (byte) 0;
            if (skin) rawCount++;
        }

        System.arraycopy(y160x120, 0, prevLuma, 0, N);
        hasPrevLuma = true;

        // Fast 3x3 morphological majority bridge to remove isolated noise AND reconnect thin fingers
        int skinCount = 0;
        for (int py = 1; py < H - 1; py++) {
            int row = py * W;
            for (int px = 1; px < W - 1; px++) {
                int idx = row + px;
                int sum = (rawMask[idx] & 1)
                        + (rawMask[idx - 1] & 1) + (rawMask[idx + 1] & 1)
                        + (rawMask[idx - W] & 1) + (rawMask[idx + W] & 1)
                        + (rawMask[idx - W - 1] & 1) + (rawMask[idx - W + 1] & 1)
                        + (rawMask[idx + W - 1] & 1) + (rawMask[idx + W + 1] & 1);
                boolean keep = sum >= 4 || (rawMask[idx] != 0 && sum >= 3);
                skinMask[idx] = keep ? (byte) 1 : (byte) 0;
                if (keep) skinCount++;
            }
        }
        lastSkinPixelCount = skinCount;

        // Find two largest skin-colored hand blobs
        visitStamp++;
        if (visitStamp > 1_000_000) {
            for (int i = 0; i < N; i++) visited[i] = 0;
            visitStamp = 1;
        }

        blobA.reset();
        blobB.reset();
        // Lowered threshold so hands held farther out at arm's length track reliably
        final int minBlobArea = (int) (75f / Math.max(0.6f, sensitivity));

        for (int y = 2; y < H - 2; y += 2) {
            int row = y * W;
            for (int x = 2; x < W - 2; x += 2) {
                int idx = row + x;
                if (skinMask[idx] == 0 || visited[idx] == visitStamp) continue;

                extractBlob(idx, blobTmp);
                if (blobTmp.area < minBlobArea) continue;

                // Ignore giant whole-wall false positives (> 45% of entire frame)
                if (blobTmp.area > N * 0.45f) continue;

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

            if (x > 0) {
                int n = idx - 1;
                if (skinMask[n] != 0 && visited[n] != visitStamp) { visited[n] = visitStamp; queue[tail++] = n; }
            }
            if (x < W - 1) {
                int n = idx + 1;
                if (skinMask[n] != 0 && visited[n] != visitStamp) { visited[n] = visitStamp; queue[tail++] = n; }
            }
            if (y > 0) {
                int n = idx - W;
                if (skinMask[n] != 0 && visited[n] != visitStamp) { visited[n] = visitStamp; queue[tail++] = n; }
            }
            if (y < H - 1) {
                int n = idx + W;
                if (skinMask[n] != 0 && visited[n] != visitStamp) { visited[n] = visitStamp; queue[tail++] = n; }
            }
        }

        if (out.area <= 0) return;

        double mx = out.sumX / out.area;
        double my = out.sumY / out.area;
        out.cx = (float) (mx / W);
        out.cy = (float) (my / H);

        // Principal axis from 2nd central moments (used for wrist roll/tilt)
        double mu20 = out.sumXX / out.area - mx * mx;
        double mu02 = out.sumYY / out.area - my * my;
        double mu11 = out.sumXY / out.area - mx * my;
        out.angleRad = (float) (0.5 * Math.atan2(2.0 * mu11, mu20 - mu02));

        float bw = Math.max(1f, out.maxX - out.minX + 1f);
        float bh = Math.max(1f, out.maxY - out.minY + 1f);
        out.compactness = Math.min(1f, out.area / (bw * bh));

        // 20 polar sectors around centroid to catch up to 5 radial fingertip peaks cleanly
        for (int s = 0; s < 20; s++) {
            sectorMaxDist[s] = 0f;
            sectorMaxX[s] = (int) mx;
            sectorMaxY[s] = (int) my;
        }
        int step = Math.max(1, tail / 320);
        for (int i = 0; i < tail; i += step) {
            int idx = queue[i];
            float dx = (idx % W) - (float) mx;
            float dy = (idx / W) - (float) my;
            // Focus peaks primarily on upper/side finger arc (exclude bottom wrist edge)
            if (dy > bh * 0.30f) continue;
            float d2 = dx * dx + dy * dy;
            if (d2 < 25f) continue;
            float ang = (float) Math.atan2(dy, dx);
            int sec = (int) (((ang + Math.PI) / (2.0 * Math.PI)) * 20.0) % 20;
            if (sec < 0) sec += 20;
            if (d2 > sectorMaxDist[sec]) {
                sectorMaxDist[sec] = d2;
                sectorMaxX[sec] = idx % W;
                sectorMaxY[sec] = idx / W;
            }
        }

        float meanR = 0f;
        int nonzero = 0;
        for (int s = 0; s < 20; s++) {
            if (sectorMaxDist[s] > 0f) {
                meanR += (float) Math.sqrt(sectorMaxDist[s]);
                nonzero++;
            }
        }
        meanR = nonzero > 0 ? (meanR / nonzero) : 8f;
        float threshR = meanR * 1.09f;

        out.tipCount = 0;
        for (int s = 0; s < 20 && out.tipCount < 5; s++) {
            float d = (float) Math.sqrt(sectorMaxDist[s]);
            if (d < threshR) continue;
            float prev = (float) Math.sqrt(sectorMaxDist[(s + 19) % 20]);
            float next = (float) Math.sqrt(sectorMaxDist[(s + 1) % 20]);
            if (d >= prev && d >= next) {
                out.tipX[out.tipCount] = (float) sectorMaxX[s] / W;
                out.tipY[out.tipCount] = (float) sectorMaxY[s] / H;
                out.tipAng[out.tipCount] = (float) Math.atan2(
                        sectorMaxY[s] - my, sectorMaxX[s] - mx);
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
                outCtrl.tracked = true;
            }
            return;
        }

        float areaRatio = (float) blob.area / N;
        float estDepth = clamp(0.092f / (float) Math.sqrt(Math.max(0.003f, areaRatio)), 0.25f, 0.90f);
        float estScale = clamp((float) Math.sqrt(areaRatio / 0.032f), 0.78f, 1.30f);

        float alpha = prevTracked[idx] ? 0.40f : 1.0f;
        smoothCx[idx] = lerp(smoothCx[idx], blob.cx, alpha);
        smoothCy[idx] = lerp(smoothCy[idx], blob.cy, alpha);
        smoothDepth[idx] = lerp(smoothDepth[idx], estDepth, alpha * 0.65f);
        smoothArea[idx] = lerp(smoothArea[idx], areaRatio, 0.18f);
        smoothAngle[idx] = lerp(smoothAngle[idx], blob.angleRad, alpha * 0.6f);
        smoothScale[idx] = lerp(smoothScale[idx], estScale, 0.25f);
        prevTracked[idx] = true;
        holdFrames[idx] = 8;

        // Classify hand gesture -> VR controller trigger/grip/buttons + natural 5-finger curls
        float rawTrigger = 0f;
        float rawGrip = 0f;
        int gesture;
        int buttons = 0;

        float[] targetCurls = new float[5]; // thumb, index, middle, ring, pinky
        float aspect = (float) (blob.maxY - blob.minY + 1) / Math.max(1f, blob.maxX - blob.minX + 1);
        boolean areaDrop = areaRatio < smoothArea[idx] * 0.84f;

        if (blob.compactness > 0.65f && blob.tipCount <= 1) {
            // Fist / Grab
            gesture = ControllerState.GESTURE_FIST;
            rawGrip = clamp((blob.compactness - 0.48f) * 3.0f, 0.55f, 1f);
            rawTrigger = 0.65f * rawGrip;
            buttons |= ControllerState.BTN_GRIP_TOUCH | ControllerState.BTN_GRIP_CLICK;
            targetCurls[0] = 0.75f;
            targetCurls[1] = 0.95f;
            targetCurls[2] = 0.98f;
            targetCurls[3] = 0.98f;
            targetCurls[4] = 0.98f;
        } else if (blob.tipCount == 1 && aspect > 1.05f) {
            // Point (index extended, others curled!)
            gesture = ControllerState.GESTURE_POINT;
            rawTrigger = areaDrop ? 0.92f : 0.35f;
            buttons |= ControllerState.BTN_TRIGGER_TOUCH;
            if (rawTrigger > 0.72f) buttons |= ControllerState.BTN_TRIGGER_CLICK;
            targetCurls[0] = 0.55f;
            targetCurls[1] = 0.04f;
            targetCurls[2] = 0.92f;
            targetCurls[3] = 0.94f;
            targetCurls[4] = 0.96f;
        } else if (blob.tipCount == 2 || (blob.compactness > 0.55f && blob.tipCount <= 3)) {
            // Index pinch (thumb + index touch, other fingers relaxed/slightly open)
            gesture = ControllerState.GESTURE_PINCH_INDEX;
            rawTrigger = clamp(0.70f + (blob.compactness - 0.48f) * 1.8f, 0.60f, 1f);
            buttons |= ControllerState.BTN_TRIGGER_TOUCH | ControllerState.BTN_TRIGGER_CLICK;
            targetCurls[0] = 0.62f;
            targetCurls[1] = 0.68f;
            targetCurls[2] = 0.25f;
            targetCurls[3] = 0.28f;
            targetCurls[4] = 0.32f;
        } else if (smoothCy[idx] < 0.20f && blob.tipCount >= 4) {
            // Open palm raised high -> Menu button
            gesture = ControllerState.GESTURE_PALM_MENU;
            buttons |= ControllerState.BTN_MENU;
            for (int f = 0; f < 5; f++) targetCurls[f] = 0.02f;
        } else if (blob.tipCount == 3) {
            // Three fingers / middle pinch
            gesture = ControllerState.GESTURE_PINCH_MIDDLE;
            rawGrip = 0.80f;
            buttons |= ControllerState.BTN_GRIP_TOUCH | ControllerState.BTN_GRIP_CLICK | ControllerState.BTN_PRIMARY;
            targetCurls[0] = 0.45f;
            targetCurls[1] = 0.08f;
            targetCurls[2] = 0.12f;
            targetCurls[3] = 0.82f;
            targetCurls[4] = 0.88f;
        } else {
            // Open palm! All 5 fingers naturally extended
            gesture = ControllerState.GESTURE_OPEN;
            float spreadCurl = clamp(0.30f - blob.tipCount * 0.055f, 0.02f, 0.22f);
            for (int f = 0; f < 5; f++) targetCurls[f] = spreadCurl;
        }

        // Smooth individual finger curls for silky-smooth 3D virtual hand animation
        for (int f = 0; f < 5; f++) {
            smoothCurls[idx][f] = lerp(smoothCurls[idx][f], targetCurls[f], 0.38f);
        }

        // Virtual thumbstick during index pinch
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

        smoothTrig[idx] = lerp(smoothTrig[idx], rawTrigger, 0.42f);
        smoothGrip[idx] = lerp(smoothGrip[idx], rawGrip, 0.42f);

        // Project 2D camera coords into HMD-local OpenVR 3D space (+X right, +Y up, -Z forward)
        float ndcX = (smoothCx[idx] - 0.5f) * 2f;
        float ndcY = (0.5f - smoothCy[idx]) * 2f;
        float d = smoothDepth[idx];
        float localX = ndcX * TAN_HALF_H * d * (0.90f + 0.10f * sensitivity);
        float localY = ndcY * TAN_HALF_V * d * (0.90f + 0.10f * sensitivity) - 0.03f;
        float localZ = -d;

        headPose.rotateVector(localX, localY, localZ, tmpVec);
        outCtrl.tracked = true;
        outCtrl.gesture = gesture;
        outCtrl.buttons = buttons;
        outCtrl.px = headPose.px + tmpVec[0];
        outCtrl.py = headPose.py + tmpVec[1];
        outCtrl.pz = headPose.pz + tmpVec[2];

        // Orientation matching real hand roll/pitch/yaw in front of rear camera
        float pitch = clamp(ndcY * 0.35f, -0.55f, 0.55f);
        float yaw = clamp(-ndcX * 0.45f, -0.65f, 0.65f);
        float roll = clamp((smoothAngle[idx] + (float) Math.PI * 0.5f) * 0.35f, -0.9f, 0.9f);
        eulerToQuat(pitch, yaw, roll, tmpQuat);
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
        System.arraycopy(smoothCurls[idx], 0, outCtrl.fingerCurls, 0, 5);

        // Fill overlay & 3D virtual hand metadata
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
        outDet.handScale = smoothScale[idx];
        outDet.gesture = gesture;
        outDet.trigger = outCtrl.trigger;
        outDet.grip = outCtrl.grip;
        outDet.tipCount = blob.tipCount;
        System.arraycopy(blob.tipX, 0, outDet.tipX, 0, blob.tipCount);
        System.arraycopy(blob.tipY, 0, outDet.tipY, 0, blob.tipCount);
        System.arraycopy(smoothCurls[idx], 0, outDet.fingerCurls, 0, 5);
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
        dst.tipCount = src.tipCount;
        System.arraycopy(src.tipX, 0, dst.tipX, 0, 5);
        System.arraycopy(src.tipY, 0, dst.tipY, 0, 5);
        System.arraycopy(src.tipAng, 0, dst.tipAng, 0, 5);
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
