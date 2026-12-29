package com.pocketvr.app.model;

/**
 * 2D normalized rear-camera detection metadata used for live tracking preview,
 * VR HUD overlay, and articulated 3D virtual hand driving.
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
    public float handScale = 1.0f;       // Relative size scale matching real hand size
    public int gesture;
    public float trigger;
    public float grip;
    public int tipCount;
    public final float[] tipX = new float[5];
    public final float[] tipY = new float[5];
    public final float[] fingerCurls = new float[5]; // thumb..pinky (0=open, 1=curled)

    public void clear() {
        active = false;
        tipCount = 0;
        areaRatio = 0f;
        compactness = 0f;
        trigger = 0f;
        grip = 0f;
        handScale = 1.0f;
        gesture = ControllerState.GESTURE_NONE;
        for (int i = 0; i < 5; i++) fingerCurls[i] = 0f;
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
        handScale = o.handScale;
        gesture = o.gesture;
        trigger = o.trigger;
        grip = o.grip;
        tipCount = o.tipCount;
        System.arraycopy(o.tipX, 0, tipX, 0, 5);
        System.arraycopy(o.tipY, 0, tipY, 0, 5);
        System.arraycopy(o.fingerCurls, 0, fingerCurls, 0, 5);
    }
}
