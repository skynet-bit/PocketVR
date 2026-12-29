package com.pocketvr.app;

import android.app.Activity;
import android.graphics.SurfaceTexture;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.view.Surface;
import android.view.TextureView;
import android.view.WindowManager;

import com.pocketvr.app.model.TrackingSnapshot;
import com.pocketvr.app.model.VrConfig;
import com.pocketvr.app.tracking.TrackingEngine;
import com.pocketvr.app.ui.TrackingOverlayView;

/**
 * Live rear-camera diagnostics view showing VIO optical-flow vectors and tracked Left/Right
 * hand bounding boxes, fingertip landmarks, pinch gestures, and 6DoF pose telemetry.
 */
public final class TrackingPreviewActivity extends Activity implements TextureView.SurfaceTextureListener {
    private TextureView textureView;
    private TrackingOverlayView overlay;
    private TrackingEngine tracking;
    private Surface previewSurface;

    private final Handler handler = new Handler(Looper.getMainLooper());
    private final TrackingSnapshot snap = new TrackingSnapshot();

    private final Runnable refresh = new Runnable() {
        @Override
        public void run() {
            if (tracking != null && overlay != null) {
                tracking.getSnapshot(snap);
                overlay.updateSnapshot(snap);
            }
            handler.postDelayed(this, 33L);
        }
    };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        setContentView(R.layout.activity_tracking);

        VrConfig config = VrConfig.load(this);
        textureView = findViewById(R.id.cameraPreviewTex);
        overlay = findViewById(R.id.trackingOverlay);
        tracking = new TrackingEngine(this, config);

        textureView.setSurfaceTextureListener(this);

        findViewById(R.id.btnPrevRecenter).setOnClickListener(v -> tracking.recenter());
        findViewById(R.id.btnPrevClose).setOnClickListener(v -> finish());
    }

    @Override
    protected void onResume() {
        super.onResume();
        if (textureView.isAvailable()) {
            startCameraWithSurface(textureView.getSurfaceTexture());
        } else {
            tracking.start();
        }
        handler.post(refresh);
    }

    @Override
    protected void onPause() {
        super.onPause();
        handler.removeCallbacks(refresh);
        tracking.stop();
        if (previewSurface != null) {
            previewSurface.release();
            previewSurface = null;
        }
    }

    @Override
    public void onSurfaceTextureAvailable(SurfaceTexture st, int w, int h) {
        startCameraWithSurface(st);
    }

    @Override
    public void onSurfaceTextureSizeChanged(SurfaceTexture st, int w, int h) {}

    @Override
    public boolean onSurfaceTextureDestroyed(SurfaceTexture st) {
        tracking.stop();
        return true;
    }

    @Override
    public void onSurfaceTextureUpdated(SurfaceTexture st) {}

    private void startCameraWithSurface(SurfaceTexture st) {
        st.setDefaultBufferSize(640, 480);
        if (previewSurface != null) previewSurface.release();
        previewSurface = new Surface(st);
        tracking.stop();
        tracking.setPreviewSurface(previewSurface);
        tracking.start();
    }
}
