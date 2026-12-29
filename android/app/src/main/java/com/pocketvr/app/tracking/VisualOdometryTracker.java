package com.pocketvr.app.tracking;

import java.util.Arrays;

/**
 * Zero-allocation rear-camera optical-flow 6DoF positional estimator (Visual-Inertial Odometry).
 *
 * Uses a downsampled luminance grid (160x120), performs fast SAD block matching across high-gradient
 * background cells (skipping moving hand skin mask regions), subtracts expected IMU rotational flow,
 * takes median residual flow for outlier immunity, and integrates head translation in OpenVR space.
 */
public final class VisualOdometryTracker {
    public static final int GRID_W = 160;
    public static final int GRID_H = 120;

    private static final int COLS = 8;
    private static final int ROWS = 5;
    private static final int MAX_CELLS = COLS * ROWS; // 40
    private static final int PATCH_HALF = 4;          // 9x9 patch
    private static final int SEARCH_RADIUS = 6;       // +/- 6 px

    private final byte[] prevLuma = new byte[GRID_W * GRID_H];
    private final byte[] curLuma = new byte[GRID_W * GRID_H];
    private boolean hasPrev = false;
    private long prevTimestampNs = 0L;

    private final float[] flowDx = new float[MAX_CELLS];
    private final float[] flowDy = new float[MAX_CELLS];
    private final float[] scaleEst = new float[MAX_CELLS];
    private final float[] sortedTmp = new float[MAX_CELLS];

    // Integrated world position in OpenVR meters
    private float posX = 0f;
    private float posY = 1.62f;
    private float posZ = 0f;
    private float velX = 0f, velY = 0f, velZ = 0f;
    private float baseEyeHeight = 1.62f;

    // Debug outputs
    public int lastFeatureCount = 0;
    public float lastFlowX = 0f;
    public float lastFlowY = 0f;
    public int debugVectorCount = 0;
    public final float[] debugVectors = new float[MAX_CELLS * 4];

    public void reset(float eyeHeightMeters) {
        this.baseEyeHeight = eyeHeightMeters;
        this.posX = 0f;
        this.posY = eyeHeightMeters;
        this.posZ = 0f;
        this.velX = 0f;
        this.velY = 0f;
        this.velZ = 0f;
        this.hasPrev = false;
        this.debugVectorCount = 0;
    }

    public void setBaseEyeHeight(float eyeHeightMeters) {
        float dy = eyeHeightMeters - this.baseEyeHeight;
        this.baseEyeHeight = eyeHeightMeters;
        this.posY += dy;
    }

