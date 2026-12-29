package com.pocketvr.app.render;

import android.opengl.GLES30;
import android.opengl.Matrix;

import com.pocketvr.app.model.ControllerState;
import com.pocketvr.app.model.HandDetection;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.FloatBuffer;
import java.nio.ShortBuffer;
import java.util.ArrayList;
import java.util.List;

/**
 * Renders articulated 3D Meta Quest-style virtual hand models matching the user's real hands:
 * - Sculpted 3D palm + glowing wrist cuff ring
 * - 5 articulated fingers (Thumb, Index, Middle, Ring, Pinky) with 3 phalanx segments + joints each
 * - Real-time curl animation driven by tracked fingerCurls[0..4], trigger, grip, and handScale
 * - Glowing pinch energy orb between thumb tip & index tip when pinching
 * - Blinn-Phong + Fresnel rim lighting for sleek translucent VR/MR hand look
 */
public final class VirtualHandRenderer {
    private int prog;
    private int uMvp, uModel, uBaseColor, uRimColor, uEyePos, uAlpha;

    // Reusable procedural meshes: Sphere (joints/fingertips/palm/orb) and Unit Cylinder (bones)
    private int sphereVao, sphereIndexCount;
    private int cylVao, cylIndexCount;

    // Scratch matrices
    private final float[] handMat = new float[16];
    private final float[] rotMat = new float[16];
    private final float[] boneMat = new float[16];
    private final float[] curMat = new float[16];
    private final float[] tmpMat = new float[16];
    private final float[] worldMat = new float[16];
    private final float[] mvpMat = new float[16];
    private final float[] thumbTipWorld = new float[3];
    private final float[] indexTipWorld = new float[3];
    private final float[] zeroVec = new float[]{0f, 0f, 0f, 1f};
    private final float[] tipOut = new float[4];

    // Anatomical finger specifications in local hand meters (palm center = (0,0,0), fingers point +Y/-Z)
    // Hand local space: +X = right (for Right hand thumb is -X), +Y = up toward fingertips, +Z = toward user (back of hand facing -Z away or +Z toward viewer)
    // Because user looks through rear camera at BACK of their hand: fingers extend UP (+Y) slightly forward (-Z),
    // thumb sits on medial side (+X for Left hand, -X for Right hand).
    private static final float[][] FINGER_BASE = {
            // {baseX (for Right hand; negated for Left), baseY, baseZ, splayDeg, seg1Len, seg2Len, seg3Len, radius}
            {-0.036f, -0.022f,  0.008f, -38f, 0.036f, 0.028f, 0.022f, 0.0095f}, // Thumb
            {-0.027f,  0.042f,  0.000f,  -7f, 0.040f, 0.025f, 0.019f, 0.0080f}, // Index
            {-0.008f,  0.047f, -0.002f,  -1f, 0.044f, 0.028f, 0.020f, 0.0082f}, // Middle
            { 0.012f,  0.044f, -0.001f,   5f, 0.040f, 0.026f, 0.019f, 0.0078f}, // Ring
            { 0.030f,  0.036f,  0.002f,  12f, 0.031f, 0.020f, 0.016f, 0.0068f}, // Pinky
    };

    public void initGl(int shaderProgram) {
        this.prog = shaderProgram;
        uMvp = GLES30.glGetUniformLocation(prog, "uMvp");
        uModel = GLES30.glGetUniformLocation(prog, "uModel");
        uBaseColor = GLES30.glGetUniformLocation(prog, "uBaseColor");
        uRimColor = GLES30.glGetUniformLocation(prog, "uRimColor");
        uEyePos = GLES30.glGetUniformLocation(prog, "uEyePos");
        uAlpha = GLES30.glGetUniformLocation(prog, "uAlpha");

        buildSphereMesh(10, 14);
        buildCylinderMesh(12);
    }

