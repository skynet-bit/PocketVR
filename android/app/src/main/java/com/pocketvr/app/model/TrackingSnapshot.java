package com.pocketvr.app.model;

/**
 * Combined snapshot passed between tracking, networking, and rendering threads.
 */
public final class TrackingSnapshot {
    public final HeadPose head = new HeadPose();
    public final ControllerState left = new ControllerState();
    public final ControllerState right = new ControllerState();
    public final HandDetection leftDet = new HandDetection();
    public final HandDetection rightDet = new HandDetection();

    public boolean cameraActive;
    public boolean cameraHasFrame;
    public int cameraFrameCount;
    public int skinPixelCount;
    public String cameraStatus = "Starting...";
    public int trackingMode;
    public float cameraFrameMs;
    public int vioFeatureCount;
    public float vioFlowX, vioFlowY;
    public float batteryPct = 100f;
    public boolean recenterPulse;

    // Optional debug vectors from VisualOdometryTracker (up to 40 cells: x0,y0,x1,y1)
    public int flowVectorCount;
    public final float[] flowVectors = new float[40 * 4];

    public void copyFrom(TrackingSnapshot o) {
        head.copyFrom(o.head);
        left.copyFrom(o.left);
        right.copyFrom(o.right);
        leftDet.copyFrom(o.leftDet);
        rightDet.copyFrom(o.rightDet);
        cameraActive = o.cameraActive;
        cameraHasFrame = o.cameraHasFrame;
        cameraFrameCount = o.cameraFrameCount;
        skinPixelCount = o.skinPixelCount;
        cameraStatus = o.cameraStatus;
        trackingMode = o.trackingMode;
        cameraFrameMs = o.cameraFrameMs;
        vioFeatureCount = o.vioFeatureCount;
        vioFlowX = o.vioFlowX;
        vioFlowY = o.vioFlowY;
        batteryPct = o.batteryPct;
        recenterPulse = o.recenterPulse;
        flowVectorCount = o.flowVectorCount;
        if (flowVectorCount > 0) {
            System.arraycopy(o.flowVectors, 0, flowVectors, 0, flowVectorCount * 4);
        }
    }
}
