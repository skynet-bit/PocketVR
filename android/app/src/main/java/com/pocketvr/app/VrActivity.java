package com.pocketvr.app;

import android.app.Activity;
import android.opengl.GLSurfaceView;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.view.GestureDetector;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.Surface;
import android.view.View;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.TextView;
import android.widget.Toast;

import com.pocketvr.app.media.LowLatencyVideoDecoder;
import com.pocketvr.app.model.VrConfig;
import com.pocketvr.app.net.ControlClient;
import com.pocketvr.app.net.TrackingSender;
import com.pocketvr.app.net.VideoReceiver;
import com.pocketvr.app.render.StereoVrRenderer;
import com.pocketvr.app.tracking.TrackingEngine;

/**
 * Fullscreen landscape stereo VR session hosting:
 * - OpenGL ES 3.0 SBS distortion renderer + Asynchronous Timewarp
 * - Hardware MediaCodec H.264/HEVC video decoder
 * - Rear-camera 6DoF head + hand controller TrackingEngine
 * - TCP control + 90Hz UDP tracking uplink + UDP fragmented video downlink
 */
public final class VrActivity extends Activity {
    private VrConfig config;
    private GLSurfaceView glSurfaceView;
    private StereoVrRenderer renderer;
    private TrackingEngine tracking;
    private ControlClient control;
    private TrackingSender trackingSender;
    private VideoReceiver videoReceiver;
    private LowLatencyVideoDecoder videoDecoder;

    private TextView txtHud;
    private View controlsBar;
    private final Handler uiHandler = new Handler(Looper.getMainLooper());
    private volatile String connState = "Connecting...";
    private volatile long lastRttMs = -1L;

    private final Runnable hudTick = new Runnable() {
        @Override
        public void run() {
            float rxFps = videoReceiver != null ? videoReceiver.currentFps : 0f;
            float mbps = videoReceiver != null ? videoReceiver.currentMbps : 0f;
            int txPps = trackingSender != null ? trackingSender.getPacketsPerSec() : 0;
            String rtt = lastRttMs >= 0 ? (lastRttMs + "ms") : "--";
            txtHud.setText(String.format("%s  |  %.0f FPS  |  %.1f Mbps  |  RTT %s  |  TX %dHz  |  GL %.0f",
                    connState, rxFps, mbps, rtt, txPps, renderer != null ? renderer.renderFps : 0f));
            uiHandler.postDelayed(this, 500L);
        }
    };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        setContentView(R.layout.activity_vr);
        hideSystemUi();

        config = VrConfig.load(this);
        txtHud = findViewById(R.id.txtVrHud);
        controlsBar = findViewById(R.id.vrControlsBar);
        glSurfaceView = findViewById(R.id.vrGlSurface);

        tracking = new TrackingEngine(this, config);

        renderer = new StereoVrRenderer(config, tracking, (videoSurface, camSurface) ->
                runOnUiThread(() -> onGlSurfacesReady(videoSurface, camSurface)));

        glSurfaceView.setEGLContextClientVersion(3);
        glSurfaceView.setRenderer(renderer);
        glSurfaceView.setRenderMode(GLSurfaceView.RENDERMODE_CONTINUOUSLY);

        // Double-tap anywhere to recenter, single-tap to toggle bottom quick bar
        GestureDetector gd = new GestureDetector(this, new GestureDetector.SimpleOnGestureListener() {
            @Override
            public boolean onDoubleTap(MotionEvent e) {
                doRecenter();
                return true;
            }

            @Override
            public boolean onSingleTapConfirmed(MotionEvent e) {
                boolean vis = controlsBar.getVisibility() == View.VISIBLE;
                controlsBar.setVisibility(vis ? View.GONE : View.VISIBLE);
                txtHud.setVisibility(vis ? View.GONE : View.VISIBLE);
                hideSystemUi();
                return true;
            }
        });
        glSurfaceView.setOnTouchListener((v, ev) -> {
            gd.onTouchEvent(ev);
            return true;
        });

