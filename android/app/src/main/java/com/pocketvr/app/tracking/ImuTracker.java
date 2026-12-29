package com.pocketvr.app.tracking;

import android.content.Context;
import android.hardware.Sensor;
import android.hardware.SensorEvent;
import android.hardware.SensorEventListener;
import android.hardware.SensorManager;
import android.view.Display;
import android.view.Surface;
import android.view.WindowManager;

/**
 * High-rate IMU head orientation tracker converting Android sensor space into OpenVR right-handed
 * space (+X right, +Y up, -Z forward) with instant yaw recentering and gyro angular velocity.
 */
public final class ImuTracker implements SensorEventListener {
    private final SensorManager sensorManager;
    private final WindowManager windowManager;
    private final Sensor rotSensor;
    private final Sensor gyroSensor;

    private final float[] rotMatrix = new float[9];
    private final float[] remappedMatrix = new float[9];
    private final float[] openVrMatrix = new float[9];
    private final float[] rawQuat = new float[4]; // x, y, z, w

    private float yawOffsetRad = 0f;
    private boolean hasFirstReading = false;
    private boolean running = false;

    private final Object lock = new Object();
    private float qx, qy, qz, qw = 1f;
    private float wx, wy, wz;
    private long lastTimestampNs;

    public ImuTracker(Context context) {
        this.sensorManager = (SensorManager) context.getSystemService(Context.SENSOR_SERVICE);
        this.windowManager = (WindowManager) context.getSystemService(Context.WINDOW_SERVICE);
        Sensor gameRot = sensorManager.getDefaultSensor(Sensor.TYPE_GAME_ROTATION_VECTOR);
        this.rotSensor = gameRot != null
                ? gameRot
                : sensorManager.getDefaultSensor(Sensor.TYPE_ROTATION_VECTOR);
        this.gyroSensor = sensorManager.getDefaultSensor(Sensor.TYPE_GYROSCOPE);
    }

    public void start() {
        if (running) return;
        running = true;
        hasFirstReading = false;
        if (rotSensor != null) {
            sensorManager.registerListener(this, rotSensor, SensorManager.SENSOR_DELAY_FASTEST);
        }
        if (gyroSensor != null) {
            sensorManager.registerListener(this, gyroSensor, SensorManager.SENSOR_DELAY_FASTEST);
        }
    }

    public void stop() {
        if (!running) return;
        running = false;
        sensorManager.unregisterListener(this);
    }

    public void recenter() {
        synchronized (lock) {
            // Compute current yaw before recentering and add to offset
            float curYaw = (float) Math.atan2(
                    2.0 * (qw * qy + qz * qx),
                    1.0 - 2.0 * (qx * qx + qy * qy));
            yawOffsetRad += curYaw;
        }
    }

    public void getOrientation(float[] outQuat, float[] outAngVel) {
        synchronized (lock) {
            outQuat[0] = qx;
            outQuat[1] = qy;
            outQuat[2] = qz;
            outQuat[3] = qw;
            if (outAngVel != null) {
                outAngVel[0] = wx;
                outAngVel[1] = wy;
                outAngVel[2] = wz;
            }
        }
    }

    public long getLastTimestampNs() {
        synchronized (lock) {
            return lastTimestampNs;
        }
    }

