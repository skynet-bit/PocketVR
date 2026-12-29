package com.pocketvr.app.model;

/**
 * 2D normalized rear-camera detection metadata used for live tracking preview and VR HUD overlay.
 */
public final class HandDetection {
    public boolean active;
    public boolean isRight;
    public float cx, cy;                 // Normalized 0..1 centroid in landscape camera view
    public float minX, minY, maxX, maxY; // Normalized bounding box
    public float areaRatio;
    public float compactness;            // 0..1 solidity proxy
    public float wristAngleRad;
    public float estimatedDepthM;
    public int gesture;
    public float trigger;
    public float grip;
    public int tipCount;
    public final float[] tipX = new float[5];
    public final float[] tipY = new float[5];

    public void clear() {
        active = false;
        tipCount = 0;
        areaRatio = 0f;
        compactness = 0f;
        trigger = 0f;
        grip = 0f;
        gesture = ControllerState.GESTURE_NONE;
    }

    public void copyFrom(HandDetection o) {
        active = o.active;
        isRight = o.isRight;
        cx = o.cx;
        cy = o.cy;
        minX = o.minX;
        minY = o.minY;
        maxX = o.maxX;
        maxY = o.maxY;
        areaRatio = o.areaRatio;
        compactness = o.compactness;
        wristAngleRad = o.wristAngleRad;
        estimatedDepthM = o.estimatedDepthM;
        gesture = o.gesture;
        trigger = o.trigger;
        grip = o.grip;
        tipCount = o.tipCount;
        System.arraycopy(o.tipX, 0, tipX, 0, 5);
        System.arraycopy(o.tipY, 0, tipY, 0, 5);
    }
}
