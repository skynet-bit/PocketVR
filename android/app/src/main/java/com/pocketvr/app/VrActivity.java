package com.pocketvr.app;

import android.app.Activity;
import android.content.Context;
import android.opengl.GLSurfaceView;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.VibrationEffect;
import android.os.Vibrator;
import android.view.GestureDetector;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.Surface;
import android.view.View;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.TextView;
import android.widget.Toast;

import com.pocketvr.app.home.VrHomeScene;
import com.pocketvr.app.media.LowLatencyVideoDecoder;
import com.pocketvr.app.model.ServerInfo;
import com.pocketvr.app.model.VrConfig;
import com.pocketvr.app.net.ControlClient;
import com.pocketvr.app.net.DiscoveryClient;
import com.pocketvr.app.net.TrackingSender;
import com.pocketvr.app.net.VideoReceiver;
import com.pocketvr.app.render.StereoVrRenderer;
import com.pocketvr.app.tracking.TrackingEngine;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Fullscreen landscape stereo VR session.
 * Launches into the Meta Quest-style VR/MR Home BEFORE connecting to a PC:
 * - Switch between Virtual Reality (Horizon / Midnight / Solar) and Mixed Reality passthrough
 * - Discover PCs live on LAN or pick USB mode
 * - Click buttons, move panels (bottom grab pill / header), and scale panels (corner handle or 2-hand pinch)
 * - Connect seamlessly into hardware-decoded low-latency PCVR/SteamVR streaming
 */
public final class VrActivity extends Activity {
    public static final String EXTRA_AUTO_CONNECT = "auto_connect";

    private VrConfig config;
    private GLSurfaceView glSurfaceView;
    private StereoVrRenderer renderer;
    private VrHomeScene homeScene;
    private TrackingEngine tracking;
    private DiscoveryClient discovery;
    private ControlClient control;
    private TrackingSender trackingSender;
    private VideoReceiver videoReceiver;
    private LowLatencyVideoDecoder videoDecoder;
    private Vibrator vibrator;

    private final Map<String, ServerInfo> discoveredMap = new LinkedHashMap<>();

    private TextView txtHud;
    private View controlsBar;
    private Button btnCam;
    private final Handler uiHandler = new Handler(Looper.getMainLooper());
    private volatile String connState = "VR Home";
    private volatile boolean isConnected = false;
    private volatile long lastRttMs = -1L;

