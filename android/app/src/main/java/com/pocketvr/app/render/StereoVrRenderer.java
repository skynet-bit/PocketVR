package com.pocketvr.app.render;

import android.graphics.SurfaceTexture;
import android.opengl.GLES11Ext;
import android.opengl.GLES30;
import android.opengl.GLSurfaceView;
import android.opengl.Matrix;
import android.util.Log;
import android.view.Surface;

import com.pocketvr.app.home.VrHomeScene;
import com.pocketvr.app.model.HeadPose;
import com.pocketvr.app.model.TrackingSnapshot;
import com.pocketvr.app.model.VrConfig;
import com.pocketvr.app.tracking.RearCameraPipeline;
import com.pocketvr.app.tracking.TrackingEngine;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.FloatBuffer;

import javax.microedition.khronos.egl.EGLConfig;
import javax.microedition.khronos.opengles.GL10;

/**
 * OpenGL ES 3.0 side-by-side stereo renderer hosting two seamless modes:
 * 1. Meta Quest-style 3D VR/MR Home (with guaranteed MR passthrough via SurfaceTexture matrix
 *    AND automatic RGBA fallback texture, floating movable/scalable panels, and articulated 3D hands).
 * 2. Zero-copy PCVR H.264/HEVC video stream with Brown-Conrady barrel distortion,
 *    chromatic aberration correction, Asynchronous Timewarp (ATW), and MR passthrough.
 */
public final class StereoVrRenderer implements GLSurfaceView.Renderer {
    private static final String TAG = "StereoVrRenderer";

    public interface SurfaceReadyListener {
        void onSurfacesReady(Surface videoSurface, Surface cameraPassthroughSurface, SurfaceTexture cameraSurfaceTex);
    }

    private final VrConfig config;
    private final TrackingEngine tracking;
    private final VrHomeScene homeScene;
    private final VrHomeRenderer homeRenderer;
    private final SurfaceReadyListener surfaceListener;

    private int program;
    private int vao;
    private int videoTexId;
    private int cameraTexId;
    private int cameraRgbaTexId;
    private SurfaceTexture videoSurfaceTex;
    private SurfaceTexture cameraSurfaceTex;
    private Surface videoSurface;
    private Surface cameraSurface;

    private final float[] camTexMatrix = new float[16];
    private final ByteBuffer rgbaUploadBuf = ByteBuffer.allocateDirect(
            RearCameraPipeline.OUT_W * RearCameraPipeline.OUT_H * 4);
    private volatile boolean oesFrameReceived = false;
    private volatile boolean rgbaFrameReceived = false;

    private volatile boolean videoFrameAvailable = false;
    private volatile boolean cameraFrameAvailable = false;
    private volatile boolean hasReceivedVideo = false;
    private volatile long lastVideoFrameMs = 0L;
    private volatile boolean forceHomeOverlay = true;

    private final Object quatLock = new Object();
    private float renQx, renQy, renQz, renQw = 1f;
    private final float[] curQuat = new float[4];
    private final float[] deltaQuat = new float[4];
    private final float[] euler = new float[3];
    private final TrackingSnapshot snap = new TrackingSnapshot();

    private int width = 1920, height = 1080;
    private final long startTimeNs = System.nanoTime();
    private int fpsCounter = 0;
    private long fpsStartMs = System.currentTimeMillis();
    public volatile float renderFps = 0f;

    // Uniform locations for video pass
    private int uHasVideo, uDistortionOn, uPassthroughOn, uPassthroughAlpha;
    private int uK1, uK2, uChromatic, uScale, uLensCenterOffset, uIsRightEye;
    private int uTimewarpShift, uTime, uHeadYawPitch;
    private int uLeftHandUv, uRightHandUv, uHandTracked, uHandTrigger;
    private int uVideoTex, uCameraTex;

    public StereoVrRenderer(
            VrConfig config,
            TrackingEngine tracking,
            VrHomeScene homeScene,
            SurfaceReadyListener listener) {
        this.config = config;
        this.tracking = tracking;
        this.homeScene = homeScene;
        this.homeRenderer = new VrHomeRenderer();
        this.surfaceListener = listener;
        Matrix.setIdentityM(camTexMatrix, 0);
    }

    public void setForceHomeOverlay(boolean showHome) {
        this.forceHomeOverlay = showHome;
    }

    public boolean isShowingHome() {
        boolean videoActive = hasReceivedVideo && (System.currentTimeMillis() - lastVideoFrameMs) < 1500L;
        return forceHomeOverlay || !videoActive;
    }

    public void notifyVideoFramePose(float qx, float qy, float qz, float qw) {
        synchronized (quatLock) {
            renQx = qx; renQy = qy; renQz = qz; renQw = qw;
        }
        hasReceivedVideo = true;
        lastVideoFrameMs = System.currentTimeMillis();
    }

