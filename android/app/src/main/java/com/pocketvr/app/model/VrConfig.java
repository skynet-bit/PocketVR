package com.pocketvr.app.model;

import android.content.Context;
import android.content.SharedPreferences;

/**
 * Persistent configuration for optics, video streaming, PC connection, and rear-camera tracking.
 */
public final class VrConfig {
    private static final String PREFS = "pocketvr_prefs";

    public static final int MODE_VIO_AND_HANDS = 0;
    public static final int MODE_IMU_AND_HANDS = 1;
    public static final int MODE_IMU_ONLY = 2;

    public static final int CODEC_H264 = 0;
    public static final int CODEC_HEVC = 1;

    public String serverHost = "192.168.1.100";
    public int controlPort = 9945;
    public int trackingPort = 9946;
    public int videoPort = 9947;

    // Optics (tuned for standard phone VR viewers)
    public float ipdMeters = 0.064f;         // 55..75 mm
    public float fovDegrees = 95.0f;         // 70..120 deg
    public float distortionK1 = 0.22f;       // Brown-Conrady radial k1
    public float distortionK2 = 0.24f;       // Brown-Conrady radial k2
    public float chromaticAberration = 0.012f;
    public float lensScale = 0.96f;
    public boolean distortionEnabled = true;
    public boolean timewarpEnabled = true;
    public boolean passthroughEnabled = false;
    public float passthroughOpacity = 0.85f;
    public boolean showHandHud = true;
    public int homeTheme = 0;                // 0=Horizon, 1=Midnight, 2=Solar

    // Streaming
    public int streamWidth = 1920;
    public int streamHeight = 1080;
    public int targetFps = 60;
    public int bitrateBps = 12_000_000;
    public int codec = CODEC_H264;

    // Tracking
    public int trackingMode = MODE_VIO_AND_HANDS;
    public float eyeHeightMeters = 1.62f;
    public float vioSensitivity = 1.0f;
    public float handSensitivity = 1.0f;
    public float skinThreshold = 1.0f;       // Multiplier for YCbCr skin detector sensitivity
    public boolean mirrorHands = false;
    public int trackingRateHz = 90;

    public static VrConfig load(Context ctx) {
        SharedPreferences p = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        VrConfig c = new VrConfig();
        c.serverHost = p.getString("serverHost", c.serverHost);
        c.controlPort = p.getInt("controlPort", c.controlPort);
        c.trackingPort = p.getInt("trackingPort", c.trackingPort);
        c.videoPort = p.getInt("videoPort", c.videoPort);

        c.ipdMeters = p.getFloat("ipdMeters", c.ipdMeters);
        c.fovDegrees = p.getFloat("fovDegrees", c.fovDegrees);
        c.distortionK1 = p.getFloat("distortionK1", c.distortionK1);
        c.distortionK2 = p.getFloat("distortionK2", c.distortionK2);
        c.chromaticAberration = p.getFloat("chromaticAberration", c.chromaticAberration);
        c.lensScale = p.getFloat("lensScale", c.lensScale);
        c.distortionEnabled = p.getBoolean("distortionEnabled", c.distortionEnabled);
        c.timewarpEnabled = p.getBoolean("timewarpEnabled", c.timewarpEnabled);
        c.passthroughEnabled = p.getBoolean("passthroughEnabled", c.passthroughEnabled);
        c.passthroughOpacity = p.getFloat("passthroughOpacity", c.passthroughOpacity);
        c.showHandHud = p.getBoolean("showHandHud", c.showHandHud);
        c.homeTheme = p.getInt("homeTheme", c.homeTheme);

        c.streamWidth = p.getInt("streamWidth", c.streamWidth);
        c.streamHeight = p.getInt("streamHeight", c.streamHeight);
        c.targetFps = p.getInt("targetFps", c.targetFps);
        c.bitrateBps = p.getInt("bitrateBps", c.bitrateBps);
        c.codec = p.getInt("codec", c.codec);

        c.trackingMode = p.getInt("trackingMode", c.trackingMode);
        c.eyeHeightMeters = p.getFloat("eyeHeightMeters", c.eyeHeightMeters);
        c.vioSensitivity = p.getFloat("vioSensitivity", c.vioSensitivity);
        c.handSensitivity = p.getFloat("handSensitivity", c.handSensitivity);
        c.skinThreshold = p.getFloat("skinThreshold", c.skinThreshold);
        c.mirrorHands = p.getBoolean("mirrorHands", c.mirrorHands);
        c.trackingRateHz = p.getInt("trackingRateHz", c.trackingRateHz);
        return c;
    }

    public void save(Context ctx) {
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
                .putString("serverHost", serverHost)
                .putInt("controlPort", controlPort)
                .putInt("trackingPort", trackingPort)
                .putInt("videoPort", videoPort)
                .putFloat("ipdMeters", ipdMeters)
                .putFloat("fovDegrees", fovDegrees)
                .putFloat("distortionK1", distortionK1)
                .putFloat("distortionK2", distortionK2)
                .putFloat("chromaticAberration", chromaticAberration)
                .putFloat("lensScale", lensScale)
                .putBoolean("distortionEnabled", distortionEnabled)
                .putBoolean("timewarpEnabled", timewarpEnabled)
                .putBoolean("passthroughEnabled", passthroughEnabled)
                .putFloat("passthroughOpacity", passthroughOpacity)
                .putBoolean("showHandHud", showHandHud)
                .putInt("homeTheme", homeTheme)
                .putInt("streamWidth", streamWidth)
                .putInt("streamHeight", streamHeight)
                .putInt("targetFps", targetFps)
                .putInt("bitrateBps", bitrateBps)
                .putInt("codec", codec)
                .putInt("trackingMode", trackingMode)
                .putFloat("eyeHeightMeters", eyeHeightMeters)
                .putFloat("vioSensitivity", vioSensitivity)
                .putFloat("handSensitivity", handSensitivity)
                .putFloat("skinThreshold", skinThreshold)
                .putBoolean("mirrorHands", mirrorHands)
                .putInt("trackingRateHz", trackingRateHz)
                .apply();
    }

    public String codecName() {
        return codec == CODEC_HEVC ? "hevc" : "h264";
    }

    public String mimeType() {
        return codec == CODEC_HEVC ? "video/hevc" : "video/avc";
    }

    public void applyPreset(int preset) {
        if (preset == 0) { // Performance
            streamWidth = 1280;
            streamHeight = 720;
            targetFps = 60;
            bitrateBps = 6_000_000;
        } else if (preset == 1) { // Balanced
            streamWidth = 1920;
            streamHeight = 1080;
            targetFps = 60;
            bitrateBps = 12_000_000;
        } else { // Ultra
            streamWidth = 2560;
            streamHeight = 1440;
            targetFps = 90;
            bitrateBps = 22_000_000;
        }
    }
}
