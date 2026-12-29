package com.pocketvr.app.model;

/**
 * Hand-tracked VR controller state mapped to OpenVR controller inputs.
 */
public final class ControllerState {
    public static final int GESTURE_NONE = 0;
    public static final int GESTURE_OPEN = 1;
    public static final int GESTURE_PINCH_INDEX = 2;
    public static final int GESTURE_PINCH_MIDDLE = 3;
    public static final int GESTURE_FIST = 4;
    public static final int GESTURE_POINT = 5;
    public static final int GESTURE_PALM_MENU = 6;

    public static final int BTN_TRIGGER_CLICK = 1;
    public static final int BTN_GRIP_CLICK = 1 << 1;
    public static final int BTN_PRIMARY = 1 << 2;      // A / X
    public static final int BTN_SECONDARY = 1 << 3;    // B / Y
    public static final int BTN_MENU = 1 << 4;
    public static final int BTN_THUMB_CLICK = 1 << 5;
    public static final int BTN_TRIGGER_TOUCH = 1 << 6;
    public static final int BTN_GRIP_TOUCH = 1 << 7;

    public boolean tracked;
    public int gesture = GESTURE_NONE;
    public int buttons;
    public float px, py, pz;
    public float qx, qy, qz, qw = 1f;
    public float trigger;
    public float grip;
    public float thumbX;
    public float thumbY;
    public final float[] fingerCurls = new float[5]; // thumb, index, middle, ring, pinky

    public void reset() {
        tracked = false;
        gesture = GESTURE_NONE;
        buttons = 0;
        trigger = 0f;
        grip = 0f;
        thumbX = 0f;
        thumbY = 0f;
        for (int i = 0; i < 5; i++) fingerCurls[i] = 0f;
    }

    public void copyFrom(ControllerState other) {
        this.tracked = other.tracked;
        this.gesture = other.gesture;
        this.buttons = other.buttons;
        this.px = other.px;
        this.py = other.py;
        this.pz = other.pz;
        this.qx = other.qx;
        this.qy = other.qy;
        this.qz = other.qz;
        this.qw = other.qw;
        this.trigger = other.trigger;
        this.grip = other.grip;
        this.thumbX = other.thumbX;
        this.thumbY = other.thumbY;
        System.arraycopy(other.fingerCurls, 0, this.fingerCurls, 0, 5);
    }

    public static String gestureLabel(int g) {
        switch (g) {
            case GESTURE_OPEN: return "OPEN";
            case GESTURE_PINCH_INDEX: return "PINCH (TRIG)";
            case GESTURE_PINCH_MIDDLE: return "PINCH (GRIP)";
            case GESTURE_FIST: return "FIST (GRAB)";
            case GESTURE_POINT: return "POINT";
            case GESTURE_PALM_MENU: return "MENU";
            default: return "IDLE";
        }
    }
}