    private final Runnable hudTick = new Runnable() {
        @Override
        public void run() {
            float rxFps = videoReceiver != null ? videoReceiver.currentFps : 0f;
            float mbps = videoReceiver != null ? videoReceiver.currentMbps : 0f;
            int txPps = trackingSender != null ? trackingSender.getPacketsPerSec() : 0;
            String rtt = lastRttMs >= 0 ? (lastRttMs + "ms") : "--";
            String modeTag = config.passthroughEnabled ? "MR" : "VR";
            txtHud.setText(String.format("%s • %s  |  %.0f FPS  |  %.1f Mbps  |  RTT %s  |  TX %dHz  |  GL %.0f",
                    modeTag, connState, rxFps, mbps, rtt, txPps, renderer != null ? renderer.renderFps : 0f));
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
        vibrator = (Vibrator) getSystemService(Context.VIBRATOR_SERVICE);
        txtHud = findViewById(R.id.txtVrHud);
        controlsBar = findViewById(R.id.vrControlsBar);
        glSurfaceView = findViewById(R.id.vrGlSurface);
        btnCam = findViewById(R.id.btnVrPassthrough);
        btnCam.setText(config.passthroughEnabled ? "MR: ON" : "VR Mode");

        tracking = new TrackingEngine(this, config);

        homeScene = new VrHomeScene(config, new VrHomeScene.ActionListener() {
            @Override
            public void onConnectRequested() {
                runOnUiThread(() -> connectToPc());
            }

            @Override
            public void onDisconnectRequested() {
                runOnUiThread(() -> disconnectFromPc());
            }

            @Override
            public void onSwitchRealityMode(boolean mixedReality) {
                config.passthroughEnabled = mixedReality;
                config.save(VrActivity.this);
                if (mixedReality) {
                    tracking.ensureCameraRunningForMr();
                }
                runOnUiThread(() -> btnCam.setText(mixedReality ? "MR: ON" : "VR Mode"));
            }

            @Override
            public void onEnvironmentChanged(int theme) {
                config.homeTheme = theme;
                config.passthroughEnabled = false;
                config.save(VrActivity.this);
                runOnUiThread(() -> btnCam.setText("VR Mode"));
            }

            @Override
            public void onSelectHost(ServerInfo host) {
                config.serverHost = host.host;
                config.controlPort = host.controlPort;
                config.trackingPort = host.trackingPort;
                config.videoPort = host.videoPort;
                config.save(VrActivity.this);
            }

            @Override
            public void onScanLan() {
                runOnUiThread(() -> {
                    discoveredMap.clear();
                    pushHostsToScene();
                    Toast.makeText(VrActivity.this, "Scanning LAN on UDP 9944...", Toast.LENGTH_SHORT).show();
                });
            }

            @Override
            public void onUsbMode() {
                config.serverHost = "127.0.0.1";
                config.save(VrActivity.this);
            }

            @Override
            public void onPresetSelected(int presetIdx) {
                config.applyPreset(presetIdx);
                config.save(VrActivity.this);
            }

            @Override
            public void onToggleDistortion() {
                config.distortionEnabled = !config.distortionEnabled;
                config.save(VrActivity.this);
            }

            @Override
            public void onRecenter() {
                runOnUiThread(() -> doRecenter());
            }

            @Override
            public void onExitHome() {
                runOnUiThread(() -> finish());
            }

            @Override
            public void onHapticPulse() {
                triggerHaptic();
            }
        });

        renderer = new StereoVrRenderer(config, tracking, homeScene, (videoSurface, camSurface, camSurfaceTex) ->
                runOnUiThread(() -> onGlSurfacesReady(videoSurface, camSurface, camSurfaceTex)));

        glSurfaceView.setEGLContextClientVersion(3);
        glSurfaceView.setRenderer(renderer);
        glSurfaceView.setRenderMode(GLSurfaceView.RENDERMODE_CONTINUOUSLY);

        // Single-tap clicks hovered Home button (gaze fallback) or toggles quick bar; double-tap recenters
        GestureDetector gd = new GestureDetector(this, new GestureDetector.SimpleOnGestureListener() {
            @Override
            public boolean onDoubleTap(MotionEvent e) {
                doRecenter();
                return true;
            }

            @Override
            public boolean onSingleTapConfirmed(MotionEvent e) {
                if (renderer.isShowingHome() && homeScene != null) {
                    glSurfaceView.queueEvent(() -> {
                        if (!homeScene.triggerGazeClick()) {
                            runOnUiThread(() -> toggleControlsBar());
                        }
                    });
                } else {
                    toggleControlsBar();
                }
                return true;
            }
        });
        glSurfaceView.setOnTouchListener((v, ev) -> {
            gd.onTouchEvent(ev);
            return true;
        });

        findViewById(R.id.btnVrRecenter).setOnClickListener(v -> doRecenter());
        btnCam.setOnClickListener(v -> toggleRealityMode());
        Button btnLens = findViewById(R.id.btnVrDistortion);
        btnLens.setText(config.distortionEnabled ? "Lens: ON" : "Lens: OFF");
        btnLens.setOnClickListener(v -> {
            config.distortionEnabled = !config.distortionEnabled;
            config.save(this);
            btnLens.setText(config.distortionEnabled ? "Lens: ON" : "Lens: OFF");
            glSurfaceView.queueEvent(() -> {
                homeScene.rebuildButtons();
                homeScene.markAllDirty();
            });
        });
        findViewById(R.id.btnVrExit).setOnClickListener(v -> {
            if (!renderer.isShowingHome()) {
                // Return from PCVR game back into VR Home first
                disconnectFromPc();
            } else {
                finish();
            }
        });

        discovery = new DiscoveryClient(info -> runOnUiThread(() -> {
            discoveredMap.put(info.host, info);
            pushHostsToScene();
        }));

        trackingSender = new TrackingSender(config, tracking);

        // Start directly in VR Home unless explicitly requested to auto-connect
        boolean autoConnect = getIntent().getBooleanExtra(EXTRA_AUTO_CONNECT, false);
        renderer.setForceHomeOverlay(!autoConnect);
        if (autoConnect) {
            connectToPc();
        }
    }

    private void pushHostsToScene() {
        final ArrayList<ServerInfo> list = new ArrayList<>(discoveredMap.values());
        glSurfaceView.queueEvent(() -> homeScene.setDiscoveredHosts(list));
    }

    private void toggleControlsBar() {
        boolean vis = controlsBar.getVisibility() == View.VISIBLE;
        controlsBar.setVisibility(vis ? View.GONE : View.VISIBLE);
        txtHud.setVisibility(vis ? View.GONE : View.VISIBLE);
        hideSystemUi();
    }

    private void toggleRealityMode() {
        config.passthroughEnabled = !config.passthroughEnabled;
        config.save(this);
        if (config.passthroughEnabled) {
            tracking.ensureCameraRunningForMr();
        }
        btnCam.setText(config.passthroughEnabled ? "MR: ON" : "VR Mode");
        glSurfaceView.queueEvent(() -> {
            homeScene.rebuildButtons();
            homeScene.markAllDirty();
        });
    }

    private void connectToPc() {
        if (control != null) {
            control.stop();
            control = null;
        }
        connState = "Connecting...";
        isConnected = false;
        glSurfaceView.queueEvent(() -> homeScene.setConnectionStatus(connState, false, -1L));

        control = new ControlClient(config, new ControlClient.Listener() {
            @Override
            public void onConnected(String mode, int width, int height, int fps, String codec) {
                isConnected = true;
                connState = "Connected (" + mode + ")";
                renderer.setForceHomeOverlay(false);
                glSurfaceView.queueEvent(() -> homeScene.setConnectionStatus(connState, true, lastRttMs));
            }

            @Override
            public void onDisconnected(String reason) {
                isConnected = false;
                connState = "VR Home (" + reason + ")";
                renderer.setForceHomeOverlay(true);
                glSurfaceView.queueEvent(() -> homeScene.setConnectionStatus(connState, false, -1L));
            }

            @Override
            public void onLatencyUpdate(long rttMs) {
                lastRttMs = rttMs;
                glSurfaceView.queueEvent(() -> homeScene.setConnectionStatus(connState, isConnected, rttMs));
            }
        });
        control.start();
        trackingSender.start();
    }

    private void disconnectFromPc() {
        trackingSender.stop();
        if (control != null) {
            control.stop();
            control = null;
        }
        isConnected = false;
        lastRttMs = -1L;
        connState = "VR Home";
        renderer.setForceHomeOverlay(true);
        glSurfaceView.queueEvent(() -> homeScene.setConnectionStatus(connState, false, -1L));
    }

    private void onGlSurfacesReady(Surface videoSurface, Surface camSurface, android.graphics.SurfaceTexture camSurfaceTex) {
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

        // Bind rear camera to MR passthrough Surface + SurfaceTexture cleanly (single open!)
        glSurfacesReady = true;
        tracking.setPreviewSurfaceTexture(camSurfaceTex);
        tracking.setPreviewSurface(camSurface);
        tracking.start();
    }

    private void doRecenter() {
        tracking.recenter();
        if (control != null) control.sendRecenter();
        glSurfaceView.queueEvent(() -> homeScene.resetPanelLayout());
        Toast.makeText(this, "View & Home Panels Recentered", Toast.LENGTH_SHORT).show();
    }

    private void triggerHaptic() {
        if (vibrator == null || !vibrator.hasVibrator()) return;
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                vibrator.vibrate(VibrationEffect.createOneShot(18, VibrationEffect.DEFAULT_AMPLITUDE));
            } else {
                vibrator.vibrate(18);
            }
        } catch (Throwable ignored) {}
    }

    private volatile boolean glSurfacesReady = false;

    @Override
    protected void onResume() {
        super.onResume();
        hideSystemUi();
        glSurfaceView.onResume();
        tracking.startImuOnly();
        if (glSurfacesReady) {
            tracking.start();
        }
        discovery.start();
        if (isConnected) {
            trackingSender.start();
        }
        uiHandler.post(hudTick);
    }

    @Override
    protected void onPause() {
        super.onPause();
        glSurfacesReady = false;
        uiHandler.removeCallbacks(hudTick);
        discovery.stop();
        trackingSender.stop();
        if (control != null) {
            control.stop();
            control = null;
        }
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
        if (homeScene != null) homeScene.release();
        if (renderer != null) renderer.release();
    }

    @Override
    public boolean onKeyDown(int keyCode, KeyEvent event) {
        if (keyCode == KeyEvent.KEYCODE_VOLUME_DOWN) {
            doRecenter();
            return true;
        }
        if (keyCode == KeyEvent.KEYCODE_VOLUME_UP) {
            toggleRealityMode();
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
