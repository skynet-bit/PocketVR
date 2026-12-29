package com.pocketvr.app.tracking;

import android.annotation.SuppressLint;
import android.content.Context;
import android.graphics.ImageFormat;
import android.hardware.camera2.CameraAccessException;
import android.hardware.camera2.CameraCaptureSession;
import android.hardware.camera2.CameraCharacteristics;
import android.hardware.camera2.CameraDevice;
import android.hardware.camera2.CameraManager;
import android.hardware.camera2.CaptureRequest;
import android.media.Image;
import android.media.ImageReader;
import android.os.Handler;
import android.os.HandlerThread;
import android.util.Log;
import android.util.Range;
import android.view.Surface;

import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * Low-latency Camera2 manager for the rear (back-facing) camera.
 * Delivers downsampled 160x120 Y/Cb/Cr arrays for VIO + hand tracking and optionally drives
 * an extra preview/passthrough Surface simultaneously.
 */
public final class RearCameraPipeline {
    private static final String TAG = "RearCameraPipeline";
    public static final int OUT_W = VisualOdometryTracker.GRID_W;
    public static final int OUT_H = VisualOdometryTracker.GRID_H;

    public interface FrameListener {
        void onFrame(byte[] y, byte[] cb, byte[] cr, long timestampNs, float procMs);
    }

    private final Context context;
    private final FrameListener listener;
    private Surface previewSurface;

    private HandlerThread thread;
    private Handler handler;
    private CameraDevice cameraDevice;
    private CameraCaptureSession captureSession;
    private ImageReader imageReader;
    private volatile boolean running = false;

    private final byte[] yBuf = new byte[OUT_W * OUT_H];
    private final byte[] cbBuf = new byte[OUT_W * OUT_H];
    private final byte[] crBuf = new byte[OUT_W * OUT_H];

    public RearCameraPipeline(Context context, FrameListener listener) {
        this.context = context.getApplicationContext();
        this.listener = listener;
    }

    public void setPreviewSurface(Surface surface) {
        this.previewSurface = surface;
    }

    @SuppressLint("MissingPermission")
    public void start() {
        if (running) return;
        running = true;

        thread = new HandlerThread("PocketVR-Cam");
        thread.start();
        handler = new Handler(thread.getLooper());

        CameraManager manager = (CameraManager) context.getSystemService(Context.CAMERA_SERVICE);
        if (manager == null) return;

        try {
            String backCameraId = findRearCamera(manager);
            if (backCameraId == null) {
                Log.e(TAG, "No rear camera found");
                running = false;
                return;
            }

            // Use 640x480 YUV for high FPS + clean wide aspect ratio + fast downsampling
            imageReader = ImageReader.newInstance(640, 480, ImageFormat.YUV_420_888, 3);
            imageReader.setOnImageAvailableListener(this::onImageAvailable, handler);

            manager.openCamera(backCameraId, new CameraDevice.StateCallback() {
                @Override
                public void onOpened(CameraDevice camera) {
                    if (!running) {
                        camera.close();
                        return;
                    }
                    cameraDevice = camera;
                    createCaptureSession();
                }

                @Override
                public void onDisconnected(CameraDevice camera) {
                    camera.close();
                    cameraDevice = null;
                }

                @Override
                public void onError(CameraDevice camera, int error) {
                    Log.e(TAG, "Camera error: " + error);
                    camera.close();
                    cameraDevice = null;
                }
            }, handler);
        } catch (CameraAccessException | SecurityException e) {
            Log.e(TAG, "Failed to open rear camera", e);
            running = false;
        }
    }

    public void stop() {
        running = false;
        try {
            if (captureSession != null) {
                captureSession.close();
                captureSession = null;
            }
            if (cameraDevice != null) {
                cameraDevice.close();
                cameraDevice = null;
            }
            if (imageReader != null) {
                imageReader.close();
                imageReader = null;
            }
            if (thread != null) {
                thread.quitSafely();
                thread.join(300);
                thread = null;
                handler = null;
            }
        } catch (Throwable t) {
            Log.w(TAG, "Error stopping camera", t);
        }
    }

