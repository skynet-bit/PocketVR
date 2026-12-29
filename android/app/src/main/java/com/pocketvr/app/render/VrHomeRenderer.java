package com.pocketvr.app.render;

import android.opengl.GLES11Ext;
import android.opengl.GLES30;
import android.opengl.Matrix;
import android.util.Log;

import com.pocketvr.app.home.SpatialPanel;
import com.pocketvr.app.home.VrHomeScene;
import com.pocketvr.app.model.HeadPose;
import com.pocketvr.app.model.TrackingSnapshot;
import com.pocketvr.app.model.VrConfig;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.FloatBuffer;

/**
 * Renders the Meta Quest-style 3D VR/MR Home into per-eye offscreen FBOs with real stereoscopic
 * IPD parallax, guaranteed MR camera passthrough (SurfaceTexture matrix + RGBA fallback),
 * floating frosted-glass UI panels, articulated 3D virtual hands, and barrel distortion blit.
 */
public final class VrHomeRenderer {
    private static final String TAG = "VrHomeRenderer";

    private int envProg, panelProg, handProg, lineProg, blitProg;
    private int quad2dVao, panelQuadVao, lineVao, lineVbo;
    private final VirtualHandRenderer handRenderer = new VirtualHandRenderer();

    // Offscreen per-eye FBOs (left=0, right=1)
    private final int[] fbo = new int[2];
    private final int[] fboTex = new int[2];
    private final int[] fboDepth = new int[2];
    private int fboW = 0, fboH = 0;

    // Uniform locations
    private int envInvProj, envCamRot, envCamTex, envCamRgbaTex, envCamTexMatrix;
    private int envUseRgbaFallback, envCameraReady, envPassthrough, envAlpha, envTheme, envTime, envCamPos;
    private int panelMvp, panelTex;
    private int lineVp, lineColor, linePointSize;
    private int blitEyeTex, blitDistOn, blitK1, blitK2, blitCA, blitScale, blitOffset, blitIsRight;

    // Scratch matrices
    private final float[] proj = new float[16];
    private final float[] invProj = new float[16];
    private final float[] view = new float[16];
    private final float[] vp = new float[16];
    private final float[] model = new float[16];
    private final float[] mvp = new float[16];
    private final float[] rotMat4 = new float[16];
    private final float[] rotMat3 = new float[9];
    private final float[] forward = new float[3];
    private final float[] upVec = new float[3];
    private final float[] eyeRight = new float[3];
    private final float[] lineVerts = new float[6];
    private final FloatBuffer lineBuf;
    private final long startTimeNs = System.nanoTime();

    public VrHomeRenderer() {
        lineBuf = ByteBuffer.allocateDirect(6 * 4).order(ByteOrder.nativeOrder()).asFloatBuffer();
    }