    public void renderHand(
            float[] vp,
            float eyeX, float eyeY, float eyeZ,
            ControllerState ctrl,
            HandDetection det,
            boolean isRight) {
        if (!ctrl.tracked) return;

        float scale = (det != null && det.active) ? det.handScale : 1.0f;
        float mirror = isRight ? 1.0f : -1.0f;
        float pinch = Math.max(ctrl.trigger, ctrl.grip * 0.85f);

        // Sleek Quest-style translucent colors shifting gold on pinch/grab
        float baseR = lerp(isRight ? 0.30f : 0.22f, 0.95f, pinch * 0.65f);
        float baseG = lerp(isRight ? 0.28f : 0.48f, 0.72f, pinch * 0.65f);
        float baseB = lerp(isRight ? 0.56f : 0.62f, 0.20f, pinch * 0.65f);

        float rimR = lerp(isRight ? 0.62f : 0.05f, 1.00f, pinch);
        float rimG = lerp(isRight ? 0.42f : 0.92f, 0.84f, pinch);
        float rimB = lerp(isRight ? 1.00f : 1.00f, 0.22f, pinch);

        // Build hand world root matrix from tracked wrist pose
        Matrix.setIdentityM(handMat, 0);
        Matrix.translateM(handMat, 0, ctrl.px, ctrl.py, ctrl.pz);
        quatToMat4(ctrl.qx, ctrl.qy, ctrl.qz, ctrl.qw, rotMat);
        Matrix.multiplyMM(tmpMat, 0, handMat, 0, rotMat, 0);
        // Subtle natural tilt forward away from viewer
        Matrix.rotateM(tmpMat, 0, -24f, 1f, 0f, 0f);
        Matrix.scaleM(tmpMat, 0, scale, scale, scale);
        System.arraycopy(tmpMat, 0, handMat, 0, 16);

        GLES30.glUseProgram(prog);
        GLES30.glUniform3f(uEyePos, eyeX, eyeY, eyeZ);
        GLES30.glUniform3f(uBaseColor, baseR, baseG, baseB);
        GLES30.glUniform3f(uRimColor, rimR, rimG, rimB);
        GLES30.glUniform1f(uAlpha, 0.84f);

        // 1. Sculpted Palm (flattened rounded ellipsoid)
        Matrix.setIdentityM(boneMat, 0);
        Matrix.translateM(boneMat, 0, 0f, 0.002f, 0f);
        Matrix.scaleM(boneMat, 0, 0.043f, 0.048f, 0.014f);
        drawSphere(vp, handMat, boneMat);

        // 2. Forearm / Wrist Cuff Ring
        Matrix.setIdentityM(boneMat, 0);
        Matrix.translateM(boneMat, 0, 0f, -0.056f, 0.002f);
        Matrix.scaleM(boneMat, 0, 0.032f, 0.018f, 0.017f);
        GLES30.glUniform3f(uBaseColor, rimR * 0.45f, rimG * 0.45f, rimB * 0.45f);
        drawCylinder(vp, handMat, boneMat);

        // Restore hand skin base color
        GLES30.glUniform3f(uBaseColor, baseR, baseG, baseB);

        // 3. Five articulated fingers (3 joints + 3 phalanx segments each)
        for (int f = 0; f < 5; f++) {
            float[] spec = FINGER_BASE[f];
            float bx = spec[0] * mirror;
            float by = spec[1];
            float bz = spec[2];
            float splay = spec[3] * mirror;
            float s1 = spec[4];
            float s2 = spec[5];
            float s3 = spec[6];
            float rad = spec[7];

            float curl = clamp(ctrl.fingerCurls[f], 0f, 1f);
            boolean isThumb = (f == 0);

            Matrix.setIdentityM(curMat, 0);
            Matrix.translateM(curMat, 0, bx, by, bz);

            if (isThumb) {
                // Opposable thumb swings inward across palm when curling/pinching
                float yawIn = (-mirror) * (20f + curl * 42f);
                Matrix.rotateM(curMat, 0, yawIn, 0f, 0f, 1f);
                Matrix.rotateM(curMat, 0, 18f + curl * 32f, 0f, mirror, 0f);
                Matrix.rotateM(curMat, 0, -curl * 26f, 1f, 0f, 0f);
            } else {
                // Splay outward slightly when open, tighten when curled
                Matrix.rotateM(curMat, 0, -splay * (1.0f - curl * 0.55f), 0f, 0f, 1f);
                // MCP curl forward toward viewer/palm (+Z curl means rotating negative around X)
                Matrix.rotateM(curMat, 0, -curl * 78f, 1f, 0f, 0f);
            }

            // MCP Joint Sphere
            drawJoint(vp, handMat, curMat, rad * 1.12f);

            // Proximal Phalanx
            drawBone(vp, handMat, curMat, s1, rad * 0.96f);
            Matrix.translateM(curMat, 0, 0f, s1, 0f);

            // PIP Joint curl
            Matrix.rotateM(curMat, 0, -(isThumb ? curl * 42f : curl * 88f), 1f, 0f, 0f);
            drawJoint(vp, handMat, curMat, rad * 0.98f);

            // Middle Phalanx
            drawBone(vp, handMat, curMat, s2, rad * 0.85f);
            Matrix.translateM(curMat, 0, 0f, s2, 0f);

            // DIP Joint curl
            Matrix.rotateM(curMat, 0, -(isThumb ? curl * 36f : curl * 58f), 1f, 0f, 0f);
            drawJoint(vp, handMat, curMat, rad * 0.84f);

            // Distal Phalanx
            drawBone(vp, handMat, curMat, s3, rad * 0.72f);
            Matrix.translateM(curMat, 0, 0f, s3, 0f);

            // Glowing fingertip sphere
            drawJoint(vp, handMat, curMat, rad * 0.78f);

            // Record thumb tip (0) & index tip (1) world positions for pinch energy orb
            if (f == 0 || f == 1) {
                Matrix.multiplyMM(tmpMat, 0, handMat, 0, curMat, 0);
                Matrix.multiplyMV(tipOut, 0, tmpMat, 0, zeroVec, 0);
                if (f == 0) {
                    thumbTipWorld[0] = tipOut[0];
                    thumbTipWorld[1] = tipOut[1];
                    thumbTipWorld[2] = tipOut[2];
                } else {
                    indexTipWorld[0] = tipOut[0];
                    indexTipWorld[1] = tipOut[1];
                    indexTipWorld[2] = tipOut[2];
                }
            }
        }

        // 4. Pinch energy orb glowing between thumb tip & index tip when pinching!
        if (ctrl.trigger > 0.35f) {
            float mx = (thumbTipWorld[0] + indexTipWorld[0]) * 0.5f;
            float my = (thumbTipWorld[1] + indexTipWorld[1]) * 0.5f;
            float mz = (thumbTipWorld[2] + indexTipWorld[2]) * 0.5f;
            float orbR = (0.008f + ctrl.trigger * 0.012f) * scale;
            Matrix.setIdentityM(tmpMat, 0);
            Matrix.translateM(tmpMat, 0, mx, my, mz);
            Matrix.scaleM(tmpMat, 0, orbR, orbR, orbR);
            Matrix.multiplyMM(mvpMat, 0, vp, 0, tmpMat, 0);
            GLES30.glUniformMatrix4fv(uModel, 1, false, tmpMat, 0);
            GLES30.glUniformMatrix4fv(uMvp, 1, false, mvpMat, 0);
            GLES30.glUniform3f(uBaseColor, 1.0f, 0.85f, 0.25f);
            GLES30.glUniform3f(uRimColor, 1.0f, 1.0f, 0.8f);
            GLES30.glUniform1f(uAlpha, 0.90f);
            GLES30.glBindVertexArray(sphereVao);
            GLES30.glDrawElements(GLES30.GL_TRIANGLES, sphereIndexCount, GLES30.GL_UNSIGNED_SHORT, 0);
        }

        GLES30.glBindVertexArray(0);
    }