    /**
     * Process a downsampled 160x120 luminance frame with optional hand skin mask to exclude
     * moving hands from corrupting background camera pose estimation.
     */
    public void processFrame(
            byte[] luma160x120,
            byte[] skinMask160x120,
            long timestampNs,
            float[] headQuat,
            float[] angVelRadSec,
            float sensitivity) {
        System.arraycopy(luma160x120, 0, curLuma, 0, GRID_W * GRID_H);

        if (!hasPrev || prevTimestampNs == 0L) {
            System.arraycopy(curLuma, 0, prevLuma, 0, GRID_W * GRID_H);
            prevTimestampNs = timestampNs;
            hasPrev = true;
            return;
        }

        float dt = (timestampNs - prevTimestampNs) * 1e-9f;
        prevTimestampNs = timestampNs;
        if (dt < 0.004f || dt > 0.25f) {
            System.arraycopy(curLuma, 0, prevLuma, 0, GRID_W * GRID_H);
            return;
        }

        // Approximate focal length in downsampled pixels for typical 65-deg HFOV phone rear cam
        final float fx = 125f;
        final float fy = 125f;

        // Expected rotational optical flow per pixel from gyro angular velocity
        float rotFlowX = -angVelRadSec[1] * dt * fx; // yaw right -> world shifts left
        float rotFlowY =  angVelRadSec[0] * dt * fy; // pitch up  -> world shifts down

        int cellW = (GRID_W - 2 * (PATCH_HALF + SEARCH_RADIUS)) / COLS;
        int cellH = (GRID_H - 2 * (PATCH_HALF + SEARCH_RADIUS)) / ROWS;
        int startX = PATCH_HALF + SEARCH_RADIUS;
        int startY = PATCH_HALF + SEARCH_RADIUS;

        int validCount = 0;
        int vecCount = 0;

        for (int r = 0; r < ROWS; r++) {
            for (int c = 0; c < COLS; c++) {
                int cx = startX + c * cellW + cellW / 2;
                int cy = startY + r * cellH + cellH / 2;

                // Exclude hand foreground mask so hand waving never drags head position
                if (skinMask160x120 != null && skinMask160x120[cy * GRID_W + cx] != 0) {
                    continue;
                }

                // Check local texture gradient so we ignore blank walls
                int grad = computeGradient(prevLuma, cx, cy);
                if (grad < 180) continue;

                int bestDx = 0;
                int bestDy = 0;
                int bestSad = Integer.MAX_VALUE;
                int zeroSad = computeSad(prevLuma, curLuma, cx, cy, 0, 0);

                // Coarse step 2 search first, then local refine +/- 1
                for (int dy = -SEARCH_RADIUS; dy <= SEARCH_RADIUS; dy += 2) {
                    for (int dx = -SEARCH_RADIUS; dx <= SEARCH_RADIUS; dx += 2) {
                        int sad = computeSad(prevLuma, curLuma, cx, cy, dx, dy);
                        if (sad < bestSad) {
                            bestSad = sad;
                            bestDx = dx;
                            bestDy = dy;
                        }
                    }
                }
                int rdx = bestDx, rdy = bestDy;
                for (int dy = -1; dy <= 1; dy++) {
                    for (int dx = -1; dx <= 1; dx++) {
                        int ndx = rdx + dx;
                        int ndy = rdy + dy;
                        if (Math.abs(ndx) > SEARCH_RADIUS || Math.abs(ndy) > SEARCH_RADIUS) continue;
                        int sad = computeSad(prevLuma, curLuma, cx, cy, ndx, ndy);
                        if (sad < bestSad) {
                            bestSad = sad;
                            bestDx = ndx;
                            bestDy = ndy;
                        }
                    }
                }

                // Reject poor matches / occlusion
                if (bestSad > 3200 || (zeroSad > 0 && bestSad > zeroSad * 1.15f)) continue;

                float resDx = bestDx - rotFlowX;
                float resDy = bestDy - rotFlowY;

                flowDx[validCount] = resDx;
                flowDy[validCount] = resDy;

                // Radial divergence proxy for forward/backward (Z) head motion
                float rx = (cx - GRID_W * 0.5f) / (GRID_W * 0.5f);
                float ry = (cy - GRID_H * 0.5f) / (GRID_H * 0.5f);
                float rr = rx * rx + ry * ry;
                if (rr > 0.15f) {
                    scaleEst[validCount] = (resDx * rx + resDy * ry) / rr;
                } else {
                    scaleEst[validCount] = 0f;
                }
                validCount++;

                if (vecCount < MAX_CELLS) {
                    int base = vecCount * 4;
                    debugVectors[base] = (float) cx / GRID_W;
                    debugVectors[base + 1] = (float) cy / GRID_H;
                    debugVectors[base + 2] = (float) (cx + bestDx * 2) / GRID_W;
                    debugVectors[base + 3] = (float) (cy + bestDy * 2) / GRID_H;
                    vecCount++;
                }
            }
        }

        lastFeatureCount = validCount;
        debugVectorCount = vecCount;

        if (validCount >= 6) {
            float medDx = median(flowDx, validCount);
            float medDy = median(flowDy, validCount);
            float medScale = median(scaleEst, validCount);

            // Deadzone suppresses sensor noise when head is still
            if (Math.abs(medDx) < 0.35f) medDx = 0f;
            if (Math.abs(medDy) < 0.35f) medDy = 0f;
            if (Math.abs(medScale) < 0.45f) medScale = 0f;

            lastFlowX = medDx;
            lastFlowY = medDy;

            // Camera moves opposite to background flow; convert pixel flow -> approximate meters
            // Assumes typical indoor room depth ~1.8m (tuned via sensitivity slider)
            float roomScale = 1.8f * sensitivity;
            float localDeltaX = -(medDx / fx) * roomScale;
            float localDeltaY = (medDy / fy) * roomScale;
            float localDeltaZ = -(medScale / fx) * roomScale * 1.15f;

            // Rotate camera-space delta into OpenVR world space using head quaternion
            float qx = headQuat[0], qy = headQuat[1], qz = headQuat[2], qw = headQuat[3];
            float tx = 2f * (qy * localDeltaZ - qz * localDeltaY);
            float ty = 2f * (qz * localDeltaX - qx * localDeltaZ);
            float tz = 2f * (qx * localDeltaY - qy * localDeltaX);
            float wx = localDeltaX + qw * tx + (qy * tz - qz * ty);
            float wy = localDeltaY + qw * ty + (qz * tx - qx * tz);
            float wz = localDeltaZ + qw * tz + (qx * ty - qy * tx);

            // Low-pass blend + clamp max single-step jump
            wx = clamp(wx, -0.06f, 0.06f);
            wy = clamp(wy, -0.06f, 0.06f);
            wz = clamp(wz, -0.06f, 0.06f);

            velX = 0.7f * velX + 0.3f * (wx / dt);
            velY = 0.7f * velY + 0.3f * (wy / dt);
            velZ = 0.7f * velZ + 0.3f * (wz / dt);

            posX += wx;
            posY += wy;
            posZ += wz;

            // Gentle room boundary clamp (3.5m radius playspace)
            posX = clamp(posX, -2.5f, 2.5f);
            posY = clamp(posY, 0.4f, 2.6f);
            posZ = clamp(posZ, -2.5f, 2.5f);
        } else {
            // Dampen velocity when feature count is low
            velX *= 0.85f;
            velY *= 0.85f;
            velZ *= 0.85f;
        }

        // Subtle drift return toward neutral playspace height if idle
        posY += (baseEyeHeight - posY) * 0.002f;

        System.arraycopy(curLuma, 0, prevLuma, 0, GRID_W * GRID_H);
    }

