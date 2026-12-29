package com.pocketvr.app.tracking;

import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.graphics.SurfaceTexture;
import android.os.BatteryManager;
import android.view.Surface;

import com.pocketvr.app.model.TrackingSnapshot;
import com.pocketvr.app.model.VrConfig;

import java.nio.ByteBuffer;

/**
 * Orchestrates IMU head orientation, rear-camera optical-flow 6DoF head position,
 * rear-camera hand tracking, and MR passthrough camera state into a unified TrackingSnapshot.
 */
public final class TrackingEngine implements TrackingBackend {
    private final Context context;
    private final VrConfig config;
    private final ImuTracker imuTracker;
    private final VisualOdometryTracker vioTracker;
    private final HandControllerTracker handTracker;
    private final RearCameraPipeline cameraPipeline;

    private final Object lock = new Object();
    private final TrackingSnapshot state = new TrackingSnapshot();
    private final float[] tmpQuat = new float[4];
    private final float[] tmpAngVel = new float[3];
    private final float[] tmpPos = new float[3];
    private final float[] tmpVel = new float[3];
    private long lastBatteryReadMs = 0L;
    private volatile boolean pendingRecenter = false;

    public TrackingEngine(Context context, VrConfig config) {
        this.context = context.getApplicationContext();
        this.config = config;
        this.imuTracker = new ImuTracker(this.context);
        this.vioTracker = new VisualOdometryTracker();
        this.handTracker = new HandControllerTracker();
        this.vioTracker.reset(config.eyeHeightMeters);
        this.cameraPipeline = new RearCameraPipeline(this.context, this::onCameraFrame);
    }

    public void setPreviewSurface(Surface surface) {
        cameraPipeline.setPreviewSurface(surface);
    }

    public void setPreviewSurfaceTexture(SurfaceTexture st) {
        cameraPipeline.setPreviewSurfaceTexture(st);
    }

    public boolean copyRgbaCameraFrameIfDirty(ByteBuffer dst) {
        return cameraPipeline.copyRgbaIfDirty(dst);
    }

    public boolean isUsingPreviewSurface() {
        return cameraPipeline.isUsingPreviewSurface();
    }

    public boolean hasCameraFrame() {
        return cameraPipeline.hasFrame();
    }

    public void startImuOnly() {
        imuTracker.start();
    }

    @Override
    public void start() {
        imuTracker.start();
        // Always open rear camera if tracking uses it OR if Mixed Reality passthrough is enabled!
        if (config.trackingMode != VrConfig.MODE_IMU_ONLY || config.passthroughEnabled) {
            cameraPipeline.start();
        }
    }

    public void ensureCameraRunningForMr() {
        if (!cameraPipeline.isRunning()) {
            cameraPipeline.start();
        }
    }

    @Override
    public void stop() {
        cameraPipeline.stop();
        imuTracker.stop();
    }

    @Override
    public void recenter() {
        imuTracker.recenter();
        vioTracker.reset(config.eyeHeightMeters);
        pendingRecenter = true;
    }

    public void updateHeadPoseImmediate(float[] outQuat) {
        imuTracker.getOrientation(outQuat, null);
    }

    @Override
    public void getSnapshot(TrackingSnapshot out) {
        imuTracker.getOrientation(tmpQuat, tmpAngVel);
        long nowBattery = System.currentTimeMillis();
        if (nowBattery - lastBatteryReadMs > 10_000L) {
            lastBatteryReadMs = nowBattery;
            state.batteryPct = readBatteryPct();
        }

        synchronized (lock) {
            state.head.qx = tmpQuat[0];
            state.head.qy = tmpQuat[1];
            state.head.qz = tmpQuat[2];
            state.head.qw = tmpQuat[3];
            state.head.wx = tmpAngVel[0];
            state.head.wy = tmpAngVel[1];
            state.head.wz = tmpAngVel[2];
            state.head.timestampNs = System.nanoTime();
            state.cameraActive = cameraPipeline.isRunning();
            state.cameraHasFrame = cameraPipeline.hasFrame();
            state.cameraFrameCount = cameraPipeline.getFrameCount();
            state.cameraStatus = cameraPipeline.getStatusText();
            state.skinPixelCount = handTracker.lastSkinPixelCount;
            state.trackingMode = config.trackingMode;
            state.recenterPulse = pendingRecenter;
            pendingRecenter = false;
            out.copyFrom(state);
        }
    }

    private void onCameraFrame(byte[] y, byte[] cb, byte[] cr, long timestampNs, float decodeMs) {
        long t0 = System.nanoTime();
        imuTracker.getOrientation(tmpQuat, tmpAngVel);

        synchronized (lock) {
            state.head.qx = tmpQuat[0];
            state.head.qy = tmpQuat[1];
            state.head.qz = tmpQuat[2];
            state.head.qw = tmpQuat[3];
            state.head.wx = tmpAngVel[0];
            state.head.wy = tmpAngVel[1];
            state.head.wz = tmpAngVel[2];

            // 1. Track Left & Right hands first so hand skin mask excludes moving hands from VIO
            if (config.trackingMode != VrConfig.MODE_IMU_ONLY) {
                handTracker.processFrame(
                        y, cb, cr,
                        state.head,
                        config.handSensitivity,
                        config.skinThreshold,
                        config.mirrorHands,
                        state.left,
                        state.right,
                        state.leftDet,
                        state.rightDet);
            } else {
                state.left.reset();
                state.right.reset();
                state.leftDet.clear();
                state.rightDet.clear();
            }

            // 2. Run Visual-Inertial Odometry for 6DoF head translation
            if (config.trackingMode == VrConfig.MODE_VIO_AND_HANDS) {
                vioTracker.setBaseEyeHeight(config.eyeHeightMeters);
                vioTracker.processFrame(
                        y,
                        handTracker.skinMask,
                        timestampNs,
                        tmpQuat,
                        tmpAngVel,
                        config.vioSensitivity);
                vioTracker.getPositionAndVelocity(tmpPos, tmpVel);
                state.head.px = tmpPos[0];
                state.head.py = tmpPos[1];
                state.head.pz = tmpPos[2];
                state.head.vx = tmpVel[0];
                state.head.vy = tmpVel[1];
                state.head.vz = tmpVel[2];
                state.vioFeatureCount = vioTracker.lastFeatureCount;
                state.vioFlowX = vioTracker.lastFlowX;
                state.vioFlowY = vioTracker.lastFlowY;
                state.flowVectorCount = vioTracker.debugVectorCount;
                if (state.flowVectorCount > 0) {
                    System.arraycopy(vioTracker.debugVectors, 0, state.flowVectors, 0, state.flowVectorCount * 4);
                }
            } else {
                state.head.px = 0f;
                state.head.py = config.eyeHeightMeters;
                state.head.pz = 0f;
                state.head.vx = 0f;
                state.head.vy = 0f;
                state.head.vz = 0f;
                state.vioFeatureCount = 0;
                state.flowVectorCount = 0;
            }

            state.cameraFrameMs = decodeMs + (System.nanoTime() - t0) * 1e-6f;
        }
    }

    private float readBatteryPct() {
        try {
            Intent i = context.registerReceiver(null, new IntentFilter(Intent.ACTION_BATTERY_CHANGED));
            if (i == null) return 100f;
            int level = i.getIntExtra(BatteryManager.EXTRA_LEVEL, -1);
            int scale = i.getIntExtra(BatteryManager.EXTRA_SCALE, -1);
            if (level >= 0 && scale > 0) return (level * 100f) / scale;
        } catch (Throwable ignored) {
        }
        return 100f;
    }
}