    private void drawJoint(float[] vp, float[] root, float[] local, float r) {
        Matrix.setIdentityM(boneMat, 0);
        Matrix.scaleM(boneMat, 0, r, r, r);
        Matrix.multiplyMM(tmpMat, 0, local, 0, boneMat, 0);
        drawSphere(vp, root, tmpMat);
    }

    private void drawBone(float[] vp, float[] root, float[] local, float len, float r) {
        // Unit cylinder spans Y in [-1, 1]; shift up by len/2 and scale to half-length
        Matrix.setIdentityM(boneMat, 0);
        Matrix.translateM(boneMat, 0, 0f, len * 0.5f, 0f);
        Matrix.scaleM(boneMat, 0, r, len * 0.5f, r);
        Matrix.multiplyMM(tmpMat, 0, local, 0, boneMat, 0);
        drawCylinder(vp, root, tmpMat);
    }

    private void drawSphere(float[] vp, float[] root, float[] localModel) {
        Matrix.multiplyMM(worldMat, 0, root, 0, localModel, 0);
        Matrix.multiplyMM(mvpMat, 0, vp, 0, worldMat, 0);
        GLES30.glUniformMatrix4fv(uModel, 1, false, worldMat, 0);
        GLES30.glUniformMatrix4fv(uMvp, 1, false, mvpMat, 0);
        GLES30.glBindVertexArray(sphereVao);
        GLES30.glDrawElements(GLES30.GL_TRIANGLES, sphereIndexCount, GLES30.GL_UNSIGNED_SHORT, 0);
    }

    private void drawCylinder(float[] vp, float[] root, float[] localModel) {
        Matrix.multiplyMM(worldMat, 0, root, 0, localModel, 0);
        Matrix.multiplyMM(mvpMat, 0, vp, 0, worldMat, 0);
        GLES30.glUniformMatrix4fv(uModel, 1, false, worldMat, 0);
        GLES30.glUniformMatrix4fv(uMvp, 1, false, mvpMat, 0);
        GLES30.glBindVertexArray(cylVao);
        GLES30.glDrawElements(GLES30.GL_TRIANGLES, cylIndexCount, GLES30.GL_UNSIGNED_SHORT, 0);
    }