    public void initGl() {
        envProg = buildProgram(HomeShaders.ENV_VERTEX, HomeShaders.ENV_FRAGMENT);
        panelProg = buildProgram(HomeShaders.PANEL_VERTEX, HomeShaders.PANEL_FRAGMENT);
        handProg = buildProgram(HomeShaders.HAND_VERTEX, HomeShaders.HAND_FRAGMENT);
        lineProg = buildProgram(HomeShaders.LINE_VERTEX, HomeShaders.LINE_FRAGMENT);
        blitProg = buildProgram(HomeShaders.BLIT_VERTEX, HomeShaders.BLIT_FRAGMENT);

        handRenderer.initGl(handProg);

        envInvProj = GLES30.glGetUniformLocation(envProg, "uInvProj");
        envCamRot = GLES30.glGetUniformLocation(envProg, "uCamRotWorld");
        envCamTex = GLES30.glGetUniformLocation(envProg, "uCameraTex");
        envCamRgbaTex = GLES30.glGetUniformLocation(envProg, "uCameraRgbaTex");
        envCamTexMatrix = GLES30.glGetUniformLocation(envProg, "uCamTexMatrix");
        envUseRgbaFallback = GLES30.glGetUniformLocation(envProg, "uUseRgbaFallback");
        envCameraReady = GLES30.glGetUniformLocation(envProg, "uCameraReady");
        envPassthrough = GLES30.glGetUniformLocation(envProg, "uPassthroughOn");
        envAlpha = GLES30.glGetUniformLocation(envProg, "uPassthroughAlpha");
        envTheme = GLES30.glGetUniformLocation(envProg, "uTheme");
        envTime = GLES30.glGetUniformLocation(envProg, "uTime");
        envCamPos = GLES30.glGetUniformLocation(envProg, "uCamPos");

        panelMvp = GLES30.glGetUniformLocation(panelProg, "uMvp");
        panelTex = GLES30.glGetUniformLocation(panelProg, "uTex");

        lineVp = GLES30.glGetUniformLocation(lineProg, "uVp");
        lineColor = GLES30.glGetUniformLocation(lineProg, "uColor");
        linePointSize = GLES30.glGetUniformLocation(lineProg, "uPointSize");

        blitEyeTex = GLES30.glGetUniformLocation(blitProg, "uEyeTex");
        blitDistOn = GLES30.glGetUniformLocation(blitProg, "uDistortionOn");
        blitK1 = GLES30.glGetUniformLocation(blitProg, "uK1");
        blitK2 = GLES30.glGetUniformLocation(blitProg, "uK2");
        blitCA = GLES30.glGetUniformLocation(blitProg, "uChromatic");
        blitScale = GLES30.glGetUniformLocation(blitProg, "uScale");
        blitOffset = GLES30.glGetUniformLocation(blitProg, "uLensCenterOffset");
        blitIsRight = GLES30.glGetUniformLocation(blitProg, "uIsRightEye");

        setupQuad2d();
        setupPanelQuad();
        setupLineVao();
    }

    public void renderStereo(
            int screenW, int screenH,
            int cameraOesTexId,
            int cameraRgbaTexId,
            float[] camTexMatrix,
            boolean useRgbaFallback,
            boolean cameraReady,
            VrConfig config,
            TrackingSnapshot snap,
            VrHomeScene scene) {
        int halfW = Math.max(1, screenW / 2);
        ensureFbos(halfW, screenH);

        HeadPose head = snap.head;
        float aspect = (float) halfW / Math.max(1, screenH);
        float fovY = Math.max(55f, Math.min(105f, config.fovDegrees * 0.85f));
        Matrix.perspectiveM(proj, 0, fovY, aspect, 0.06f, 120f);
        Matrix.invertM(invProj, 0, proj, 0);

        quatToMat4(head.qx, head.qy, head.qz, head.qw, rotMat4);
        rotMat3[0] = rotMat4[0]; rotMat3[1] = rotMat4[1]; rotMat3[2] = rotMat4[2];
        rotMat3[3] = rotMat4[4]; rotMat3[4] = rotMat4[5]; rotMat3[5] = rotMat4[6];
        rotMat3[6] = rotMat4[8]; rotMat3[7] = rotMat4[9]; rotMat3[8] = rotMat4[10];

        head.rotateVector(0f, 0f, -1f, forward);
        head.rotateVector(0f, 1f, 0f, upVec);
        head.rotateVector(1f, 0f, 0f, eyeRight);

        float timeSec = (System.nanoTime() - startTimeNs) * 1e-9f;
        float halfIpd = config.ipdMeters * 0.5f;

        // Upload dirty panel textures once before both eyes
        for (int i = 0; i < scene.panels.size(); i++) {
            SpatialPanel p = scene.panels.get(i);
            if (p.visible) p.ensureGlTexture();
        }

        // Pass 1: Render Left & Right eyes into offscreen FBOs
        for (int eye = 0; eye < 2; eye++) {
            float sign = (eye == 0) ? -1f : 1f;
            float ex = head.px + eyeRight[0] * halfIpd * sign;
            float ey = head.py + eyeRight[1] * halfIpd * sign;
            float ez = head.pz + eyeRight[2] * halfIpd * sign;

            Matrix.setLookAtM(view, 0,
                    ex, ey, ez,
                    ex + forward[0], ey + forward[1], ez + forward[2],
                    upVec[0], upVec[1], upVec[2]);
            Matrix.multiplyMM(vp, 0, proj, 0, view, 0);

            GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, fbo[eye]);
            GLES30.glViewport(0, 0, fboW, fboH);
            GLES30.glClearColor(0f, 0f, 0f, 1f);
            GLES30.glClear(GLES30.GL_COLOR_BUFFER_BIT | GLES30.GL_DEPTH_BUFFER_BIT);

            // 1a. Sky dome / MR passthrough (OES SurfaceTexture or RGBA CPU fallback)
            GLES30.glDisable(GLES30.GL_DEPTH_TEST);
            GLES30.glDisable(GLES30.GL_BLEND);
            GLES30.glUseProgram(envProg);

            GLES30.glActiveTexture(GLES30.GL_TEXTURE0);
            GLES30.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, cameraOesTexId);
            GLES30.glUniform1i(envCamTex, 0);