    @Override
    public void onSurfaceCreated(GL10 gl, EGLConfig eglConfig) {
        GLES30.glClearColor(0f, 0f, 0f, 1f);
        program = buildProgram(Shaders.STEREO_VERTEX, Shaders.STEREO_FRAGMENT);
        cacheUniforms();
        setupQuadVao();
        homeRenderer.initGl();

        videoTexId = createExternalTexture();
        cameraTexId = createExternalTexture();
        cameraRgbaTexId = createRgbaCameraTexture();

        oesFrameReceived = false;
        rgbaFrameReceived = false;

        videoSurfaceTex = new SurfaceTexture(videoTexId);
        videoSurfaceTex.setOnFrameAvailableListener(st -> videoFrameAvailable = true);
        videoSurface = new Surface(videoSurfaceTex);

        cameraSurfaceTex = new SurfaceTexture(cameraTexId);
        cameraSurfaceTex.setDefaultBufferSize(640, 480);
        cameraSurfaceTex.setOnFrameAvailableListener(st -> cameraFrameAvailable = true);
        cameraSurface = new Surface(cameraSurfaceTex);

        if (surfaceListener != null) {
            surfaceListener.onSurfacesReady(videoSurface, cameraSurface, cameraSurfaceTex);
        }
    }

    @Override
    public void onSurfaceChanged(GL10 gl, int w, int h) {
        this.width = w;
        this.height = h;
    }

    @Override
    public void onDrawFrame(GL10 gl) {
        if (videoFrameAvailable) {
            videoFrameAvailable = false;
            try {
                videoSurfaceTex.updateTexImage();
            } catch (Throwable ignored) {}
        }

        if (cameraFrameAvailable) {
            cameraFrameAvailable = false;
            try {
                GLES30.glActiveTexture(GLES30.GL_TEXTURE0);
                GLES30.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, cameraTexId);
                cameraSurfaceTex.updateTexImage();
                cameraSurfaceTex.getTransformMatrix(camTexMatrix);
                oesFrameReceived = true;
            } catch (Throwable ignored) {}
        }

