package com.pocketvr.app.render;

/**
 * GLSL ES 3.0 shaders for side-by-side stereo VR rendering with Brown-Conrady barrel distortion,
 * chromatic aberration correction, Asynchronous Timewarp (ATW) delta reprojection, optional
 * rear-camera MR passthrough blending, and a built-in standby star/grid horizon when idle.
 */
public final class Shaders {
    private Shaders() {}

    public static final String STEREO_VERTEX =
            "#version 300 es\n" +
            "layout(location = 0) in vec2 aPos;\n" +
            "layout(location = 1) in vec2 aUv;\n" +
            "out vec2 vUv;\n" +
            "void main() {\n" +
            "    vUv = aUv;\n" +
            "    gl_Position = vec4(aPos, 0.0, 1.0);\n" +
            "}\n";

    public static final String STEREO_FRAGMENT =
            "#version 300 es\n" +
            "#extension GL_OES_EGL_image_external_essl3 : require\n" +
            "precision mediump float;\n" +
            "\n" +
            "in vec2 vUv;\n" +
            "out vec4 fragColor;\n" +
            "\n" +
            "uniform samplerExternalOES uVideoTex;\n" +
            "uniform samplerExternalOES uCameraTex;\n" +
            "uniform int uHasVideo;\n" +
            "uniform int uDistortionOn;\n" +
            "uniform int uPassthroughOn;\n" +
            "uniform float uPassthroughAlpha;\n" +
            "uniform float uK1;\n" +
            "uniform float uK2;\n" +
            "uniform float uChromatic;\n" +
            "uniform float uScale;\n" +
            "uniform vec2 uLensCenterOffset;\n" +
            "uniform int uIsRightEye;\n" +
            "uniform vec2 uTimewarpShift;\n" +
            "uniform float uTime;\n" +
            "uniform vec2 uHeadYawPitch;\n" +
            "uniform vec2 uLeftHandUv;\n" +
            "uniform vec2 uRightHandUv;\n" +
            "uniform vec2 uHandTracked;\n" +
            "uniform vec2 uHandTrigger;\n" +
            "\n" +
            "vec2 barrel(vec2 p, float k1, float k2) {\n" +
            "    float r2 = dot(p, p);\n" +
            "    float f = 1.0 + k1 * r2 + k2 * r2 * r2;\n" +
            "    return p * f;\n" +
            "}\n" +
            "\n" +
            "vec3 sampleStandbyScene(vec2 eyeUv, float eyeSign) {\n" +
            "    // Responsive VR calibration grid + horizon driven by live head yaw/pitch\n" +
            "    vec2 p = (eyeUv - 0.5) * 2.0;\n" +
            "    p.x += uHeadYawPitch.x * 1.1 + eyeSign * 0.03;\n" +
            "    p.y += uHeadYawPitch.y * 1.1;\n" +
            "    float horizon = smoothstep(-0.02, 0.02, p.y);\n" +
            "    vec3 sky = mix(vec3(0.05, 0.11, 0.25), vec3(0.02, 0.03, 0.07), clamp(p.y, 0.0, 1.0));\n" +
            "    vec3 col = sky;\n" +
            "    if (p.y < 0.0) {\n" +
            "        float d = -1.0 / min(p.y, -0.02);\n" +
            "        vec2 gridUv = vec2(p.x * d, d + uTime * 0.35);\n" +
            "        vec2 g = abs(fract(gridUv * 0.5 - 0.5) - 0.5) / fwidth(gridUv * 0.5);\n" +
            "        float line = 1.0 - min(min(g.x, g.y), 1.0);\n" +
            "        float fade = exp(-d * 0.14);\n" +
            "        vec3 floorBase = vec3(0.03, 0.05, 0.11);\n" +
            "        vec3 gridCol = mix(vec3(0.0, 0.85, 1.0), vec3(0.49, 0.30, 1.0), clamp(d * 0.08, 0.0, 1.0));\n" +
            "        col = mix(floorBase, gridCol, line * fade * 0.85);\n" +
            "    }\n" +
            "    // Horizon glow\n" +
            "    col += vec3(0.0, 0.55, 0.85) * exp(-abs(p.y) * 18.0) * 0.45;\n" +
            "    // Forward reticle\n" +
            "    float r = length(p);\n" +
            "    col += vec3(0.0, 0.9, 1.0) * smoothstep(0.045, 0.038, abs(r - 0.06)) * 0.4;\n" +
            "    col += vec3(1.0) * smoothstep(0.015, 0.008, r) * 0.6;\n" +
            "    return col;\n" +
            "}\n" +
            "\n" +
            "vec3 drawHandCursor(vec3 col, vec2 eyeUv, vec2 handUv, float active, float trig, vec3 baseCol) {\n" +
            "    if (active < 0.5) return col;\n" +
            "    float d = length((eyeUv - handUv) * vec2(1.0, 1.0));\n" +
            "    float ring = smoothstep(0.009, 0.004, abs(d - mix(0.042, 0.026, trig)));\n" +
            "    float core = smoothstep(0.016, 0.008, d) * (0.4 + 0.6 * trig);\n" +
            "    vec3 glowCol = mix(baseCol, vec3(1.0, 0.82, 0.15), trig);\n" +
            "    return col + glowCol * (ring + core * 0.9);\n" +
            "}\n" +
            "\n" +
            "void main() {\n" +
            "    float eyeSign = uIsRightEye == 1 ? 1.0 : -1.0;\n" +
            "    vec2 centered = (vUv - 0.5) * 2.0 - vec2(uLensCenterOffset.x * eyeSign, uLensCenterOffset.y);\n" +
            "    centered *= uScale;\n" +
            "\n" +
            "    vec2 uvR, uvG, uvB;\n" +
            "    if (uDistortionOn == 1) {\n" +
            "        uvR = barrel(centered, uK1 + uChromatic, uK2) * 0.5 + 0.5;\n" +
            "        uvG = barrel(centered, uK1, uK2) * 0.5 + 0.5;\n" +
            "        uvB = barrel(centered, uK1 - uChromatic, uK2) * 0.5 + 0.5;\n" +
            "    } else {\n" +
            "        uvR = uvG = uvB = centered * 0.5 + 0.5;\n" +
            "    }\n" +
            "\n" +
            "    // Apply Asynchronous Timewarp delta shift to align stale frame to live head pose\n" +
            "    uvR += uTimewarpShift;\n" +
            "    uvG += uTimewarpShift;\n" +
            "    uvB += uTimewarpShift;\n" +
            "\n" +
            "    if (uvG.x < 0.0 || uvG.x > 1.0 || uvG.y < 0.0 || uvG.y > 1.0) {\n" +
            "        fragColor = vec4(0.0, 0.0, 0.0, 1.0);\n" +
            "        return;\n" +
            "    }\n" +
            "\n" +
            "    vec3 color;\n" +
            "    if (uHasVideo == 1) {\n" +
            "        // Video texture is Side-by-Side (left eye x: 0..0.5, right eye x: 0.5..1.0)\n" +
            "        float xBase = uIsRightEye == 1 ? 0.5 : 0.0;\n" +
            "        vec2 sR = vec2(xBase + clamp(uvR.x, 0.001, 0.999) * 0.5, 1.0 - clamp(uvR.y, 0.001, 0.999));\n" +
            "        vec2 sG = vec2(xBase + clamp(uvG.x, 0.001, 0.999) * 0.5, 1.0 - clamp(uvG.y, 0.001, 0.999));\n" +
            "        vec2 sB = vec2(xBase + clamp(uvB.x, 0.001, 0.999) * 0.5, 1.0 - clamp(uvB.y, 0.001, 0.999));\n" +
            "        color = vec3(\n" +
            "            texture(uVideoTex, sR).r,\n" +
            "            texture(uVideoTex, sG).g,\n" +
            "            texture(uVideoTex, sB).b\n" +
            "        );\n" +
            "    } else {\n" +
            "        color = sampleStandbyScene(uvG, eyeSign);\n" +
            "    }\n" +
            "\n" +
            "    if (uPassthroughOn == 1) {\n" +
            "        vec2 camUv = vec2(uvG.x, 1.0 - uvG.y);\n" +
            "        vec3 camCol = texture(uCameraTex, camUv).rgb;\n" +
            "        color = mix(color, camCol, uPassthroughAlpha);\n" +
            "    }\n" +
            "\n" +
            "    // Draw stereo hand controller cursors (cyan=Left, violet=Right)\n" +
            "    color = drawHandCursor(color, uvG, uLeftHandUv, uHandTracked.x, uHandTrigger.x, vec3(0.0, 0.90, 1.0));\n" +
            "    color = drawHandCursor(color, uvG, uRightHandUv, uHandTracked.y, uHandTrigger.y, vec3(0.55, 0.35, 1.0));\n" +
            "\n" +
            "    // Soft lens vignette for optical edge comfort\n" +
            "    float vig = smoothstep(1.35, 0.85, length(centered));\n" +
            "    color *= vig;\n" +
            "    fragColor = vec4(color, 1.0);\n" +
            "}\n";
}