            GLES30.glActiveTexture(GLES30.GL_TEXTURE1);
            GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, cameraRgbaTexId);
            GLES30.glUniform1i(envCamRgbaTex, 1);

            GLES30.glUniformMatrix4fv(envCamTexMatrix, 1, false, camTexMatrix, 0);
            GLES30.glUniform1i(envUseRgbaFallback, useRgbaFallback ? 1 : 0);
            GLES30.glUniform1i(envCameraReady, cameraReady ? 1 : 0);
            GLES30.glUniformMatrix4fv(envInvProj, 1, false, invProj, 0);
            GLES30.glUniformMatrix3fv(envCamRot, 1, false, rotMat3, 0);
            GLES30.glUniform1i(envPassthrough, config.passthroughEnabled ? 1 : 0);
            GLES30.glUniform1f(envAlpha, config.passthroughOpacity);
            GLES30.glUniform1i(envTheme, config.homeTheme);
            GLES30.glUniform1f(envTime, timeSec);
            GLES30.glUniform3f(envCamPos, ex, ey, ez);

            GLES30.glBindVertexArray(quad2dVao);
            GLES30.glDrawArrays(GLES30.GL_TRIANGLE_STRIP, 0, 4);

            // 1b. Floating frosted-glass UI panels (alpha blended)
            GLES30.glEnable(GLES30.GL_BLEND);
            GLES30.glBlendFunc(GLES30.GL_SRC_ALPHA, GLES30.GL_ONE_MINUS_SRC_ALPHA);
            GLES30.glEnable(GLES30.GL_DEPTH_TEST);
            GLES30.glUseProgram(panelProg);
            GLES30.glBindVertexArray(panelQuadVao);

            for (int i = 0; i < scene.panels.size(); i++) {
                SpatialPanel p = scene.panels.get(i);
                if (!p.visible || p.glTexId == 0) continue;

                Matrix.setIdentityM(model, 0);
                Matrix.translateM(model, 0, p.posX, p.posY, p.posZ);
                Matrix.rotateM(model, 0, p.yawDeg, 0f, 1f, 0f);
                Matrix.scaleM(model, 0, p.worldWidth(), p.worldHeight(), 1f);
                Matrix.multiplyMM(mvp, 0, vp, 0, model, 0);

                GLES30.glUniformMatrix4fv(panelMvp, 1, false, mvp, 0);
                GLES30.glActiveTexture(GLES30.GL_TEXTURE0);
                GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, p.glTexId);
                GLES30.glUniform1i(panelTex, 0);
                GLES30.glDrawArrays(GLES30.GL_TRIANGLE_STRIP, 0, 4);
            }

            // 1c. Articulated 3D Virtual Hand Models matching real tracked hands!
            GLES30.glClear(GLES30.GL_DEPTH_BUFFER_BIT);
            GLES30.glEnable(GLES30.GL_DEPTH_TEST);
            GLES30.glEnable(GLES30.GL_BLEND);
            GLES30.glBlendFunc(GLES30.GL_SRC_ALPHA, GLES30.GL_ONE_MINUS_SRC_ALPHA);
            handRenderer.renderHand(vp, ex, ey, ez, snap.left, snap.leftDet, false);
            handRenderer.renderHand(vp, ex, ey, ez, snap.right, snap.rightDet, true);

            // 1d. Hand laser rays & glowing hit cursors (or subtle center gaze dot)
            GLES30.glDisable(GLES30.GL_DEPTH_TEST);
            GLES30.glUseProgram(lineProg);
            GLES30.glUniformMatrix4fv(lineVp, 1, false, vp, 0);
            GLES30.glBindVertexArray(lineVao);
            GLES30.glBindBuffer(GLES30.GL_ARRAY_BUFFER, lineVbo);

            boolean anyHand = false;
            for (int h = 0; h < 2; h++) {
                if (!scene.rayActive[h]) continue;
                anyHand = true;
                lineVerts[0] = scene.rayOriginX[h];
                lineVerts[1] = scene.rayOriginY[h];
                lineVerts[2] = scene.rayOriginZ[h];
                lineVerts[3] = scene.rayEndX[h];
                lineVerts[4] = scene.rayEndY[h];
                lineVerts[5] = scene.rayEndZ[h];
                lineBuf.clear();
                lineBuf.put(lineVerts).position(0);
                GLES30.glBufferSubData(GLES30.GL_ARRAY_BUFFER, 0, 6 * 4, lineBuf);

                if (scene.rayPinching[h]) {
                    GLES30.glUniform4f(lineColor, 1.0f, 0.82f, 0.25f, 0.92f);
                } else if (h == 0) {
                    GLES30.glUniform4f(lineColor, 0.0f, 0.90f, 1.0f, 0.72f);
                } else {
                    GLES30.glUniform4f(lineColor, 0.56f, 0.36f, 1.0f, 0.72f);
                }
                GLES30.glLineWidth(scene.rayPinching[h] ? 6f : 3.5f);
                GLES30.glDrawArrays(GLES30.GL_LINES, 0, 2);

                GLES30.glUniform1f(linePointSize, scene.rayPinching[h] ? 22f : (scene.rayHit[h] ? 16f : 10f));
                GLES30.glDrawArrays(GLES30.GL_POINTS, 1, 1);
            }

            if (!anyHand) {
                lineVerts[0] = ex + forward[0] * 1.4f;
                lineVerts[1] = ey + forward[1] * 1.4f;
                lineVerts[2] = ez + forward[2] * 1.4f;
                lineBuf.clear();
                lineBuf.put(lineVerts, 0, 3).position(0);
                GLES30.glBufferSubData(GLES30.GL_ARRAY_BUFFER, 0, 3 * 4, lineBuf);
                GLES30.glUniform4f(lineColor, 0.95f, 0.98f, 1.0f, 0.85f);
                GLES30.glUniform1f(linePointSize, 10f);
                GLES30.glDrawArrays(GLES30.GL_POINTS, 0, 1);
            }
        }

        // Pass 2: Blit Left & Right FBOs to screen with barrel distortion + CA + vignette
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, 0);
        GLES30.glDisable(GLES30.GL_DEPTH_TEST);
        GLES30.glDisable(GLES30.GL_BLEND);
        GLES30.glClear(GLES30.GL_COLOR_BUFFER_BIT);
        GLES30.glUseProgram(blitProg);
        GLES30.glBindVertexArray(quad2dVao);

        float ipdShift = (config.ipdMeters - 0.064f) * 3.2f;
        GLES30.glUniform1i(blitDistOn, config.distortionEnabled ? 1 : 0);
        GLES30.glUniform1f(blitK1, config.distortionK1);
        GLES30.glUniform1f(blitK2, config.distortionK2);
        GLES30.glUniform1f(blitCA, config.chromaticAberration);
        GLES30.glUniform1f(blitScale, config.lensScale);
        GLES30.glUniform2f(blitOffset, ipdShift, 0f);

        for (int eye = 0; eye < 2; eye++) {
            GLES30.glViewport(eye == 0 ? 0 : halfW, 0, eye == 0 ? halfW : (screenW - halfW), screenH);
            GLES30.glActiveTexture(GLES30.GL_TEXTURE0);
            GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, fboTex[eye]);
            GLES30.glUniform1i(blitEyeTex, 0);
            GLES30.glUniform1i(blitIsRight, eye);
            GLES30.glDrawArrays(GLES30.GL_TRIANGLE_STRIP, 0, 4);
        }

        GLES30.glBindVertexArray(0);
    }

    private void ensureFbos(int w, int h) {
        if (fboW == w && fboH == h && fbo[0] != 0) return;
        deleteFbos();
        fboW = w;
        fboH = h;

        GLES30.glGenFramebuffers(2, fbo, 0);
        GLES30.glGenTextures(2, fboTex, 0);
        GLES30.glGenRenderbuffers(2, fboDepth, 0);

        for (int i = 0; i < 2; i++) {
            GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, fboTex[i]);
            GLES30.glTexImage2D(GLES30.GL_TEXTURE_2D, 0, GLES30.GL_RGBA, w, h, 0,
                    GLES30.GL_RGBA, GLES30.GL_UNSIGNED_BYTE, null);
            GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MIN_FILTER, GLES30.GL_LINEAR);
            GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MAG_FILTER, GLES30.GL_LINEAR);
            GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_S, GLES30.GL_CLAMP_TO_EDGE);
            GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_T, GLES30.GL_CLAMP_TO_EDGE);

            GLES30.glBindRenderbuffer(GLES30.GL_RENDERBUFFER, fboDepth[i]);
            GLES30.glRenderbufferStorage(GLES30.GL_RENDERBUFFER, GLES30.GL_DEPTH_COMPONENT16, w, h);

            GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, fbo[i]);
            GLES30.glFramebufferTexture2D(GLES30.GL_FRAMEBUFFER, GLES30.GL_COLOR_ATTACHMENT0,
                    GLES30.GL_TEXTURE_2D, fboTex[i], 0);
            GLES30.glFramebufferRenderbuffer(GLES30.GL_FRAMEBUFFER, GLES30.GL_DEPTH_ATTACHMENT,
                    GLES30.GL_RENDERBUFFER, fboDepth[i]);
        }
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, 0);
    }

    private void deleteFbos() {
        if (fbo[0] != 0) {
            GLES30.glDeleteFramebuffers(2, fbo, 0);
            GLES30.glDeleteTextures(2, fboTex, 0);
            GLES30.glDeleteRenderbuffers(2, fboDepth, 0);
            fbo[0] = fbo[1] = 0;
        }
    }

    public void release() {
        deleteFbos();
    }

    private void setupQuad2d() {
        float[] v = { -1f, -1f, 0f, 0f,  1f, -1f, 1f, 0f,  -1f, 1f, 0f, 1f,  1f, 1f, 1f, 1f };
        FloatBuffer fb = ByteBuffer.allocateDirect(v.length * 4).order(ByteOrder.nativeOrder()).asFloatBuffer();
        fb.put(v).position(0);
        int[] a = new int[1], b = new int[1];
        GLES30.glGenVertexArrays(1, a, 0);
        GLES30.glGenBuffers(1, b, 0);
        quad2dVao = a[0];
        GLES30.glBindVertexArray(quad2dVao);
        GLES30.glBindBuffer(GLES30.GL_ARRAY_BUFFER, b[0]);
        GLES30.glBufferData(GLES30.GL_ARRAY_BUFFER, v.length * 4, fb, GLES30.GL_STATIC_DRAW);
        GLES30.glEnableVertexAttribArray(0);
        GLES30.glVertexAttribPointer(0, 2, GLES30.GL_FLOAT, false, 16, 0);
        GLES30.glEnableVertexAttribArray(1);
        GLES30.glVertexAttribPointer(1, 2, GLES30.GL_FLOAT, false, 16, 8);
        GLES30.glBindVertexArray(0);
    }

    private void setupPanelQuad() {
        float[] v = {
                -0.5f, -0.5f, 0f, 0f, 1f,
                 0.5f, -0.5f, 0f, 1f, 1f,
                -0.5f,  0.5f, 0f, 0f, 0f,
                 0.5f,  0.5f, 0f, 1f, 0f
        };
        FloatBuffer fb = ByteBuffer.allocateDirect(v.length * 4).order(ByteOrder.nativeOrder()).asFloatBuffer();
        fb.put(v).position(0);
        int[] a = new int[1], b = new int[1];
        GLES30.glGenVertexArrays(1, a, 0);
        GLES30.glGenBuffers(1, b, 0);
        panelQuadVao = a[0];
        GLES30.glBindVertexArray(panelQuadVao);
        GLES30.glBindBuffer(GLES30.GL_ARRAY_BUFFER, b[0]);
        GLES30.glBufferData(GLES30.GL_ARRAY_BUFFER, v.length * 4, fb, GLES30.GL_STATIC_DRAW);
        GLES30.glEnableVertexAttribArray(0);
        GLES30.glVertexAttribPointer(0, 3, GLES30.GL_FLOAT, false, 20, 0);
        GLES30.glEnableVertexAttribArray(1);
        GLES30.glVertexAttribPointer(1, 2, GLES30.GL_FLOAT, false, 20, 12);
        GLES30.glBindVertexArray(0);
    }

    private void setupLineVao() {
        int[] a = new int[1], b = new int[1];
        GLES30.glGenVertexArrays(1, a, 0);
        GLES30.glGenBuffers(1, b, 0);
        lineVao = a[0];
        lineVbo = b[0];
        GLES30.glBindVertexArray(lineVao);
        GLES30.glBindBuffer(GLES30.GL_ARRAY_BUFFER, lineVbo);
        GLES30.glBufferData(GLES30.GL_ARRAY_BUFFER, 6 * 4, null, GLES30.GL_DYNAMIC_DRAW);
        GLES30.glEnableVertexAttribArray(0);
        GLES30.glVertexAttribPointer(0, 3, GLES30.GL_FLOAT, false, 12, 0);
        GLES30.glBindVertexArray(0);
    }

    private static void quatToMat4(float x, float y, float z, float w, float[] m) {
        float xx = x * x, yy = y * y, zz = z * z;
        float xy = x * y, xz = x * z, yz = y * z;
        float wx = w * x, wy = w * y, wz = w * z;
        Matrix.setIdentityM(m, 0);
        m[0] = 1f - 2f * (yy + zz);
        m[1] = 2f * (xy + wz);
        m[2] = 2f * (xz - wy);
        m[4] = 2f * (xy - wz);
        m[5] = 1f - 2f * (xx + zz);
        m[6] = 2f * (yz + wx);
        m[8] = 2f * (xz + wy);
        m[9] = 2f * (yz - wx);
        m[10] = 1f - 2f * (xx + yy);
    }

    private static int buildProgram(String vsSrc, String fsSrc) {
        int vs = compile(GLES30.GL_VERTEX_SHADER, vsSrc);
        int fs = compile(GLES30.GL_FRAGMENT_SHADER, fsSrc);
        int p = GLES30.glCreateProgram();
        GLES30.glAttachShader(p, vs);
        GLES30.glAttachShader(p, fs);
        GLES30.glLinkProgram(p);
        int[] ok = new int[1];
        GLES30.glGetProgramiv(p, GLES30.GL_LINK_STATUS, ok, 0);
        if (ok[0] == 0) Log.e(TAG, "Link error: " + GLES30.glGetProgramInfoLog(p));
        return p;
    }

    private static int compile(int type, String src) {
        int s = GLES30.glCreateShader(type);
        GLES30.glShaderSource(s, src);
        GLES30.glCompileShader(s);
        int[] ok = new int[1];
        GLES30.glGetShaderiv(s, GLES30.GL_COMPILE_STATUS, ok, 0);
        if (ok[0] == 0) Log.e(TAG, "Compile error: " + GLES30.glGetShaderInfoLog(s));
        return s;
    }
}