    private void createCaptureSession() {
        if (cameraDevice == null || imageReader == null) return;
        try {
            List<Surface> targets = new ArrayList<>();
            targets.add(imageReader.getSurface());
            if (previewSurface != null && previewSurface.isValid()) {
                targets.add(previewSurface);
            }

            final CaptureRequest.Builder req = cameraDevice.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW);
            req.addTarget(imageReader.getSurface());
            if (previewSurface != null && previewSurface.isValid()) {
                req.addTarget(previewSurface);
            }
            req.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_VIDEO);
            req.set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_ON);
            req.set(CaptureRequest.CONTROL_AWB_MODE, CaptureRequest.CONTROL_AWB_MODE_AUTO);
            req.set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, new Range<>(30, 30));

            cameraDevice.createCaptureSession(targets, new CameraCaptureSession.StateCallback() {
                @Override
                public void onConfigured(CameraCaptureSession session) {
                    if (!running || cameraDevice == null) return;
                    captureSession = session;
                    try {
                        session.setRepeatingRequest(req.build(), null, handler);
                    } catch (CameraAccessException e) {
                        Log.e(TAG, "Repeating request failed", e);
                    }
                }

                @Override
                public void onConfigureFailed(CameraCaptureSession session) {
                    Log.e(TAG, "Camera capture session configure failed");
                }
            }, handler);
        } catch (CameraAccessException e) {
            Log.e(TAG, "Failed to create capture session", e);
        }
    }

    private void onImageAvailable(ImageReader reader) {
        long t0 = System.nanoTime();
        Image image = null;
        try {
            image = reader.acquireLatestImage();
            if (image == null || !running) return;

            downsampleYuv420(image, yBuf, cbBuf, crBuf);
            float procMs = (System.nanoTime() - t0) * 1e-6f;
            listener.onFrame(yBuf, cbBuf, crBuf, image.getTimestamp(), procMs);
        } catch (Throwable t) {
            Log.w(TAG, "Frame processing error", t);
        } finally {
            if (image != null) image.close();
        }
    }

    private static void downsampleYuv420(Image image, byte[] dstY, byte[] dstCb, byte[] dstCr) {
        int srcW = image.getWidth();
        int srcH = image.getHeight();
        Image.Plane[] planes = image.getPlanes();

        ByteBuffer yPlane = planes[0].getBuffer();
        int yRowStride = planes[0].getRowStride();
        int yPixStride = planes[0].getPixelStride();

        ByteBuffer uPlane = planes[1].getBuffer();
        int uRowStride = planes[1].getRowStride();
        int uPixStride = planes[1].getPixelStride();

        ByteBuffer vPlane = planes[2].getBuffer();
        int vRowStride = planes[2].getRowStride();
        int vPixStride = planes[2].getPixelStride();

        int yCap = yPlane.capacity();
        int uCap = uPlane.capacity();
        int vCap = vPlane.capacity();

        for (int dy = 0; dy < OUT_H; dy++) {
            int sy = (dy * srcH) / OUT_H;
            int yRow = sy * yRowStride;
            int uvRow = (sy >> 1) * uRowStride;
            int vRow = (sy >> 1) * vRowStride;
            int outRow = dy * OUT_W;

            for (int dx = 0; dx < OUT_W; dx++) {
                int sx = (dx * srcW) / OUT_W;
                int yIdx = yRow + sx * yPixStride;
                int uIdx = uvRow + (sx >> 1) * uPixStride;
                int vIdx = vRow + (sx >> 1) * vPixStride;

                dstY[outRow + dx] = yIdx < yCap ? yPlane.get(yIdx) : 0;
                dstCb[outRow + dx] = uIdx < uCap ? uPlane.get(uIdx) : (byte) 128;
                dstCr[outRow + dx] = vIdx < vCap ? vPlane.get(vIdx) : (byte) 128;
            }
        }
    }

    private static String findRearCamera(CameraManager manager) throws CameraAccessException {
        for (String id : manager.getCameraIdList()) {
            CameraCharacteristics ch = manager.getCameraCharacteristics(id);
            Integer facing = ch.get(CameraCharacteristics.LENS_FACING);
            if (facing != null && facing == CameraCharacteristics.LENS_FACING_BACK) {
                return id;
            }
        }
        String[] list = manager.getCameraIdList();
        return list.length > 0 ? list[0] : null;
    }

    public boolean isRunning() {
        return running;
    }

    @Override
    public String toString() {
        return "RearCameraPipeline{" + Arrays.toString(new int[]{OUT_W, OUT_H}) + "}";
    }
}