    @Override
    public void onSensorChanged(SensorEvent event) {
        int type = event.sensor.getType();
        if (type == Sensor.TYPE_GYROSCOPE) {
            int rotation = getDisplayRotation();
            float gx = event.values[0];
            float gy = event.values[1];
            float gz = event.values[2];
            synchronized (lock) {
                if (rotation == Surface.ROTATION_90) {
                    wx = gy;
                    wy = -gx;
                    wz = gz;
                } else if (rotation == Surface.ROTATION_270) {
                    wx = -gy;
                    wy = gx;
                    wz = gz;
                } else {
                    wx = gx;
                    wy = gy;
                    wz = gz;
                }
            }
            return;
        }

        if (type == Sensor.TYPE_GAME_ROTATION_VECTOR || type == Sensor.TYPE_ROTATION_VECTOR) {
            SensorManager.getRotationMatrixFromVector(rotMatrix, event.values);
            int rotation = getDisplayRotation();

            // Remap device coordinates so headset viewer axes match portrait-neutral screen axes
            if (rotation == Surface.ROTATION_90) {
                SensorManager.remapCoordinateSystem(
                        rotMatrix, SensorManager.AXIS_Y, SensorManager.AXIS_MINUS_X, remappedMatrix);
            } else if (rotation == Surface.ROTATION_270) {
                SensorManager.remapCoordinateSystem(
                        rotMatrix, SensorManager.AXIS_MINUS_Y, SensorManager.AXIS_X, remappedMatrix);
            } else {
                System.arraycopy(rotMatrix, 0, remappedMatrix, 0, 9);
            }

            // Convert Android world (X=right/East, Y=forward/North, Z=up)
            // to OpenVR world (X=right, Y=up, Z=back) with rear camera pointing forward (-Z).
            // R_vr = C * R_remapped where C swaps Y <-> Z with sign flip on new Z.
            // Row 0 = Row 0; Row 1 = Row 2; Row 2 = -Row 1
            openVrMatrix[0] = remappedMatrix[0];
            openVrMatrix[1] = remappedMatrix[1];
            openVrMatrix[2] = remappedMatrix[2];
            openVrMatrix[3] = remappedMatrix[6];
            openVrMatrix[4] = remappedMatrix[7];
            openVrMatrix[5] = remappedMatrix[8];
            openVrMatrix[6] = -remappedMatrix[3];
            openVrMatrix[7] = -remappedMatrix[4];
            openVrMatrix[8] = -remappedMatrix[5];

            matrixToQuaternion(openVrMatrix, rawQuat);

            if (!hasFirstReading) {
                hasFirstReading = true;
                float initYaw = (float) Math.atan2(
                        2.0 * (rawQuat[3] * rawQuat[1] + rawQuat[2] * rawQuat[0]),
                        1.0 - 2.0 * (rawQuat[0] * rawQuat[0] + rawQuat[1] * rawQuat[1]));
                yawOffsetRad = initYaw;
            }

            // Apply yaw recenter rotation around OpenVR +Y axis: q_corr = q_yaw(-offset) * q_raw
            float half = -yawOffsetRad * 0.5f;
            float cy = (float) Math.cos(half);
            float sy = (float) Math.sin(half);

            float rx = rawQuat[0], ry = rawQuat[1], rz = rawQuat[2], rw = rawQuat[3];
            float fx = cy * rx + sy * rz;
            float fy = cy * ry + sy * rw;
            float fz = cy * rz - sy * rx;
            float fw = cy * rw - sy * ry;

            // Normalize
            float norm = (float) Math.sqrt(fx * fx + fy * fy + fz * fz + fw * fw);
            if (norm > 1e-6f) {
                fx /= norm; fy /= norm; fz /= norm; fw /= norm;
            }

            synchronized (lock) {
                qx = fx; qy = fy; qz = fz; qw = fw;
                lastTimestampNs = event.timestamp;
            }
        }
    }

    @Override
    public void onAccuracyChanged(Sensor sensor, int accuracy) {
        // No-op
    }

    private int getDisplayRotation() {
        try {
            Display d = windowManager.getDefaultDisplay();
            return d != null ? d.getRotation() : Surface.ROTATION_90;
        } catch (Throwable t) {
            return Surface.ROTATION_90;
        }
    }

    private static void matrixToQuaternion(float[] m, float[] q) {
        float trace = m[0] + m[4] + m[8];
        if (trace > 0f) {
            float s = (float) Math.sqrt(trace + 1.0f) * 2f;
            q[3] = 0.25f * s;
            q[0] = (m[7] - m[5]) / s;
            q[1] = (m[2] - m[6]) / s;
            q[2] = (m[3] - m[1]) / s;
        } else if (m[0] > m[4] && m[0] > m[8]) {
            float s = (float) Math.sqrt(1.0f + m[0] - m[4] - m[8]) * 2f;
            q[3] = (m[7] - m[5]) / s;
            q[0] = 0.25f * s;
            q[1] = (m[1] + m[3]) / s;
            q[2] = (m[2] + m[6]) / s;
        } else if (m[4] > m[8]) {
            float s = (float) Math.sqrt(1.0f + m[4] - m[0] - m[8]) * 2f;
            q[3] = (m[2] - m[6]) / s;
            q[0] = (m[1] + m[3]) / s;
            q[1] = 0.25f * s;
            q[2] = (m[5] + m[7]) / s;
        } else {
            float s = (float) Math.sqrt(1.0f + m[8] - m[0] - m[4]) * 2f;
            q[3] = (m[3] - m[1]) / s;
            q[0] = (m[2] + m[6]) / s;
            q[1] = (m[5] + m[7]) / s;
            q[2] = 0.25f * s;
        }
    }
}
