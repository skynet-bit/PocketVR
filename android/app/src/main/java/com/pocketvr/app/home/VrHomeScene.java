package com.pocketvr.app.home;

import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.RectF;

import com.pocketvr.app.model.ControllerState;
import com.pocketvr.app.model.HeadPose;
import com.pocketvr.app.model.ServerInfo;
import com.pocketvr.app.model.TrackingSnapshot;
import com.pocketvr.app.model.VrConfig;

import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Locale;

/**
 * Meta Quest-style VR Home scene manager.
 *
 * Hosts 3 floating curved-layout frosted-glass spatial panels + a bottom universal dock:
 * - Center: PC Connection Hub (live LAN discovery, USB mode, stream presets, CONNECT!)
 * - Left:   Quick Settings (Virtual vs Mixed Reality toggle, MR opacity, environment themes,
 *           lens distortion toggle, recenter, reset panel layout)
 * - Right:  Status & Hand Gesture Guide (clock, battery, 6DoF/hand tracking status, how to move/scale)
 * - Dock:   Quest-style bottom bar for instant VR/MR toggle, panel toggles, recenter, and exit.
 *
 * Hand interactions:
 * - Point + Pinch/Fist on button   -> Click button (with optional haptic feedback)
 * - Pinch/Fist on Move Bar/Header  -> Smoothly move & re-anchor panel in 3D space
 * - Pinch/Fist on Corner Handle ↘  -> Scale panel (55%..185%)
 * - Two-Hand Pinch simultaneously  -> Classic VR two-hand scale + drag!
 */
public final class VrHomeScene {
    public interface ActionListener {
        void onConnectRequested();
        void onDisconnectRequested();
        void onSwitchRealityMode(boolean mixedReality);
        void onEnvironmentChanged(int theme);
        void onSelectHost(ServerInfo host);
        void onScanLan();
        void onUsbMode();
        void onPresetSelected(int presetIdx);
        void onToggleDistortion();
        void onRecenter();
        void onExitHome();
        void onHapticPulse();
    }

    public static final int THEME_HORIZON = 0;
    public static final int THEME_MIDNIGHT = 1;
    public static final int THEME_SOLAR = 2;

    private final VrConfig config;
    private final ActionListener listener;

    public final SpatialPanel panelCenter;
    public final SpatialPanel panelLeft;
    public final SpatialPanel panelRight;
    public final SpatialPanel panelDock;
    public final List<SpatialPanel> panels = new ArrayList<>();

    // Dynamic status mirrored from VrActivity
    private final List<ServerInfo> discoveredHosts = new ArrayList<>();
    private String connectionStatus = "Not Connected";
    private boolean isConnected = false;
    private long lastRttMs = -1L;
    private float renderFps = 0f;
    private float batteryPct = 100f;
    private boolean leftHandTracked = false;
    private boolean rightHandTracked = false;
    private int vioFeatures = 0;
    private String camStatus = "Starting...";
    private int camFrames = 0;
    private int skinPixels = 0;
    private long lastClockRefreshMs = 0L;
    private final SimpleDateFormat clockFmt = new SimpleDateFormat("HH:mm", Locale.getDefault());

    // Hand pointer rays for GL beam rendering: [0]=left, [1]=right
    public final boolean[] rayActive = new boolean[2];
    public final float[] rayOriginX = new float[2];
    public final float[] rayOriginY = new float[2];
    public final float[] rayOriginZ = new float[2];
    public final float[] rayEndX = new float[2];
    public final float[] rayEndY = new float[2];
    public final float[] rayEndZ = new float[2];
    public final boolean[] rayHit = new boolean[2];
    public final boolean[] rayPinching = new boolean[2];

    // Interaction state
    private final boolean[] prevPinch = new boolean[2];
    private final SpatialPanel.RayHit tmpHit = new SpatialPanel.RayHit();
    private final SpatialPanel.RayHit bestHit = new SpatialPanel.RayHit();
    private final float[] tmpVec = new float[3];

    // Active drag/scale state
    private SpatialPanel activePanel = null;
    private int activeHandIdx = -1;
    private int activeMode = SpatialPanel.HIT_NONE; // HIT_MOVE_BAR or HIT_SCALE_HANDLE
    private float grabDist = 1.6f;
    private float grabOffsetX, grabOffsetY, grabOffsetZ;
    private float scaleStartScale = 1f;
    private float scaleStartMetric = 1f;

    // Two-hand pinch-to-scale state
    private boolean twoHandScaling = false;
    private float twoHandStartDist = 0.25f;
    private float twoHandStartScale = 1f;
    private SpatialPanel twoHandTarget = null;

