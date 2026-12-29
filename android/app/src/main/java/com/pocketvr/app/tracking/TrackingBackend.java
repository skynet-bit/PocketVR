package com.pocketvr.app.tracking;

import com.pocketvr.app.model.TrackingSnapshot;

/**
 * Pluggable interface for 6DoF head + hand tracking backends.
 *
 * Default implementation: {@link TrackingEngine} (pure Android SDK: Camera2 optical-flow VIO +
 * YCbCr contour/fingertip hand tracker + IMU sensor fusion).
 *
 * Optional online upgrade: implement this interface using ARCore (6DoF VIO via
 * {@code frame.acquireCameraImage()}) and MediaPipe Hand Landmarker (21-joint 3D landmarks).
 */
public interface TrackingBackend {
    void start();
    void stop();
    void recenter();
    void getSnapshot(TrackingSnapshot out);
}
