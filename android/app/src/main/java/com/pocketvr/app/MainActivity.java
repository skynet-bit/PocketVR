package com.pocketvr.app;

import android.Manifest;
import android.app.Activity;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.os.Bundle;
import android.view.View;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;

import com.pocketvr.app.model.ServerInfo;
import com.pocketvr.app.model.VrConfig;
import com.pocketvr.app.net.DiscoveryClient;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Connection hub for PocketVR: discovers PCVR hosts on LAN, configures USB mode, selects
 * streaming profiles, and launches the fullscreen stereo VR session or live tracking preview.
 */
public final class MainActivity extends Activity {
    private static final int REQ_CAMERA = 101;

    private VrConfig config;
    private DiscoveryClient discovery;
    private final Map<String, ServerInfo> hosts = new LinkedHashMap<>();

    private EditText edtServerIp;
    private LinearLayout discoveredContainer;
    private TextView txtProfileSummary;
    private TextView txtStatusBadge;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_main);

        config = VrConfig.load(this);

        edtServerIp = findViewById(R.id.edtServerIp);
        discoveredContainer = findViewById(R.id.discoveredContainer);
        txtProfileSummary = findViewById(R.id.txtProfileSummary);
        txtStatusBadge = findViewById(R.id.txtStatusBadge);

        edtServerIp.setText(config.serverHost);
        updateProfileSummary();
        renderDiscoveredHosts();

        findViewById(R.id.btnEnterVr).setOnClickListener(v -> launchWithCamera(VrActivity.class));
        Button btnVirtual = findViewById(R.id.btnModeVirtual);
        Button btnMixed = findViewById(R.id.btnModeMixed);
        Runnable refreshRealityBtns = () -> {
            int cyan = getResources().getColor(R.color.accent_cyan, getTheme());
            int muted = getResources().getColor(R.color.text_secondary, getTheme());
            btnVirtual.setTextColor(config.passthroughEnabled ? muted : cyan);
            btnMixed.setTextColor(config.passthroughEnabled ? cyan : muted);
        };
        refreshRealityBtns.run();
        btnVirtual.setOnClickListener(v -> {
            config.passthroughEnabled = false;
            config.save(this);
            refreshRealityBtns.run();
        });
        btnMixed.setOnClickListener(v -> {
            config.passthroughEnabled = true;
            config.save(this);
            refreshRealityBtns.run();
        });
        findViewById(R.id.btnTrackingPreview).setOnClickListener(v -> launchWithCamera(TrackingPreviewActivity.class));
        findViewById(R.id.btnCalibration).setOnClickListener(v -> {
            saveIp();
            startActivity(new Intent(this, CalibrationActivity.class));
        });

        findViewById(R.id.btnUsbMode).setOnClickListener(v -> {
            edtServerIp.setText("127.0.0.1");
            saveIp();
            Toast.makeText(this, "USB Mode: run 'adb reverse tcp:9945 tcp:9945' on PC", Toast.LENGTH_LONG).show();
        });

        findViewById(R.id.btnScanLan).setOnClickListener(v -> {
            hosts.clear();
            renderDiscoveredHosts();
            txtStatusBadge.setText("SCANNING");
            Toast.makeText(this, "Listening for PC server on UDP 9944...", Toast.LENGTH_SHORT).show();
        });

        findViewById(R.id.btnPresetPerf).setOnClickListener(v -> applyPreset(0));
        findViewById(R.id.btnPresetBal).setOnClickListener(v -> applyPreset(1));
        findViewById(R.id.btnPresetUltra).setOnClickListener(v -> applyPreset(2));

        discovery = new DiscoveryClient(info -> runOnUiThread(() -> {
            hosts.put(info.host, info);
            txtStatusBadge.setText(hosts.size() + " PC FOUND");
            renderDiscoveredHosts();
        }));
    }

    @Override
    protected void onResume() {
        super.onResume();
        config = VrConfig.load(this);
        edtServerIp.setText(config.serverHost);
        updateProfileSummary();
        Button btnVirtual = findViewById(R.id.btnModeVirtual);
        Button btnMixed = findViewById(R.id.btnModeMixed);
        int cyan = getResources().getColor(R.color.accent_cyan, getTheme());
        int muted = getResources().getColor(R.color.text_secondary, getTheme());
        btnVirtual.setTextColor(config.passthroughEnabled ? muted : cyan);
        btnMixed.setTextColor(config.passthroughEnabled ? cyan : muted);
        discovery.start();
    }

    @Override
    protected void onPause() {
        super.onPause();
        saveIp();
        discovery.stop();
    }

    private void applyPreset(int idx) {
        config.applyPreset(idx);
        config.save(this);
        updateProfileSummary();
    }

    private void saveIp() {
        String ip = edtServerIp.getText().toString().trim();
        if (!ip.isEmpty()) {
            config.serverHost = ip;
            config.save(this);
        }
    }

    private void updateProfileSummary() {
        String mode = config.trackingMode == VrConfig.MODE_VIO_AND_HANDS
                ? "VIO 6DoF + Hands"
                : (config.trackingMode == VrConfig.MODE_IMU_AND_HANDS ? "IMU 3DoF + Hands" : "IMU Only");
        txtProfileSummary.setText(
                config.streamWidth + "×" + config.streamHeight
                        + " • " + config.targetFps + " FPS"
                        + " • " + (config.bitrateBps / 1_000_000) + " Mbps"
                        + " • " + config.codecName().toUpperCase()
                        + " • " + mode);
    }

    private void renderDiscoveredHosts() {
        discoveredContainer.removeAllViews();
        if (hosts.isEmpty()) {
            TextView empty = new TextView(this);
            empty.setText("No PC server detected yet. Start pc-server/pocketvr_server.py on your PC or enter IP manually.");
            empty.setTextColor(getResources().getColor(R.color.text_muted, getTheme()));
            empty.setTextSize(12f);
            discoveredContainer.addView(empty);
            return;
        }
        for (ServerInfo s : hosts.values()) {
            Button b = new Button(this);
            String badge = s.steamVrReady ? " [SteamVR]" : " [Bridge]";
            b.setText(s.name + " (" + s.host + ")" + badge);
            b.setAllCaps(false);
            b.setTextColor(getResources().getColor(R.color.text_primary, getTheme()));
            b.setBackgroundResource(R.drawable.bg_button_secondary);
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT);
            lp.bottomMargin = 8;
            b.setLayoutParams(lp);
            b.setOnClickListener(v -> {
                config.serverHost = s.host;
                config.controlPort = s.controlPort;
                config.trackingPort = s.trackingPort;
                config.videoPort = s.videoPort;
                config.save(this);
                edtServerIp.setText(s.host);
                Toast.makeText(this, "Selected " + s.name, Toast.LENGTH_SHORT).show();
            });
            discoveredContainer.addView(b);
        }
    }

    private Class<?> pendingActivity;

    private void launchWithCamera(Class<?> target) {
        saveIp();
        if (config.trackingMode != VrConfig.MODE_IMU_ONLY
                && checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
            pendingActivity = target;
            requestPermissions(new String[]{Manifest.permission.CAMERA}, REQ_CAMERA);
            return;
        }
        startActivity(new Intent(this, target));
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (requestCode == REQ_CAMERA && pendingActivity != null) {
            Class<?> target = pendingActivity;
            pendingActivity = null;
            if (grantResults.length > 0 && grantResults[0] == PackageManager.PERMISSION_GRANTED) {
                startActivity(new Intent(this, target));
            } else {
                Toast.makeText(this, R.string.camera_permission_needed, Toast.LENGTH_LONG).show();
                // Allow launching in IMU-only standby if desired
                config.trackingMode = VrConfig.MODE_IMU_ONLY;
                config.save(this);
                startActivity(new Intent(this, target));
            }
        }
    }
}
