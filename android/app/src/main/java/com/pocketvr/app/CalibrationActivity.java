package com.pocketvr.app;

import android.app.Activity;
import android.os.Bundle;
import android.widget.RadioButton;
import android.widget.RadioGroup;
import android.widget.SeekBar;
import android.widget.Switch;
import android.widget.TextView;
import android.widget.Toast;

import com.pocketvr.app.model.VrConfig;
import com.pocketvr.app.ui.LensPreviewView;

/**
 * Interactive optics, tracking sensitivity, hand detector, and video encoding calibration screen.
 */
public final class CalibrationActivity extends Activity {
    private VrConfig config;
    private LensPreviewView preview;
    private TextView lblIpd, lblK1, lblK2, lblFov, lblVioSens, lblSkinThresh, lblBitrate;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_calibration);
        config = VrConfig.load(this);

        preview = findViewById(R.id.lensPreview);
        lblIpd = findViewById(R.id.lblIpd);
        lblK1 = findViewById(R.id.lblK1);
        lblK2 = findViewById(R.id.lblK2);
        lblFov = findViewById(R.id.lblFov);
        lblVioSens = findViewById(R.id.lblVioSens);
        lblSkinThresh = findViewById(R.id.lblSkinThresh);
        lblBitrate = findViewById(R.id.lblBitrate);

        SeekBar seekIpd = findViewById(R.id.seekIpd);
        SeekBar seekK1 = findViewById(R.id.seekK1);
        SeekBar seekK2 = findViewById(R.id.seekK2);
        SeekBar seekFov = findViewById(R.id.seekFov);
        SeekBar seekVioSens = findViewById(R.id.seekVioSens);
        SeekBar seekSkinThresh = findViewById(R.id.seekSkinThresh);
        SeekBar seekBitrate = findViewById(R.id.seekBitrate);

        Switch swDist = findViewById(R.id.swDistortion);
        Switch swAtw = findViewById(R.id.swTimewarp);
        Switch swHud = findViewById(R.id.swHandHud);
        Switch swMirror = findViewById(R.id.swMirrorHands);
        Switch swHevc = findViewById(R.id.swHevc);
        RadioGroup rg = findViewById(R.id.rgTrackingMode);

        seekIpd.setProgress(Math.round(config.ipdMeters * 1000f) - 55);
        seekK1.setProgress(Math.round(config.distortionK1 * 100f));
        seekK2.setProgress(Math.round(config.distortionK2 * 100f));
        seekFov.setProgress(Math.round(config.fovDegrees) - 70);
        seekVioSens.setProgress(Math.round((config.vioSensitivity - 0.2f) * 10f));
        seekSkinThresh.setProgress(Math.round((config.skinThreshold - 0.4f) * 10f));
        seekBitrate.setProgress((config.bitrateBps / 1_000_000) - 2);

        swDist.setChecked(config.distortionEnabled);
        swAtw.setChecked(config.timewarpEnabled);
        swHud.setChecked(config.showHandHud);
        swMirror.setChecked(config.mirrorHands);
        swHevc.setChecked(config.codec == VrConfig.CODEC_HEVC);

        if (config.trackingMode == VrConfig.MODE_VIO_AND_HANDS) {
            ((RadioButton) findViewById(R.id.rbVioHands)).setChecked(true);
        } else if (config.trackingMode == VrConfig.MODE_IMU_AND_HANDS) {
            ((RadioButton) findViewById(R.id.rbImuHands)).setChecked(true);
        } else {
            ((RadioButton) findViewById(R.id.rbImuOnly)).setChecked(true);
        }

        refreshLabels();

        SeekBar.OnSeekBarChangeListener listener = new SeekBar.OnSeekBarChangeListener() {
            @Override
            public void onProgressChanged(SeekBar sb, int p, boolean fromUser) {
                int id = sb.getId();
                if (id == R.id.seekIpd) config.ipdMeters = (55 + p) / 1000f;
                else if (id == R.id.seekK1) config.distortionK1 = p / 100f;
                else if (id == R.id.seekK2) config.distortionK2 = p / 100f;
                else if (id == R.id.seekFov) config.fovDegrees = 70 + p;
                else if (id == R.id.seekVioSens) config.vioSensitivity = 0.2f + p * 0.1f;
                else if (id == R.id.seekSkinThresh) config.skinThreshold = 0.4f + p * 0.1f;
                else if (id == R.id.seekBitrate) config.bitrateBps = (2 + p) * 1_000_000;
                refreshLabels();
            }
            @Override public void onStartTrackingTouch(SeekBar sb) {}
            @Override public void onStopTrackingTouch(SeekBar sb) {}
        };

        seekIpd.setOnSeekBarChangeListener(listener);
        seekK1.setOnSeekBarChangeListener(listener);
        seekK2.setOnSeekBarChangeListener(listener);
        seekFov.setOnSeekBarChangeListener(listener);
        seekVioSens.setOnSeekBarChangeListener(listener);
        seekSkinThresh.setOnSeekBarChangeListener(listener);
        seekBitrate.setOnSeekBarChangeListener(listener);

        swDist.setOnCheckedChangeListener((b, c) -> {
            config.distortionEnabled = c;
            refreshLabels();
        });
        swAtw.setOnCheckedChangeListener((b, c) -> config.timewarpEnabled = c);
        swHud.setOnCheckedChangeListener((b, c) -> config.showHandHud = c);
        swMirror.setOnCheckedChangeListener((b, c) -> config.mirrorHands = c);
        swHevc.setOnCheckedChangeListener((b, c) -> config.codec = c ? VrConfig.CODEC_HEVC : VrConfig.CODEC_H264);

        rg.setOnCheckedChangeListener((group, checkedId) -> {
            if (checkedId == R.id.rbVioHands) config.trackingMode = VrConfig.MODE_VIO_AND_HANDS;
            else if (checkedId == R.id.rbImuHands) config.trackingMode = VrConfig.MODE_IMU_AND_HANDS;
            else config.trackingMode = VrConfig.MODE_IMU_ONLY;
        });

        findViewById(R.id.btnSaveCal).setOnClickListener(v -> {
            config.save(this);
            Toast.makeText(this, "Calibration saved", Toast.LENGTH_SHORT).show();
            finish();
        });
    }

    private void refreshLabels() {
        lblIpd.setText(String.format("IPD: %.0f mm", config.ipdMeters * 1000f));
        lblK1.setText(String.format("Distortion K1: %.2f", config.distortionK1));
        lblK2.setText(String.format("Distortion K2: %.2f", config.distortionK2));
        lblFov.setText(String.format("FOV: %.0f°", config.fovDegrees));
        lblVioSens.setText(String.format("Head Position Scale: %.1fx", config.vioSensitivity));
        lblSkinThresh.setText(String.format("Hand Skin Sensitivity: %.1fx", config.skinThreshold));
        lblBitrate.setText("Bitrate: " + (config.bitrateBps / 1_000_000) + " Mbps");
        preview.updateParams(config.distortionK1, config.distortionK2, config.ipdMeters * 1000f, config.distortionEnabled);
    }
}