    private void buildSphereMesh(int stacks, int slices) {
        List<Float> verts = new ArrayList<>();
        List<Short> idx = new ArrayList<>();
        for (int i = 0; i <= stacks; i++) {
            double phi = Math.PI * i / stacks;
            float y = (float) Math.cos(phi);
            float r = (float) Math.sin(phi);
            for (int j = 0; j <= slices; j++) {
                double th = 2.0 * Math.PI * j / slices;
                float x = (float) (r * Math.cos(th));
                float z = (float) (r * Math.sin(th));
                // Position (3) + Normal (3)
                verts.add(x); verts.add(y); verts.add(z);
                verts.add(x); verts.add(y); verts.add(z);
            }
        }
        int row = slices + 1;
        for (int i = 0; i < stacks; i++) {
            for (int j = 0; j < slices; j++) {
                short a = (short) (i * row + j);
                short b = (short) ((i + 1) * row + j);
                short c = (short) ((i + 1) * row + j + 1);
                short d = (short) (i * row + j + 1);
                idx.add(a); idx.add(b); idx.add(d);
                idx.add(b); idx.add(c); idx.add(d);
            }
        }
        sphereIndexCount = idx.size();
        sphereVao = uploadIndexedMesh(verts, idx);
    }

    private void buildCylinderMesh(int slices) {
        List<Float> verts = new ArrayList<>();
        List<Short> idx = new ArrayList<>();
        for (int i = 0; i <= slices; i++) {
            double th = 2.0 * Math.PI * i / slices;
            float x = (float) Math.cos(th);
            float z = (float) Math.sin(th);
            // Bottom ring (y = -1)
            verts.add(x); verts.add(-1f); verts.add(z);
            verts.add(x); verts.add(0f);  verts.add(z);
            // Top ring (y = +1, slightly tapered)
            verts.add(x * 0.90f); verts.add(1f); verts.add(z * 0.90f);
            verts.add(x); verts.add(0f); verts.add(z);
        }
        for (int i = 0; i < slices; i++) {
            short b0 = (short) (i * 2);
            short t0 = (short) (i * 2 + 1);
            short b1 = (short) ((i + 1) * 2);
            short t1 = (short) ((i + 1) * 2 + 1);
            idx.add(b0); idx.add(b1); idx.add(t0);
            idx.add(b1); idx.add(t1); idx.add(t0);
        }
        cylIndexCount = idx.size();
        cylVao = uploadIndexedMesh(verts, idx);
    }

    private static int uploadIndexedMesh(List<Float> verts, List<Short> idx) {
        float[] va = new float[verts.size()];
        for (int i = 0; i < verts.size(); i++) va[i] = verts.get(i);
        short[] ia = new short[idx.size()];
        for (int i = 0; i < idx.size(); i++) ia[i] = idx.get(i);

        FloatBuffer fb = ByteBuffer.allocateDirect(va.length * 4).order(ByteOrder.nativeOrder()).asFloatBuffer();
        fb.put(va).position(0);
        ShortBuffer sb = ByteBuffer.allocateDirect(ia.length * 2).order(ByteOrder.nativeOrder()).asShortBuffer();
        sb.put(ia).position(0);

        int[] vaoArr = new int[1], vboArr = new int[1], eboArr = new int[1];
        GLES30.glGenVertexArrays(1, vaoArr, 0);
        GLES30.glGenBuffers(1, vboArr, 0);
        GLES30.glGenBuffers(1, eboArr, 0);

        GLES30.glBindVertexArray(vaoArr[0]);
        GLES30.glBindBuffer(GLES30.GL_ARRAY_BUFFER, vboArr[0]);
        GLES30.glBufferData(GLES30.GL_ARRAY_BUFFER, va.length * 4, fb, GLES30.GL_STATIC_DRAW);
        GLES30.glBindBuffer(GLES30.GL_ELEMENT_ARRAY_BUFFER, eboArr[0]);
        GLES30.glBufferData(GLES30.GL_ELEMENT_ARRAY_BUFFER, ia.length * 2, sb, GLES30.GL_STATIC_DRAW);

        GLES30.glEnableVertexAttribArray(0);
        GLES30.glVertexAttribPointer(0, 3, GLES30.GL_FLOAT, false, 24, 0);
        GLES30.glEnableVertexAttribArray(1);
        GLES30.glVertexAttribPointer(1, 3, GLES30.GL_FLOAT, false, 24, 12);

        GLES30.glBindVertexArray(0);
        return vaoArr[0];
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

    private static float lerp(float a, float b, float t) {
        return a + (b - a) * t;
    }

    private static float clamp(float v, float min, float max) {
        return v < min ? min : (v > max ? max : v);
    }
}