        // Always keep RGBA 160x120 fallback texture updated for devices whose HAL blocks dual surfaces
        if (tracking.copyRgbaCameraFrameIfDirty(rgbaUploadBuf)) {
            GLES30.glPixelStorei(GLES30.GL_UNPACK_ALIGNMENT, 1);
            GLES30.glActiveTexture(GLES30.GL_TEXTURE1);
            GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, cameraRgbaTexId);
            GLES30.glTexSubImage2D(
                    GLES30.GL_TEXTURE_2D, 0, 0, 0,
                    RearCameraPipeline.OUT_W, RearCameraPipeline.OUT_H,
                    GLES30.GL_RGBA, GLES30.GL_UNSIGNED_BYTE, rgbaUploadBuf);
            rgbaFrameReceived = true;
        }

        tracking.getSnapshot(snap);
        tracking.updateHeadPoseImmediate(curQuat);
        snap.head.qx = curQuat[0];
        snap.head.qy = curQuat[1];
        snap.head.qz = curQuat[2];
        snap.head.qw = curQuat[3];

        boolean useRgbaFallback = !oesFrameReceived || !tracking.isUsingPreviewSurface();
        boolean cameraReady = oesFrameReceived || rgbaFrameReceived;
        boolean videoActive = hasReceivedVideo && (System.currentTimeMillis() - lastVideoFrameMs) < 1500L;

        if ((forceHomeOverlay || !videoActive) && homeScene != null) {
            homeScene.update(snap, renderFps);
            homeRenderer.renderStereo(
                    width, height,
                    cameraTexId, cameraRgbaTexId,
                    camTexMatrix, useRgbaFallback, cameraReady,
                    config, snap, homeScene);
        } else {
            renderVideoStream(videoActive, useRgbaFallback, cameraReady);
        }

        fpsCounter++;
        long nowMs = System.currentTimeMillis();
        if (nowMs - fpsStartMs >= 1000L) {
            renderFps = fpsCounter * 1000f / Math.max(1L, nowMs - fpsStartMs);
            fpsCounter = 0;
            fpsStartMs = nowMs;
        }
    }

    private void renderVideoStream(boolean videoActive, boolean useRgbaFallback, boolean cameraReady) {
        snap.head.toEulerDegrees(euler);

        float twX = 0f, twY = 0f;
        if (config.timewarpEnabled && videoActive) {
            float rx, ry, rz, rw;
            synchronized (quatLock) {
                rx = renQx; ry = renQy; rz = renQz; rw = renQw;
            }
            HeadPose.computeDeltaQuat(curQuat[0], curQuat[1], curQuat[2], curQuat[3], rx, ry, rz, rw, deltaQuat);
            float fovScale = 1.0f / (float) Math.tan(Math.toRadians(config.fovDegrees * 0.5));
            twX = clamp(deltaQuat[1] * 2f * fovScale * 0.45f, -0.18f, 0.18f);
            twY = clamp(-deltaQuat[0] * 2f * fovScale * 0.45f, -0.18f, 0.18f);
        }

        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, 0);
        GLES30.glDisable(GLES30.GL_DEPTH_TEST);
        GLES30.glDisable(GLES30.GL_BLEND);
        GLES30.glClear(GLES30.GL_COLOR_BUFFER_BIT);
        GLES30.glUseProgram(program);

        GLES30.glActiveTexture(GLES30.GL_TEXTURE0);
        GLES30.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, videoTexId);
        GLES30.glUniform1i(uVideoTex, 0);

        GLES30.glActiveTexture(GLES30.GL_TEXTURE1);
        GLES30.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, cameraTexId);
        GLES30.glUniform1i(uCameraTex, 1);

        GLES30.glUniform1i(uHasVideo, videoActive ? 1 : 0);
        GLES30.glUniform1i(uDistortionOn, config.distortionEnabled ? 1 : 0);
        GLES30.glUniform1i(uPassthroughOn, (config.passthroughEnabled && cameraReady && !useRgbaFallback) ? 1 : 0);
        GLES30.glUniform1f(uPassthroughAlpha, config.passthroughOpacity);
        GLES30.glUniform1f(uK1, config.distortionK1);
        GLES30.glUniform1f(uK2, config.distortionK2);
        GLES30.glUniform1f(uChromatic, config.chromaticAberration);
        GLES30.glUniform1f(uScale, config.lensScale);

        float ipdShift = (config.ipdMeters - 0.064f) * 3.2f;
        GLES30.glUniform2f(uLensCenterOffset, ipdShift, 0f);
        GLES30.glUniform2f(uTimewarpShift, twX, twY);
        GLES30.glUniform1f(uTime, (System.nanoTime() - startTimeNs) * 1e-9f);
        GLES30.glUniform2f(uHeadYawPitch, -euler[1] / 60f, euler[0] / 45f);

        boolean showHud = config.showHandHud;
        GLES30.glUniform2f(uLeftHandUv, snap.leftDet.cx, 1f - snap.leftDet.cy);
        GLES30.glUniform2f(uRightHandUv, snap.rightDet.cx, 1f - snap.rightDet.cy);
        GLES30.glUniform2f(uHandTracked,
                (showHud && snap.leftDet.active) ? 1f : 0f,
                (showHud && snap.rightDet.active) ? 1f : 0f);
        GLES30.glUniform2f(uHandTrigger, snap.leftDet.trigger, snap.rightDet.trigger);

        GLES30.glBindVertexArray(vao);
        int halfW = width / 2;

        GLES30.glViewport(0, 0, halfW, height);
        GLES30.glUniform1i(uIsRightEye, 0);
        GLES30.glDrawArrays(GLES30.GL_TRIANGLE_STRIP, 0, 4);

        GLES30.glViewport(halfW, 0, width - halfW, height);
        GLES30.glUniform1i(uIsRightEye, 1);
        GLES30.glDrawArrays(GLES30.GL_TRIANGLE_STRIP, 0, 4);

        GLES30.glBindVertexArray(0);
    }

    public void release() {
        homeRenderer.release();
        if (videoSurface != null) { videoSurface.release(); videoSurface = null; }
        if (videoSurfaceTex != null) { videoSurfaceTex.release(); videoSurfaceTex = null; }
        if (cameraSurface != null) { cameraSurface.release(); cameraSurface = null; }
        if (cameraSurfaceTex != null) { cameraSurfaceTex.release(); cameraSurfaceTex = null; }
    }

    private void cacheUniforms() {
        uVideoTex = GLES30.glGetUniformLocation(program, "uVideoTex");
        uCameraTex = GLES30.glGetUniformLocation(program, "uCameraTex");
        uHasVideo = GLES30.glGetUniformLocation(program, "uHasVideo");
        uDistortionOn = GLES30.glGetUniformLocation(program, "uDistortionOn");
        uPassthroughOn = GLES30.glGetUniformLocation(program, "uPassthroughOn");
        uPassthroughAlpha = GLES30.glGetUniformLocation(program, "uPassthroughAlpha");
        uK1 = GLES30.glGetUniformLocation(program, "uK1");
        uK2 = GLES30.glGetUniformLocation(program, "uK2");
        uChromatic = GLES30.glGetUniformLocation(program, "uChromatic");
        uScale = GLES30.glGetUniformLocation(program, "uScale");
        uLensCenterOffset = GLES30.glGetUniformLocation(program, "uLensCenterOffset");
        uIsRightEye = GLES30.glGetUniformLocation(program, "uIsRightEye");
        uTimewarpShift = GLES30.glGetUniformLocation(program, "uTimewarpShift");
        uTime = GLES30.glGetUniformLocation(program, "uTime");
        uHeadYawPitch = GLES30.glGetUniformLocation(program, "uHeadYawPitch");
        uLeftHandUv = GLES30.glGetUniformLocation(program, "uLeftHandUv");
        uRightHandUv = GLES30.glGetUniformLocation(program, "uRightHandUv");
        uHandTracked = GLES30.glGetUniformLocation(program, "uHandTracked");
        uHandTrigger = GLES30.glGetUniformLocation(program, "uHandTrigger");
    }

    private void setupQuadVao() {
        float[] verts = {
                -1f, -1f, 0f, 0f,
                 1f, -1f, 1f, 0f,
                -1f,  1f, 0f, 1f,
                 1f,  1f, 1f, 1f
        };
        FloatBuffer fb = ByteBuffer.allocateDirect(verts.length * 4)
                .order(ByteOrder.nativeOrder()).asFloatBuffer();
        fb.put(verts).position(0);

        int[] vaoArr = new int[1];
        int[] vboArr = new int[1];
        GLES30.glGenVertexArrays(1, vaoArr, 0);
        GLES30.glGenBuffers(1, vboArr, 0);
        vao = vaoArr[0];

        GLES30.glBindVertexArray(vao);
        GLES30.glBindBuffer(GLES30.GL_ARRAY_BUFFER, vboArr[0]);
        GLES30.glBufferData(GLES30.GL_ARRAY_BUFFER, verts.length * 4, fb, GLES30.GL_STATIC_DRAW);
        GLES30.glEnableVertexAttribArray(0);
        GLES30.glVertexAttribPointer(0, 2, GLES30.GL_FLOAT, false, 16, 0);
        GLES30.glEnableVertexAttribArray(1);
        GLES30.glVertexAttribPointer(1, 2, GLES30.GL_FLOAT, false, 16, 8);
        GLES30.glBindVertexArray(0);
    }

    private static int createExternalTexture() {
        int[] ids = new int[1];
        GLES30.glGenTextures(1, ids, 0);
        GLES30.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, ids[0]);
        GLES30.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES30.GL_TEXTURE_MIN_FILTER, GLES30.GL_LINEAR);
        GLES30.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES30.GL_TEXTURE_MAG_FILTER, GLES30.GL_LINEAR);
        GLES30.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES30.GL_TEXTURE_WRAP_S, GLES30.GL_CLAMP_TO_EDGE);
        GLES30.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES30.GL_TEXTURE_WRAP_T, GLES30.GL_CLAMP_TO_EDGE);
        return ids[0];
    }

    private static int createRgbaCameraTexture() {
        int[] ids = new int[1];
        GLES30.glGenTextures(1, ids, 0);
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, ids[0]);
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MIN_FILTER, GLES30.GL_LINEAR);
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MAG_FILTER, GLES30.GL_LINEAR);
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_S, GLES30.GL_CLAMP_TO_EDGE);
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_T, GLES30.GL_CLAMP_TO_EDGE);
        GLES30.glTexImage2D(
                GLES30.GL_TEXTURE_2D, 0, GLES30.GL_RGBA,
                RearCameraPipeline.OUT_W, RearCameraPipeline.OUT_H, 0,
                GLES30.GL_RGBA, GLES30.GL_UNSIGNED_BYTE, null);
        return ids[0];
    }

    private static int buildProgram(String vsSrc, String fsSrc) {
        int vs = compileShader(GLES30.GL_VERTEX_SHADER, vsSrc);
        int fs = compileShader(GLES30.GL_FRAGMENT_SHADER, fsSrc);
        int prog = GLES30.glCreateProgram();
        GLES30.glAttachShader(prog, vs);
        GLES30.glAttachShader(prog, fs);
        GLES30.glLinkProgram(prog);
        int[] ok = new int[1];
        GLES30.glGetProgramiv(prog, GLES30.GL_LINK_STATUS, ok, 0);
        if (ok[0] == 0) {
            Log.e(TAG, "Program link error: " + GLES30.glGetProgramInfoLog(prog));
        }
        return prog;
    }

    private static int compileShader(int type, String src) {
        int s = GLES30.glCreateShader(type);
        GLES30.glShaderSource(s, src);
        GLES30.glCompileShader(s);
        int[] ok = new int[1];
        GLES30.glGetShaderiv(s, GLES30.GL_COMPILE_STATUS, ok, 0);
        if (ok[0] == 0) {
            Log.e(TAG, "Shader compile error: " + GLES30.glGetShaderInfoLog(s));
        }
        return s;
    }

    private static float clamp(float v, float min, float max) {
        return v < min ? min : (v > max ? max : v);
    }
}
