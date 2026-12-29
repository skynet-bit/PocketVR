package com.pocketvr.app.tracking;

import android.annotation.SuppressLint;
import android.content.Context;
import android.graphics.ImageFormat;
import android.graphics.SurfaceTexture;
import android.hardware.camera2.CameraAccessException;
import android.hardware.camera2.CameraCaptureSession;
import android.hardware.camera2.CameraCharacteristics;
import android.hardware.camera2.CameraDevice;
import android.hardware.camera2.CameraManager;
import android.hardware.camera2.CaptureRequest;
import android.hardware.camera2.params.StreamConfigurationMap;
import android.media.Image;
import android.media.ImageReader;
import android.os.Handler;
import android.os.HandlerThread;
import android.util.Log;
import android.util.Range;
import android.util.Size;
import android.view.Display;
import android.view.Surface;
import android.view.WindowManager;

import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.List;

/**
 * Hardened low-latency Camera2 manager for the rear (back-facing) camera.
 *
 * Fixes real-device MR passthrough issues:
 * 1. Queries supported stream sizes & AE FPS ranges instead of hardcoding 640x480 @ 30..30.
 * 2. Matches SurfaceTexture buffer size to the chosen Camera2 output size.
 * 3. Automatically retries with ImageReader-only session if a device HAL rejects dual targets,
 *    while ALWAYS keeping an RGBA 160x120 CPU fallback texture populated for guaranteed MR video.
 * 4. Applies exact sensor-to-display orientation rotation so tracking & MR are always upright.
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
    private final WindowManager windowManager;

    private Surface previewSurface;
    private SurfaceTexture previewSurfaceTexture;

    private HandlerThread thread;
    private Handler handler;
    private CameraDevice cameraDevice;
    private CameraCaptureSession captureSession;
    private ImageReader imageReader;
    private volatile boolean running = false;
    private volatile boolean usingPreviewSurface = false;
    private volatile boolean retriedWithoutPreview = false;
    private volatile int sensorOrientation = 90;
    private volatile int chosenW = 640;
    private volatile int chosenH = 480;
    private volatile int frameCount = 0;
    private volatile String statusText = "Idle";

    private final byte[] yBuf = new byte[OUT_W * OUT_H];
    private final byte[] cbBuf = new byte[OUT_W * OUT_H];
    private final byte[] crBuf = new byte[OUT_W * OUT_H];

    // Live RGBA8888 fallback frame (160x120x4) uploaded directly to GL_TEXTURE_2D when needed
    private final Object rgbaLock = new Object();
    private final ByteBuffer rgbaBuf = ByteBuffer.allocateDirect(OUT_W * OUT_H * 4);
    private volatile boolean rgbaDirty = false;
    private volatile boolean hasAnyFrame = false;
    private Range<Integer> bestFpsRange = null;

    public RearCameraPipeline(Context context, FrameListener listener) {
        this.context = context.getApplicationContext();
        this.listener = listener;
        this.windowManager = (WindowManager) this.context.getSystemService(Context.WINDOW_SERVICE);
    }

    public void setPreviewSurface(Surface surface) {
        this.previewSurface = surface;
    }

    public void setPreviewSurfaceTexture(SurfaceTexture st) {
        this.previewSurfaceTexture = st;
    }

    public boolean isRunning() {
        return running;
    }

    public boolean hasFrame() {
        return hasAnyFrame;
    }

    public int getFrameCount() {
        return frameCount;
    }

    public boolean isUsingPreviewSurface() {
        return usingPreviewSurface;
    }

    public String getStatusText() {
        return statusText;
    }

    public int getRelativeRotationDeg() {
        int dispRot = getDisplayRotationDeg();
        return (sensorOrientation - dispRot + 360) % 360;
    }

    /** Copy the latest upright 160x120 RGBA8888 fallback frame if dirty. */
    public boolean copyRgbaIfDirty(ByteBuffer dst) {
        if (!rgbaDirty) return false;
        synchronized (rgbaLock) {
            if (!rgbaDirty) return false;
            rgbaBuf.position(0);
            dst.clear();
            dst.put(rgbaBuf);
            dst.flip();
            rgbaDirty = false;
            return true;
        }
    }

    @SuppressLint("MissingPermission")
    public void start() {
        if (running) return;
        running = true;
        retriedWithoutPreview = false;
        usingPreviewSurface = false;
        statusText = "Opening rear camera...";

        thread = new HandlerThread("PocketVR-Cam");
        thread.start();
        handler = new Handler(thread.getLooper());

        CameraManager manager = (CameraManager) context.getSystemService(Context.CAMERA_SERVICE);
        if (manager == null) {
            statusText = "No CameraManager";
            running = false;
            return;
        }

        try {
            String backCameraId = findRearCamera(manager);
            if (backCameraId == null) {
                Log.e(TAG, "No rear camera found");
                statusText = "No rear camera";
                running = false;
                return;
            }

            CameraCharacteristics chars = manager.getCameraCharacteristics(backCameraId);
            Integer so = chars.get(CameraCharacteristics.SENSOR_ORIENTATION);
            sensorOrientation = (so != null) ? so : 90;

            // Choose a guaranteed-supported YUV_420_888 size near 640x480
            Size chosen = chooseBestSize(chars);
            chosenW = chosen.getWidth();
            chosenH = chosen.getHeight();
            bestFpsRange = chooseBestFpsRange(chars);

            if (previewSurfaceTexture != null) {
                try {
                    previewSurfaceTexture.setDefaultBufferSize(chosenW, chosenH);
                } catch (Throwable ignored) {}
            }

            Log.i(TAG, "Opening cam " + backCameraId + " " + chosenW + "x" + chosenH
                    + " rot=" + sensorOrientation + " fps=" + bestFpsRange);

            imageReader = ImageReader.newInstance(chosenW, chosenH, ImageFormat.YUV_420_888, 3);
            imageReader.setOnImageAvailableListener(this::onImageAvailable, handler);

            manager.openCamera(backCameraId, new CameraDevice.StateCallback() {
                @Override
                public void onOpened(CameraDevice camera) {
                    if (!running) {
                        camera.close();
                        return;
                    }
                    cameraDevice = camera;
                    createCaptureSession(previewSurface != null && previewSurface.isValid());
                }

                @Override
                public void onDisconnected(CameraDevice camera) {
                    camera.close();
                    cameraDevice = null;
                    statusText = "Camera disconnected";
                }

                @Override
                public void onError(CameraDevice camera, int error) {
                    Log.e(TAG, "Camera error: " + error);
                    statusText = "Camera error " + error;
                    camera.close();
                    cameraDevice = null;
                }
            }, handler);
        } catch (CameraAccessException | SecurityException e) {
            Log.e(TAG, "Failed to open rear camera", e);
            statusText = "Cam open failed: " + e.getMessage();
            running = false;
        }
    }

    public void stop() {
        running = false;
        usingPreviewSurface = false;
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
                thread.join(350);
                thread = null;
                handler = null;
            }
        } catch (Throwable t) {
            Log.w(TAG, "Error stopping camera", t);
        }
    }

    private void createCaptureSession(final boolean includePreview) {
        if (cameraDevice == null || imageReader == null || !running) return;
        try {
            List<Surface> targets = new ArrayList<>();
            targets.add(imageReader.getSurface());
            final boolean usePreview = includePreview && previewSurface != null && previewSurface.isValid();
            if (usePreview) {
                targets.add(previewSurface);
            }

            final CaptureRequest.Builder req = cameraDevice.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW);
            req.addTarget(imageReader.getSurface());
            if (usePreview) {
                req.addTarget(previewSurface);
            }
            try {
                req.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_VIDEO);
            } catch (Throwable ignored) {}
            req.set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_ON);
            req.set(CaptureRequest.CONTROL_AWB_MODE, CaptureRequest.CONTROL_AWB_MODE_AUTO);
            if (bestFpsRange != null) {
                req.set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, bestFpsRange);
            }

            cameraDevice.createCaptureSession(targets, new CameraCaptureSession.StateCallback() {
                @Override
                public void onConfigured(CameraCaptureSession session) {
                    if (!running || cameraDevice == null) return;
                    captureSession = session;
                    usingPreviewSurface = usePreview;
                    statusText = chosenW + "x" + chosenH + (usePreview ? " GPU" : " CPU");
                    try {
                        session.setRepeatingRequest(req.build(), null, handler);
                    } catch (CameraAccessException e) {
                        Log.e(TAG, "Repeating request failed", e);
                        statusText = "Cam request failed";
                    }
                }

                @Override
                public void onConfigureFailed(CameraCaptureSession session) {
                    Log.w(TAG, "Camera session configure failed (includePreview=" + usePreview + ")");
                    if (usePreview && !retriedWithoutPreview) {
                        retriedWithoutPreview = true;
                        statusText = "Retrying MR CPU path...";
                        createCaptureSession(false);
                    } else {
                        statusText = "Cam session failed";
                    }
                }
            }, handler);
        } catch (Throwable e) {
            Log.e(TAG, "Failed to create capture session", e);
            if (includePreview && !retriedWithoutPreview) {
                retriedWithoutPreview = true;
                createCaptureSession(false);
            } else {
                statusText = "Cam session error";
            }
        }
    }

    private void onImageAvailable(ImageReader reader) {
        long t0 = System.nanoTime();
        Image image = null;
        try {
            image = reader.acquireLatestImage();
            if (image == null || !running) return;

            int relRot = getRelativeRotationDeg();
            downsampleYuv420Oriented(image, relRot, yBuf, cbBuf, crBuf);
            convertYuvToRgbaFallback(yBuf, cbBuf, crBuf);

            frameCount++;
            hasAnyFrame = true;
            float procMs = (System.nanoTime() - t0) * 1e-6f;
            listener.onFrame(yBuf, cbBuf, crBuf, image.getTimestamp(), procMs);
        } catch (Throwable t) {
            Log.w(TAG, "Frame processing error", t);
        } finally {
            if (image != null) image.close();
        }
    }

    /**
     * Downsamples YUV_420_888 to 160x120 and rotates upright to match current landscape display.
     */
    private static void downsampleYuv420Oriented(
            Image image, int relRotDeg, byte[] dstY, byte[] dstCb, byte[] dstCr) {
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
            float vNorm = (dy + 0.5f) / OUT_H;
            int outRow = dy * OUT_W;

            for (int dx = 0; dx < OUT_W; dx++) {
                float uNorm = (dx + 0.5f) / OUT_W;
                float su, sv;
                if (relRotDeg == 180) {
                    su = 1f - uNorm;
                    sv = 1f - vNorm;
                } else if (relRotDeg == 90) {
                    su = vNorm;
                    sv = 1f - uNorm;
                } else if (relRotDeg == 270) {
                    su = 1f - vNorm;
                    sv = uNorm;
                } else {
                    su = uNorm;
                    sv = vNorm;
                }

                int sx = Math.min(srcW - 1, Math.max(0, (int) (su * srcW)));
                int sy = Math.min(srcH - 1, Math.max(0, (int) (sv * srcH)));

                int yIdx = sy * yRowStride + sx * yPixStride;
                int uIdx = (sy >> 1) * uRowStride + (sx >> 1) * uPixStride;
                int vIdx = (sy >> 1) * vRowStride + (sx >> 1) * vPixStride;

                dstY[outRow + dx] = yIdx < yCap ? yPlane.get(yIdx) : 0;
                dstCb[outRow + dx] = uIdx < uCap ? uPlane.get(uIdx) : (byte) 128;
                dstCr[outRow + dx] = vIdx < vCap ? vPlane.get(vIdx) : (byte) 128;
            }
        }
    }

    private void convertYuvToRgbaFallback(byte[] yArr, byte[] cbArr, byte[] crArr) {
        synchronized (rgbaLock) {
            rgbaBuf.position(0);
            final int total = OUT_W * OUT_H;
            for (int i = 0; i < total; i++) {
                int y = yArr[i] & 0xFF;
                int u = (cbArr[i] & 0xFF) - 128;
                int v = (crArr[i] & 0xFF) - 128;

                int r = y + ((359 * v) >> 8);
                int g = y - ((88 * u + 183 * v) >> 8);
                int b = y + ((454 * u) >> 8);

                if (r < 0) r = 0; else if (r > 255) r = 255;
                if (g < 0) g = 0; else if (g > 255) g = 255;
                if (b < 0) b = 0; else if (b > 255) b = 255;

                rgbaBuf.put((byte) r);
                rgbaBuf.put((byte) g);
                rgbaBuf.put((byte) b);
                rgbaBuf.put((byte) 255);
            }
            rgbaDirty = true;
        }
    }

    private static Size chooseBestSize(CameraCharacteristics chars) {
        StreamConfigurationMap map = chars.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP);
        if (map == null) return new Size(640, 480);

        Size[] yuvSizes = map.getOutputSizes(ImageFormat.YUV_420_888);
        Size[] texSizes = map.getOutputSizes(SurfaceTexture.class);
        if (yuvSizes == null || yuvSizes.length == 0) return new Size(640, 480);

        Size best = yuvSizes[0];
        int bestScore = Integer.MAX_VALUE;
        for (Size s : yuvSizes) {
            int w = s.getWidth(), h = s.getHeight();
            if (w < 320 || h < 240 || w > 1280 || h > 960) continue;

            boolean inTex = false;
            if (texSizes != null) {
                for (Size ts : texSizes) {
                    if (ts.getWidth() == w && ts.getHeight() == h) {
                        inTex = true;
                        break;
                    }
                }
            }
            int score = Math.abs(w - 640) + Math.abs(h - 480) + (inTex ? 0 : 1000);
            if (score < bestScore) {
                bestScore = score;
                best = s;
            }
        }
        return best;
    }

    private static Range<Integer> chooseBestFpsRange(CameraCharacteristics chars) {
        Range<Integer>[] ranges = chars.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES);
        if (ranges == null || ranges.length == 0) return null;

        Range<Integer> best = ranges[0];
        int bestScore = Integer.MIN_VALUE;
        for (Range<Integer> r : ranges) {
            int lo = r.getLower();
            int hi = r.getUpper();
            int score = 0;
            if (hi == 30) score += 100;
            else if (hi >= 24 && hi <= 60) score += 60;
            if (lo >= 15 && lo <= 30) score += 30;
            if (lo == 30 && hi == 30) score += 20;
            // Avoid ultra-high locked ranges that dim indoor video
            if (lo >= 60) score -= 50;
            if (score > bestScore) {
                bestScore = score;
                best = r;
            }
        }
        return best;
    }

    private int getDisplayRotationDeg() {
        try {
            Display d = windowManager != null ? windowManager.getDefaultDisplay() : null;
            if (d == null) return 90;
            switch (d.getRotation()) {
                case Surface.ROTATION_0: return 0;
                case Surface.ROTATION_90: return 90;
                case Surface.ROTATION_180: return 180;
                case Surface.ROTATION_270: return 270;
                default: return 90;
            }
        } catch (Throwable t) {
            return 90;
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
}