    // Gaze click support (when user taps screen without hands tracked)
    private SpatialPanel gazedPanel = null;
    private PanelButton gazedButton = null;

    private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);

    public VrHomeScene(VrConfig config, ActionListener listener) {
        this.config = config;
        this.listener = listener;

        float eyeY = config.eyeHeightMeters;

        panelCenter = new SpatialPanel(
                "connect", "SteamVR / PC Connect",
                700, 500, 1.08f, 0.77f,
                0.0f, eyeY - 0.02f, -1.55f, 0f, 1.0f, false);

        panelLeft = new SpatialPanel(
                "settings", "Quick Settings",
                520, 480, 0.78f, 0.72f,
                -1.02f, eyeY - 0.02f, -1.32f, 34f, 1.0f, false);

        panelRight = new SpatialPanel(
                "status", "Headset & Hands",
                480, 480, 0.72f, 0.72f,
                1.00f, eyeY - 0.02f, -1.34f, -34f, 1.0f, false);

        panelDock = new SpatialPanel(
                "dock", "",
                820, 118, 0.96f, 0.14f,
                0.0f, eyeY - 0.50f, -1.18f, 0f, 1.0f, true);

        panels.add(panelLeft);
        panels.add(panelCenter);
        panels.add(panelRight);
        panels.add(panelDock);

        rebuildButtons();
        redrawAllDirty();
    }

    public int accentColor() {
        if (config.passthroughEnabled) return 0xFF00E5FF;
        if (config.homeTheme == THEME_SOLAR) return 0xFFFF9F43;
        if (config.homeTheme == THEME_MIDNIGHT) return 0xFF8B5CF6;
        return 0xFF00E5FF;
    }

    public void setDiscoveredHosts(List<ServerInfo> hosts) {
        discoveredHosts.clear();
        discoveredHosts.addAll(hosts);
        rebuildCenterButtons();
        panelCenter.markDirty();
    }

    public void setConnectionStatus(String status, boolean connected, long rttMs) {
        if (!status.equals(connectionStatus) || connected != isConnected || rttMs != lastRttMs) {
            connectionStatus = status;
            isConnected = connected;
            lastRttMs = rttMs;
            rebuildCenterButtons();
            panelCenter.markDirty();
        }
    }

    public void resetPanelLayout() {
        float eyeY = config.eyeHeightMeters;
        panelCenter.posX = 0.0f; panelCenter.posY = eyeY - 0.02f; panelCenter.posZ = -1.55f;
        panelCenter.yawDeg = 0f; panelCenter.scale = 1.0f; panelCenter.visible = true;
        panelLeft.posX = -1.02f; panelLeft.posY = eyeY - 0.02f; panelLeft.posZ = -1.32f;
        panelLeft.yawDeg = 34f; panelLeft.scale = 1.0f; panelLeft.visible = true;
        panelRight.posX = 1.00f; panelRight.posY = eyeY - 0.02f; panelRight.posZ = -1.34f;
        panelRight.yawDeg = -34f; panelRight.scale = 1.0f; panelRight.visible = true;
        panelDock.posX = 0.0f; panelDock.posY = eyeY - 0.50f; panelDock.posZ = -1.18f;
        panelDock.yawDeg = 0f; panelDock.scale = 1.0f; panelDock.visible = true;
        for (SpatialPanel p : panels) p.markDirty();
    }

    public void markAllDirty() {
        for (SpatialPanel p : panels) p.markDirty();
    }

    public void rebuildButtons() {
        rebuildCenterButtons();
        rebuildLeftButtons();
        rebuildRightButtons();
        rebuildDockButtons();
    }

    private void rebuildCenterButtons() {
        List<PanelButton> b = panelCenter.buttons;
        b.clear();

        // Stream profile pills
        PanelButton p0 = new PanelButton("preset_0", "720p • 60Hz", 30, 126, 200, 56);
        p0.active = (config.streamWidth == 1280);
        PanelButton p1 = new PanelButton("preset_1", "1080p • 60Hz", 250, 126, 200, 56);
        p1.active = (config.streamWidth == 1920);
        PanelButton p2 = new PanelButton("preset_2", "1440p • 90Hz", 470, 126, 200, 56);
        p2.active = (config.streamWidth >= 2560);
        b.add(p0); b.add(p1); b.add(p2);

        // LAN Scan & USB Mode buttons
        b.add(new PanelButton("scan_lan", "Scan LAN", 30, 200, 200, 56));
        b.add(new PanelButton("usb_mode", "USB (127.0.0.1)", 250, 200, 210, 56));
        PanelButton modeBtn = new PanelButton("toggle_mode_inline",
                config.passthroughEnabled ? "MR: ON" : "VR Mode", 480, 200, 190, 56);
        modeBtn.accentMr = true;
        modeBtn.active = config.passthroughEnabled;
        b.add(modeBtn);

        // Up to 2 discovered PC cards
        int y = 276;
        for (int i = 0; i < Math.min(2, discoveredHosts.size()); i++) {
            ServerInfo s = discoveredHosts.get(i);
            PanelButton hb = new PanelButton("host_" + i,
                    s.name + (s.steamVrReady ? " [SteamVR]" : " [PC]"), 30, y, 640, 48);
            hb.sublabel = s.host;
            hb.active = s.host.equals(config.serverHost);
            hb.tag = i;
            b.add(hb);
            y += 56;
        }

        // Big primary CONNECT / DISCONNECT button
        PanelButton conn = new PanelButton(
                isConnected ? "disconnect" : "connect",
                isConnected ? "DISCONNECT PC" : "CONNECT TO PC",
                30, 392, 640, 62);
        conn.primary = !isConnected;
        conn.active = isConnected;
        b.add(conn);
    }

    private void rebuildLeftButtons() {
        List<PanelButton> b = panelLeft.buttons;
        b.clear();

        // Big VR vs Mixed Reality segmented switcher
        PanelButton vrBtn = new PanelButton("mode_vr", "VIRTUAL (VR)", 26, 86, 224, 66);
        vrBtn.active = !config.passthroughEnabled;
        vrBtn.primary = !config.passthroughEnabled;
        b.add(vrBtn);

        PanelButton mrBtn = new PanelButton("mode_mr", "MIXED (MR)", 270, 86, 224, 66);
        mrBtn.active = config.passthroughEnabled;
        mrBtn.accentMr = true;
        b.add(mrBtn);

        // Environment theme selector
        PanelButton t0 = new PanelButton("theme_0", "Horizon", 26, 188, 148, 52);
        t0.active = (config.homeTheme == THEME_HORIZON);
        PanelButton t1 = new PanelButton("theme_1", "Midnight", 186, 188, 148, 52);
        t1.active = (config.homeTheme == THEME_MIDNIGHT);
        PanelButton t2 = new PanelButton("theme_2", "Solar", 346, 188, 148, 52);
        t2.active = (config.homeTheme == THEME_SOLAR);
        b.add(t0); b.add(t1); b.add(t2);

        // MR Opacity +/-
        b.add(new PanelButton("mr_dim", "MR Dim -", 26, 276, 224, 52));
        b.add(new PanelButton("mr_bright", "MR Clear +", 270, 276, 224, 52));

        // Lens & Layout actions
        PanelButton lens = new PanelButton("toggle_lens",
                config.distortionEnabled ? "Lens: ON" : "Lens: OFF", 26, 346, 224, 50);
        lens.active = config.distortionEnabled;
        b.add(lens);
        b.add(new PanelButton("recenter", "Recenter", 270, 346, 224, 50));
        b.add(new PanelButton("reset_ui", "Reset Panel Layout", 26, 408, 468, 40));
    }

    private void rebuildRightButtons() {
        List<PanelButton> b = panelRight.buttons;
        b.clear();
        b.add(new PanelButton("hide_right", "Hide", 346, 396, 108, 44));
    }

    private void rebuildDockButtons() {
        List<PanelButton> b = panelDock.buttons;
        b.clear();

        PanelButton vrMr = new PanelButton("toggle_mr",
                config.passthroughEnabled ? "MR" : "VR", 22, 22, 132, 72);
        vrMr.active = true;
        vrMr.accentMr = config.passthroughEnabled;
        b.add(vrMr);

        PanelButton pc = new PanelButton("toggle_center", "PC Link", 170, 22, 148, 72);
        pc.active = panelCenter.visible;
        b.add(pc);

        PanelButton set = new PanelButton("toggle_left", "Settings", 334, 22, 148, 72);
        set.active = panelLeft.visible;
        b.add(set);

        PanelButton stat = new PanelButton("toggle_right", "Status", 498, 22, 140, 72);
        stat.active = panelRight.visible;
        b.add(stat);

        b.add(new PanelButton("exit", "Exit", 654, 22, 144, 72));
    }

    /**
     * Update hand raycasts, hover highlights, button clicks, moving, and scaling every frame.
     */
    public void update(TrackingSnapshot snap, float currentRenderFps) {
        this.renderFps = currentRenderFps;
        this.batteryPct = snap.batteryPct;
        this.leftHandTracked = snap.left.tracked;
        this.rightHandTracked = snap.right.tracked;
        this.vioFeatures = snap.vioFeatureCount;

        long now = System.currentTimeMillis();
        if (now - lastClockRefreshMs > 1000L) {
            lastClockRefreshMs = now;
            panelRight.markDirty();
        }

        // Reset hover state
        for (SpatialPanel p : panels) p.clearInteraction();

        HeadPose head = snap.head;
        boolean[] pinching = new boolean[]{
                snap.left.tracked && (snap.left.trigger > 0.60f || snap.left.grip > 0.65f
                        || snap.left.gesture == ControllerState.GESTURE_PINCH_INDEX
                        || snap.left.gesture == ControllerState.GESTURE_FIST),
                snap.right.tracked && (snap.right.trigger > 0.60f || snap.right.grip > 0.65f
                        || snap.right.gesture == ControllerState.GESTURE_PINCH_INDEX
                        || snap.right.gesture == ControllerState.GESTURE_FIST)
        };

        // Compute world rays for Left (0) & Right (1) hands
        for (int i = 0; i < 2; i++) {
            ControllerState hand = (i == 0) ? snap.left : snap.right;
            rayActive[i] = hand.tracked;
            rayPinching[i] = pinching[i];
            rayHit[i] = false;
            if (!hand.tracked) continue;

            // Anchor ray origin comfortably slightly in front/below eye to mimic Quest hand rays
            float ox = head.px + (hand.px - head.px) * 0.75f;
            float oy = head.py + (hand.py - head.py) * 0.75f - 0.02f;
            float oz = head.pz + (hand.pz - head.pz) * 0.75f;

            // Aim ray from head shoulder pivot through tracked hand position into room
            float dx = hand.px - head.px;
            float dy = hand.py - (head.py - 0.08f);
            float dz = hand.pz - head.pz;
            float len = (float) Math.sqrt(dx * dx + dy * dy + dz * dz);
            if (len < 1e-4f) {
                head.rotateVector(0f, 0f, -1f, tmpVec);
                dx = tmpVec[0]; dy = tmpVec[1]; dz = tmpVec[2];
            } else {
                dx /= len; dy /= len; dz /= len;
            }

            rayOriginX[i] = ox;
            rayOriginY[i] = oy;
            rayOriginZ[i] = oz;
            rayEndX[i] = ox + dx * 2.4f;
            rayEndY[i] = oy + dy * 2.4f;
            rayEndZ[i] = oz + dz * 2.4f;
        }

        // Check Two-Hand Pinch-to-Scale (Meta Quest signature gesture!)
        if (pinching[0] && pinching[1]) {
            float dx = snap.right.px - snap.left.px;
            float dy = snap.right.py - snap.left.py;
            float dz = snap.right.pz - snap.left.pz;
            float handsDist = (float) Math.sqrt(dx * dx + dy * dy + dz * dz);

            if (!twoHandScaling) {
                // Find panel currently hovered or closest center panel
                SpatialPanel target = activePanel != null ? activePanel : findBestHoveredPanel(snap);
                if (target != null && handsDist > 0.05f) {
                    twoHandScaling = true;
                    twoHandTarget = target;
                    twoHandStartDist = handsDist;
                    twoHandStartScale = target.scale;
                    target.grabbedScale = true;
                    target.markDirty();
                    if (listener != null) listener.onHapticPulse();
                }
            } else if (twoHandTarget != null) {
                float ratio = handsDist / Math.max(0.05f, twoHandStartDist);
                twoHandTarget.clampScale(twoHandStartScale * ratio);
                twoHandTarget.grabbedScale = true;
                twoHandTarget.markDirty();
            }

            prevPinch[0] = true;
            prevPinch[1] = true;
            redrawAllDirty();
            return;
        } else if (twoHandScaling) {
            if (twoHandTarget != null) {
                twoHandTarget.grabbedScale = false;
                twoHandTarget.markDirty();
            }
            twoHandScaling = false;
            twoHandTarget = null;
        }

        // Continue active single-hand Move or Corner Scale drag
        if (activePanel != null && activeHandIdx >= 0) {
            if (!pinching[activeHandIdx] || !rayActive[activeHandIdx]) {
                activePanel.grabbedMove = false;
                activePanel.grabbedScale = false;
                activePanel.markDirty();
                activePanel = null;
                activeHandIdx = -1;
                activeMode = SpatialPanel.HIT_NONE;
            } else {
                float ox = rayOriginX[activeHandIdx], oy = rayOriginY[activeHandIdx], oz = rayOriginZ[activeHandIdx];
                float dx = rayEndX[activeHandIdx] - ox, dy = rayEndY[activeHandIdx] - oy, dz = rayEndZ[activeHandIdx] - oz;
                float rlen = (float) Math.sqrt(dx * dx + dy * dy + dz * dz);
                if (rlen > 1e-4f) { dx /= rlen; dy /= rlen; dz /= rlen; }

                if (activeMode == SpatialPanel.HIT_MOVE_BAR) {
                    float tx = ox + dx * grabDist + grabOffsetX;
                    float ty = oy + dy * grabDist + grabOffsetY;
                    float tz = oz + dz * grabDist + grabOffsetZ;
                    // Smooth follow + gentle face-user billboard
                    activePanel.posX += (tx - activePanel.posX) * 0.35f;
                    activePanel.posY += (ty - activePanel.posY) * 0.35f;
                    activePanel.posZ += (tz - activePanel.posZ) * 0.35f;
                    activePanel.posY = clamp(activePanel.posY, head.py - 0.85f, head.py + 0.75f);
                    activePanel.faceUser(head.px, head.pz);
                    activePanel.grabbedMove = true;
                    activePanel.markDirty();
                    rayHit[activeHandIdx] = true;
                    rayEndX[activeHandIdx] = activePanel.posX;
                    rayEndY[activeHandIdx] = activePanel.posY;
                    rayEndZ[activeHandIdx] = activePanel.posZ;
                } else if (activeMode == SpatialPanel.HIT_SCALE_HANDLE) {
                    float wx = ox + dx * grabDist;
                    float wy = oy + dy * grabDist;
                    float wz = oz + dz * grabDist;
                    float distFromCenter = (float) Math.sqrt(
                            (wx - activePanel.posX) * (wx - activePanel.posX)
                                    + (wy - activePanel.posY) * (wy - activePanel.posY)
                                    + (wz - activePanel.posZ) * (wz - activePanel.posZ));
                    float ratio = distFromCenter / Math.max(0.12f, scaleStartMetric);
                    activePanel.clampScale(scaleStartScale * ratio);
                    activePanel.grabbedScale = true;
                    activePanel.markDirty();
                    rayHit[activeHandIdx] = true;
                    rayEndX[activeHandIdx] = wx;
                    rayEndY[activeHandIdx] = wy;
                    rayEndZ[activeHandIdx] = wz;
                }
            }
        }

        // Raycast both hands against all panels
        for (int i = 0; i < 2; i++) {
            if (!rayActive[i]) {
                prevPinch[i] = false;
                continue;
            }
            if (activePanel != null && activeHandIdx == i) {
                prevPinch[i] = pinching[i];
                continue;
            }

            float ox = rayOriginX[i], oy = rayOriginY[i], oz = rayOriginZ[i];
            float dx = rayEndX[i] - ox, dy = rayEndY[i] - oy, dz = rayEndZ[i] - oz;
            float rlen = (float) Math.sqrt(dx * dx + dy * dy + dz * dz);
            if (rlen > 1e-4f) { dx /= rlen; dy /= rlen; dz /= rlen; }

            SpatialPanel hitPanel = findClosestHit(ox, oy, oz, dx, dy, dz, bestHit);
            if (hitPanel != null) {
                rayHit[i] = true;
                rayEndX[i] = bestHit.wx;
                rayEndY[i] = bestHit.wy;
                rayEndZ[i] = bestHit.wz;

                hitPanel.hovered = true;
                hitPanel.hoverMoveBar = (bestHit.hitZone == SpatialPanel.HIT_MOVE_BAR);
                hitPanel.hoverScaleHandle = (bestHit.hitZone == SpatialPanel.HIT_SCALE_HANDLE);
                hitPanel.hoveredButtonId = (bestHit.button != null) ? bestHit.button.id : null;
                hitPanel.markDirty();

                boolean risingEdge = pinching[i] && !prevPinch[i];
                if (risingEdge) {
                    if (bestHit.hitZone == SpatialPanel.HIT_BUTTON && bestHit.button != null) {
                        handleButtonClick(bestHit.button);
                        if (listener != null) listener.onHapticPulse();
                    } else if (bestHit.hitZone == SpatialPanel.HIT_MOVE_BAR && activePanel == null) {
                        activePanel = hitPanel;
                        activeHandIdx = i;
                        activeMode = SpatialPanel.HIT_MOVE_BAR;
                        grabDist = bestHit.distance;
                        grabOffsetX = hitPanel.posX - bestHit.wx;
                        grabOffsetY = hitPanel.posY - bestHit.wy;
                        grabOffsetZ = hitPanel.posZ - bestHit.wz;
                        hitPanel.grabbedMove = true;
                        hitPanel.markDirty();
                        if (listener != null) listener.onHapticPulse();
                    } else if (bestHit.hitZone == SpatialPanel.HIT_SCALE_HANDLE && activePanel == null) {
                        activePanel = hitPanel;
                        activeHandIdx = i;
                        activeMode = SpatialPanel.HIT_SCALE_HANDLE;
                        grabDist = bestHit.distance;
                        scaleStartScale = hitPanel.scale;
                        scaleStartMetric = (float) Math.sqrt(
                                (bestHit.wx - hitPanel.posX) * (bestHit.wx - hitPanel.posX)
                                        + (bestHit.wy - hitPanel.posY) * (bestHit.wy - hitPanel.posY)
                                        + (bestHit.wz - hitPanel.posZ) * (bestHit.wz - hitPanel.posZ));
                        hitPanel.grabbedScale = true;
                        hitPanel.markDirty();
                        if (listener != null) listener.onHapticPulse();
                    }
                }
            }
            prevPinch[i] = pinching[i];
        }

        // Also perform center head gaze raycast as fallback when no hands are tracked
        gazedPanel = null;
        gazedButton = null;
        if (!rayActive[0] && !rayActive[1]) {
            head.rotateVector(0f, 0f, -1f, tmpVec);
            SpatialPanel gp = findClosestHit(head.px, head.py, head.pz, tmpVec[0], tmpVec[1], tmpVec[2], bestHit);
            if (gp != null) {
                gazedPanel = gp;
                gazedButton = bestHit.button;
                gp.hovered = true;
                gp.hoveredButtonId = bestHit.button != null ? bestHit.button.id : null;
                gp.markDirty();
            }
        }

        redrawAllDirty();
    }

    /** Triggered by single-tap on screen when using gaze fallback (phone held in hand). */
    public boolean triggerGazeClick() {
        if (gazedButton != null) {
            handleButtonClick(gazedButton);
            if (listener != null) listener.onHapticPulse();
            return true;
        }
        return false;
    }

    private SpatialPanel findBestHoveredPanel(TrackingSnapshot snap) {
        for (int i = 0; i < 2; i++) {
            if (!rayActive[i]) continue;
            float ox = rayOriginX[i], oy = rayOriginY[i], oz = rayOriginZ[i];
            float dx = rayEndX[i] - ox, dy = rayEndY[i] - oy, dz = rayEndZ[i] - oz;
            float l = (float) Math.sqrt(dx * dx + dy * dy + dz * dz);
            if (l > 1e-4f) {
                SpatialPanel p = findClosestHit(ox, oy, oz, dx / l, dy / l, dz / l, bestHit);
                if (p != null) return p;
            }
        }
        return panelCenter.visible ? panelCenter : null;
    }

    private SpatialPanel findClosestHit(
            float ox, float oy, float oz,
            float dx, float dy, float dz,
            SpatialPanel.RayHit outBest) {
        SpatialPanel best = null;
        float bestDist = Float.MAX_VALUE;
        for (int i = 0; i < panels.size(); i++) {
            SpatialPanel p = panels.get(i);
            if (p.intersectRay(ox, oy, oz, dx, dy, dz, tmpHit)) {
                if (tmpHit.distance < bestDist) {
                    bestDist = tmpHit.distance;
                    best = p;
                    outBest.distance = tmpHit.distance;
                    outBest.u = tmpHit.u;
                    outBest.v = tmpHit.v;
                    outBest.px = tmpHit.px;
                    outBest.py = tmpHit.py;
                    outBest.wx = tmpHit.wx;
                    outBest.wy = tmpHit.wy;
                    outBest.wz = tmpHit.wz;
                    outBest.hitZone = tmpHit.hitZone;
                    outBest.button = tmpHit.button;
                }
            }
        }
        return best;
    }

    private void handleButtonClick(PanelButton b) {
        String id = b.id;
        if ("connect".equals(id)) {
            if (listener != null) listener.onConnectRequested();
        } else if ("disconnect".equals(id)) {
            if (listener != null) listener.onDisconnectRequested();
        } else if ("scan_lan".equals(id)) {
            if (listener != null) listener.onScanLan();
        } else if ("usb_mode".equals(id)) {
            if (listener != null) listener.onUsbMode();
            rebuildCenterButtons();
            panelCenter.markDirty();
        } else if (id.startsWith("preset_")) {
            int idx = Integer.parseInt(id.substring(7));
            if (listener != null) listener.onPresetSelected(idx);
            rebuildCenterButtons();
            panelCenter.markDirty();
        } else if (id.startsWith("host_")) {
            if (b.tag >= 0 && b.tag < discoveredHosts.size() && listener != null) {
                listener.onSelectHost(discoveredHosts.get(b.tag));
            }
            rebuildCenterButtons();
            panelCenter.markDirty();
        } else if ("mode_vr".equals(id)) {
            if (listener != null) listener.onSwitchRealityMode(false);
            rebuildButtons(); markAllDirty();
        } else if ("mode_mr".equals(id)) {
            if (listener != null) listener.onSwitchRealityMode(true);
            rebuildButtons(); markAllDirty();
        } else if ("toggle_mr".equals(id) || "toggle_mode_inline".equals(id)) {
            if (listener != null) listener.onSwitchRealityMode(!config.passthroughEnabled);
            rebuildButtons(); markAllDirty();
        } else if (id.startsWith("theme_")) {
            int t = Integer.parseInt(id.substring(6));
            if (listener != null) listener.onEnvironmentChanged(t);
            rebuildLeftButtons();
            markAllDirty();
        } else if ("mr_dim".equals(id)) {
            config.passthroughOpacity = clamp(config.passthroughOpacity - 0.15f, 0.15f, 1.0f);
            panelLeft.markDirty();
        } else if ("mr_bright".equals(id)) {
            config.passthroughOpacity = clamp(config.passthroughOpacity + 0.15f, 0.15f, 1.0f);
            panelLeft.markDirty();
        } else if ("toggle_lens".equals(id)) {
            if (listener != null) listener.onToggleDistortion();
            rebuildLeftButtons();
            panelLeft.markDirty();
        } else if ("recenter".equals(id)) {
            if (listener != null) listener.onRecenter();
        } else if ("reset_ui".equals(id)) {
            resetPanelLayout();
        } else if ("toggle_center".equals(id)) {
            panelCenter.visible = !panelCenter.visible;
            rebuildDockButtons(); panelDock.markDirty();
        } else if ("toggle_left".equals(id)) {
            panelLeft.visible = !panelLeft.visible;
            rebuildDockButtons(); panelDock.markDirty();
        } else if ("toggle_right".equals(id) || "hide_right".equals(id)) {
            panelRight.visible = !panelRight.visible;
            rebuildDockButtons(); panelDock.markDirty();
        } else if ("exit".equals(id)) {
            if (listener != null) listener.onExitHome();
        }
    }

    public void redrawAllDirty() {
        int acc = accentColor();
        if (panelCenter.dirty) drawCenterPanel(acc);
        if (panelLeft.dirty) drawLeftPanel(acc);
        if (panelRight.dirty) drawRightPanel(acc);
        if (panelDock.dirty) drawDockPanel(acc);
    }

    private void drawCenterPanel(int acc) {
        Canvas c = panelCenter.canvas;
        panelCenter.drawGlassChrome(c, paint, config.passthroughEnabled, acc);

        // Status subtitle line
        paint.reset();
        paint.setAntiAlias(true);
        paint.setTextSize(20f);
        paint.setColor(isConnected ? 0xFF10B981 : acc);
        String rtt = lastRttMs >= 0 ? (" • " + lastRttMs + "ms") : "";
        c.drawText("Target: " + config.serverHost + "  |  " + connectionStatus + rtt, 30f, 82f, paint);

        paint.setTextSize(17f);
        paint.setColor(0xFF94A3B8);
        c.drawText("STREAM PROFILE", 30f, 114f, paint);

        if (discoveredHosts.isEmpty()) {
            paint.setColor(0xFF64748B);
            paint.setTextSize(18f);
            c.drawText("Listening for PC server on UDP 9944… (or tap USB / CONNECT)", 34f, 326f, paint);
        }

        for (PanelButton b : panelCenter.buttons) {
            drawButton(c, b, b.id.equals(panelCenter.hoveredButtonId), acc);
        }
    }

    private void drawLeftPanel(int acc) {
        Canvas c = panelLeft.canvas;
        panelLeft.drawGlassChrome(c, paint, config.passthroughEnabled, acc);

        paint.reset();
        paint.setAntiAlias(true);
        paint.setTextSize(16f);
        paint.setColor(0xFF94A3B8);
        c.drawText("REALITY MODE", 26f, 76f, paint);
        c.drawText("VIRTUAL ENVIRONMENT THEME", 26f, 178f, paint);
        c.drawText(String.format(Locale.US, "MR PASSTHROUGH: %.0f%%", config.passthroughOpacity * 100f),
                26f, 266f, paint);

        for (PanelButton b : panelLeft.buttons) {
            drawButton(c, b, b.id.equals(panelLeft.hoveredButtonId), acc);
        }
    }

    private void drawRightPanel(int acc) {
        Canvas c = panelRight.canvas;
        panelRight.drawGlassChrome(c, paint, config.passthroughEnabled, acc);

        paint.reset();
        paint.setAntiAlias(true);
        // Large Quest-style clock
        paint.setTextSize(68f);
        paint.setFakeBoldText(true);
        paint.setColor(0xFFF3F6FC);
        c.drawText(clockFmt.format(new Date()), 28f, 134f, paint);

        paint.setFakeBoldText(false);
        paint.setTextSize(22f);
        paint.setColor(acc);
        c.drawText(config.passthroughEnabled ? "MIXED REALITY ACTIVE" : "VIRTUAL HOME ACTIVE", 30f, 170f, paint);

        // Status chips
        paint.setColor(0xFFCBD5E1);
        paint.setTextSize(19f);
        c.drawText(String.format(Locale.US, "Battery: %.0f%%   •   %.0f FPS", batteryPct, renderFps), 30f, 208f, paint);
        c.drawText(String.format(Locale.US, "Hands: L=%s  R=%s  (%d px)",
                leftHandTracked ? "ON" : "--", rightHandTracked ? "ON" : "--", skinPixels), 30f, 238f, paint);
        c.drawText(String.format(Locale.US, "CAM: %s (%df) • VIO %d",
                camStatus, camFrames, vioFeatures), 30f, 268f, paint);

        // Gesture Guide card
        paint.setColor(0x331E293B);
        c.drawRoundRect(new RectF(24, 290, 456, 444), 18f, 18f, paint);
        paint.setColor(0xFFF3F6FC);
        paint.setTextSize(17f);
        c.drawText("• Pinch Button: Click / Select", 40f, 324f, paint);
        c.drawText("• Grab Bottom Pill / Header: Move", 40f, 354f, paint);
        c.drawText("• Grab Corner ↘ or 2-Hand Pinch: Scale", 40f, 384f, paint);
        c.drawText("• Vol− Recenter  |  Vol+ VR/MR", 40f, 414f, paint);

        for (PanelButton b : panelRight.buttons) {
            drawButton(c, b, b.id.equals(panelRight.hoveredButtonId), acc);
        }
    }

    private void drawDockPanel(int acc) {
        Canvas c = panelDock.canvas;
        panelDock.drawGlassChrome(c, paint, config.passthroughEnabled, acc);
        for (PanelButton b : panelDock.buttons) {
            drawButton(c, b, b.id.equals(panelDock.hoveredButtonId), acc);
        }
    }

    private void drawButton(Canvas c, PanelButton b, boolean isHovered, int acc) {
        RectF r = new RectF(b.x, b.y, b.x + b.w, b.y + b.h);
        float rad = Math.min(24f, b.h * 0.42f);

        paint.reset();
        paint.setAntiAlias(true);
        paint.setStyle(Paint.Style.FILL);
        if (b.primary) {
            paint.setColor(isHovered ? 0xFF42F0FF : acc);
        } else if (b.accentMr && b.active) {
            paint.setColor(isHovered ? 0xFF34D399 : 0xFF10B981);
        } else if (b.active) {
            paint.setColor(isHovered ? 0x5500E5FF : 0x3800E5FF);
        } else {
            paint.setColor(isHovered ? 0x443B4C6D : 0xAA1B263B);
        }
        c.drawRoundRect(r, rad, rad, paint);

        // Crisp border
        paint.setStyle(Paint.Style.STROKE);
        paint.setStrokeWidth(isHovered ? 3.5f : 1.8f);
        paint.setColor(isHovered ? 0xFFFFFFFF : (b.active ? acc : 0x4494A3B8));
        c.drawRoundRect(r, rad, rad, paint);

        // Label
        paint.setStyle(Paint.Style.FILL);
        paint.setColor((b.primary || (b.accentMr && b.active)) ? 0xFF06121E : 0xFFF3F6FC);
        paint.setFakeBoldText(b.primary || b.active);
        paint.setTextSize(b.sublabel != null ? 20f : (b.h >= 60 ? 22f : 19f));
        float tw = paint.measureText(b.label);
        float textY = b.sublabel != null
                ? (r.top + r.height() * 0.46f)
                : (r.centerY() + paint.getTextSize() * 0.34f);
        c.drawText(b.label, r.centerX() - tw * 0.5f, textY, paint);

        if (b.sublabel != null) {
            paint.setFakeBoldText(false);
            paint.setTextSize(15f);
            paint.setColor(0xFF94A3B8);
            float sw = paint.measureText(b.sublabel);
            c.drawText(b.sublabel, r.centerX() - sw * 0.5f, r.bottom - 8f, paint);
        }
    }

    public void release() {
        for (SpatialPanel p : panels) p.release();
    }

    private static float clamp(float v, float min, float max) {
        return v < min ? min : (v > max ? max : v);
    }
}