    public void getPositionAndVelocity(float[] outPos, float[] outVel) {
        outPos[0] = posX;
        outPos[1] = posY;
        outPos[2] = posZ;
        if (outVel != null) {
            outVel[0] = velX;
            outVel[1] = velY;
            outVel[2] = velZ;
        }
    }

    private static int computeGradient(byte[] img, int cx, int cy) {
        int sum = 0;
        for (int y = cy - 2; y <= cy + 2; y += 2) {
            int row = y * GRID_W;
            for (int x = cx - 2; x <= cx + 2; x += 2) {
                int gx = Math.abs((img[row + x + 1] & 0xFF) - (img[row + x - 1] & 0xFF));
                int gy = Math.abs((img[(y + 1) * GRID_W + x] & 0xFF) - (img[(y - 1) * GRID_W + x] & 0xFF));
                sum += gx + gy;
            }
        }
        return sum;
    }

    private static int computeSad(byte[] prev, byte[] cur, int cx, int cy, int dx, int dy) {
        int sad = 0;
        for (int py = -PATCH_HALF; py <= PATCH_HALF; py += 2) {
            int pRow = (cy + py) * GRID_W;
            int cRow = (cy + py + dy) * GRID_W;
            for (int px = -PATCH_HALF; px <= PATCH_HALF; px += 2) {
                int pv = prev[pRow + cx + px] & 0xFF;
                int cv = cur[cRow + cx + px + dx] & 0xFF;
                sad += Math.abs(pv - cv);
            }
        }
        return sad;
    }

    private float median(float[] values, int n) {
        System.arraycopy(values, 0, sortedTmp, 0, n);
        Arrays.sort(sortedTmp, 0, n);
        return sortedTmp[n / 2];
    }

    private static float clamp(float v, float min, float max) {
        return v < min ? min : (v > max ? max : v);
    }
}