        findViewById(R.id.btnVrRecenter).setOnClickListener(v -> doRecenter());
        Button btnCam = findViewById(R.id.btnVrPassthrough);
        btnCam.setOnClickListener(v -> {
            config.passthroughEnabled = !config.passthroughEnabled;
            config.save(this);
            btnCam.setText(config.passthroughEnabled ? "MR: ON" : "MR Cam");
        });
        Button btnLens = findViewById(R.id.btnVrDistortion);
        btnLens.setOnClickListener(v -> {
            config.distortionEnabled = !config.distortionEnabled;
            config.save(this);
            btnLens.setText(config.distortionEnabled ? "Lens: ON" : "Lens: OFF");
        });
        findViewById(R.id.btnVrExit).setOnClickListener(v -> finish());

        control = new ControlClient(config, new ControlClient.Listener() {
            @Override
            public void onConnected(String mode, int width, int height, int fps, String codec) {
                connState = "Connected (" + mode + ")";
            }

            @Override
            public void onDisconnected(String reason) {
                connState = "Standby (" + reason + ")";
            }

            @Override
            public void onLatencyUpdate(long rttMs) {
                lastRttMs = rttMs;
            }
        });

        trackingSender = new TrackingSender(config, tracking);
    }

    private void onGlSurfacesReady(Surface videoSurface, Surface camSurface) {
        if (videoDecoder != null) videoDecoder.release();
        videoDecoder = new LowLatencyVideoDecoder(
                config.mimeType(), config.streamWidth, config.streamHeight, videoSurface);
        videoDecoder.start();

        if (videoReceiver != null) videoReceiver.stop();
        videoReceiver = new VideoReceiver(config.videoPort,
                (data, len, isKey, isCfg, rqx, rqy, rqz, rqw) -> {
                    renderer.notifyVideoFramePose(rqx, rqy, rqz, rqw);
                    if (videoDecoder != null) {
                        videoDecoder.submitAccessUnit(data, len, isKey, isCfg);
                    }
                });
        videoReceiver.start();

        // Bind optional rear-camera MR passthrough texture
        tracking.stop();
        tracking.setPreviewSurface(camSurface);
        tracking.start();
    }

    private void doRecenter() {
        tracking.recenter();
        if (control != null) control.sendRecenter();
        Toast.makeText(this, "View & Playspace Recentered", Toast.LENGTH_SHORT).show();
    }

    @Override
    protected void onResume() {
        super.onResume();
        hideSystemUi();
        glSurfaceView.onResume();
        tracking.start();
        control.start();
        trackingSender.start();
        uiHandler.post(hudTick);
    }

    @Override
    protected void onPause() {
        super.onPause();
        uiHandler.removeCallbacks(hudTick);
        trackingSender.stop();
        control.stop();
        if (videoReceiver != null) {
            videoReceiver.stop();
            videoReceiver = null;
        }
        if (videoDecoder != null) {
            videoDecoder.release();
            videoDecoder = null;
        }
        tracking.stop();
        glSurfaceView.onPause();
    }

    @Override
    protected void onDestroy() {
        super.onDestroy();
        if (renderer != null) renderer.release();
    }

    @Override
    public boolean onKeyDown(int keyCode, KeyEvent event) {
        if (keyCode == KeyEvent.KEYCODE_VOLUME_DOWN) {
            doRecenter();
            return true;
        }
        if (keyCode == KeyEvent.KEYCODE_VOLUME_UP) {
            config.passthroughEnabled = !config.passthroughEnabled;
            config.save(this);
            return true;
        }
        return super.onKeyDown(keyCode, event);
    }

    private void hideSystemUi() {
        getWindow().getDecorView().setSystemUiVisibility(
                View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
                        | View.SYSTEM_UI_FLAG_LAYOUT_STABLE
                        | View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
                        | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                        | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                        | View.SYSTEM_UI_FLAG_FULLSCREEN);
    }
}
