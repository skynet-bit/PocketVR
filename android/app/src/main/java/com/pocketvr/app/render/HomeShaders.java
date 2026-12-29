package com.pocketvr.app.render;

/**
 * GLSL ES 3.0 shaders for the Meta Quest-style VR Home environment:
 * - Sky/horizon sanctuary dome with procedural aurora, stars, mountain silhouettes, & MR passthrough blend
 * - Circular glowing floor sanctuary platform (or subtle MR ground boundary ring)
 * - 3D alpha-blended frosted-glass SpatialPanels
 * - 3D hand laser pointer rays & glowing pinch cursors
 * - Post-process stereo barrel distortion blit from per-eye FBO textures
 */
public final class HomeShaders {
    private HomeShaders() {}

    // 1. Background sky dome / MR camera passthrough shader (fullscreen per eye using view ray direction)
    public static final String ENV_VERTEX =
            "#version 300 es\n" +
            "layout(location = 0) in vec2 aPos;\n" +
            "uniform mat4 uInvProj;\n" +
            "uniform mat3 uCamRotWorld;\n" +
            "out vec3 vRayDir;\n" +
            "out vec2 vUv;\n" +
            "void main() {\n" +
            "    vUv = aPos * 0.5 + 0.5;\n" +
            "    vec4 viewPos = uInvProj * vec4(aPos, -1.0, 1.0);\n" +
            "    vec3 viewDir = normalize(viewPos.xyz / viewPos.w);\n" +
            "    vRayDir = normalize(uCamRotWorld * viewDir);\n" +
            "    gl_Position = vec4(aPos, 0.9999, 1.0);\n" +
            "}\n";

    public static final String ENV_FRAGMENT =
            "#version 300 es\n" +
            "#extension GL_OES_EGL_image_external_essl3 : require\n" +
            "precision mediump float;\n" +
            "in vec3 vRayDir;\n" +
            "in vec2 vUv;\n" +
            "out vec4 fragColor;\n" +
            "\n" +
            "uniform samplerExternalOES uCameraTex;\n" +
            "uniform int uPassthroughOn;\n" +
            "uniform float uPassthroughAlpha;\n" +
            "uniform int uTheme;\n" +
            "uniform float uTime;\n" +
            "uniform vec3 uCamPos;\n" +
            "\n" +
            "float hash21(vec2 p) {\n" +
            "    p = fract(p * vec2(123.34, 456.21));\n" +
            "    p += dot(p, p + 45.32);\n" +
            "    return fract(p.x * p.y);\n" +
            "}\n" +
            "\n" +
            "vec3 sampleVirtualHome(vec3 d) {\n" +
            "    float elev = clamp(d.y, -1.0, 1.0);\n" +
            "    float azim = atan(d.x, -d.z);\n" +
            "\n" +
            "    vec3 zenith, horizon, groundCol, accentA, accentB;\n" +
            "    if (uTheme == 1) { // Midnight\n" +
            "        zenith = vec3(0.01, 0.015, 0.05);\n" +
            "        horizon = vec3(0.08, 0.05, 0.22);\n" +
            "        groundCol = vec3(0.02, 0.02, 0.06);\n" +
            "        accentA = vec3(0.55, 0.36, 1.0);\n" +
            "        accentB = vec3(0.15, 0.85, 1.0);\n" +
            "    } else if (uTheme == 2) { // Solar\n" +
            "        zenith = vec3(0.06, 0.07, 0.19);\n" +
            "        horizon = vec3(0.52, 0.24, 0.18);\n" +
            "        groundCol = vec3(0.06, 0.05, 0.08);\n" +
            "        accentA = vec3(1.0, 0.62, 0.22);\n" +
            "        accentB = vec3(0.95, 0.35, 0.55);\n" +
            "    } else { // Horizon (Meta Quest-inspired twilight oasis)\n" +
            "        zenith = vec3(0.03, 0.07, 0.18);\n" +
            "        horizon = vec3(0.10, 0.28, 0.48);\n" +
            "        groundCol = vec3(0.025, 0.045, 0.09);\n" +
            "        accentA = vec3(0.0, 0.88, 1.0);\n" +
            "        accentB = vec3(0.45, 0.36, 1.0);\n" +
            "    }\n" +
            "\n" +
            "    // Sky dome gradient\n" +
            "    vec3 sky = mix(horizon, zenith, pow(max(elev, 0.0), 0.58));\n" +
            "    // Soft glowing sun/moon disc straight ahead on horizon\n" +
            "    vec3 sunDir = normalize(vec3(0.18, 0.20, -0.96));\n" +
            "    float sunDot = max(dot(d, sunDir), 0.0);\n" +
            "    sky += mix(accentA, vec3(1.0), 0.6) * pow(sunDot, 42.0) * 0.9;\n" +
            "    sky += accentA * pow(sunDot, 6.0) * 0.20;\n" +
            "\n" +
            "    // Subtle drifting aurora ribbon\n" +
            "    if (elev > 0.05) {\n" +
            "        float wave = sin(azim * 3.0 + uTime * 0.18) * 0.06 + sin(azim * 7.0 - uTime * 0.11) * 0.025;\n" +
            "        float band = exp(-pow((elev - 0.32 - wave) * 10.0, 2.0));\n" +
            "        sky += mix(accentA, accentB, 0.5 + 0.5 * sin(azim * 2.0 + uTime * 0.12)) * band * 0.24;\n" +
            "    }\n" +
            "\n" +
            "    // Crisp twinkling stars above horizon\n" +
            "    if (elev > 0.12) {\n" +
            "        vec2 sg = vec2(azim * 18.0, elev * 28.0);\n" +
            "        float star = hash21(floor(sg));\n" +
            "        if (star > 0.992) {\n" +
            "            vec2 fc = fract(sg) - 0.5;\n" +
            "            float b = smoothstep(0.18, 0.03, length(fc));\n" +
            "            float tw = 0.65 + 0.35 * sin(uTime * 2.5 + star * 90.0);\n" +
            "            sky += vec3(0.85, 0.93, 1.0) * b * tw * smoothstep(0.12, 0.35, elev);\n" +
            "        }\n" +
            "    }\n" +
            "\n" +
            "    // Distant stylized mountain silhouette ring around horizon\n" +
            "    float mH = 0.03 + 0.055 * abs(sin(azim * 3.0 + 0.7)) + 0.035 * abs(sin(azim * 7.0 - 1.2)) + 0.015 * sin(azim * 15.0);\n" +
            "    if (elev < mH && elev > -0.02) {\n" +
            "        float rim = smoothstep(0.012, 0.0, abs(elev - mH));\n" +
            "        vec3 mCol = mix(groundCol, horizon * 0.45, clamp(elev / max(mH, 0.01), 0.0, 1.0));\n" +
            "        sky = mCol + accentA * rim * 0.20;\n" +
            "    }\n" +
            "\n" +
            "    // Floor plane intersection (y = 0) with Quest-style circular platform & radial grid\n" +
            "    if (d.y < -0.005) {\n" +
            "        float t = -uCamPos.y / d.y;\n" +
            "        if (t > 0.0 && t < 80.0) {\n" +
            "            vec2 fp = uCamPos.xz + d.xz * t;\n" +
            "            float r = length(fp);\n" +
            "            float fog = exp(-r * 0.085);\n" +
            "            vec2 grid = abs(fract(fp * 0.5 - 0.5) - 0.5) / max(fwidth(fp * 0.5), vec2(0.001));\n" +
            "            float gLine = 1.0 - min(min(grid.x, grid.y), 1.0);\n" +
            "            float ring1 = smoothstep(0.06, 0.01, abs(r - 1.8));\n" +
            "            float ring2 = smoothstep(0.08, 0.01, abs(r - 3.6));\n" +
            "            float platform = smoothstep(2.0, 1.75, r);\n" +
            "            vec3 fCol = mix(groundCol, vec3(0.05, 0.09, 0.17), platform * 0.7);\n" +
            "            fCol += mix(accentA, accentB, clamp(r * 0.12, 0.0, 1.0)) * gLine * fog * 0.28;\n" +
            "            fCol += accentA * (ring1 * 0.65 + ring2 * 0.25);\n" +
            "            sky = mix(horizon * 0.55, fCol, fog);\n" +
            "        }\n" +
            "    }\n" +
            "    return sky;\n" +
            "}\n" +
            "\n" +
            "void main() {\n" +
            "    vec3 virt = sampleVirtualHome(normalize(vRayDir));\n" +
            "    vec3 col = virt;\n" +
            "    if (uPassthroughOn == 1) {\n" +
            "        vec2 camUv = vec2(vUv.x, 1.0 - vUv.y);\n" +
            "        vec3 cam = texture(uCameraTex, camUv).rgb;\n" +
            "        // Blend real room behind UI; add subtle spatial ground ring for MR anchoring\n" +
            "        col = mix(virt * 0.35, cam, uPassthroughAlpha);\n" +
            "        if (vRayDir.y < -0.02) {\n" +
            "            float t = -uCamPos.y / vRayDir.y;\n" +
            "            if (t > 0.0 && t < 12.0) {\n" +
            "                float r = length(uCamPos.xz + vRayDir.xz * t);\n" +
            "                float ring = smoothstep(0.05, 0.01, abs(r - 1.8));\n" +
            "                col += vec3(0.0, 0.88, 1.0) * ring * 0.55;\n" +
            "            }\n" +
            "        }\n" +
            "    }\n" +
            "    fragColor = vec4(col, 1.0);\n" +
            "}\n";

    // 2. 3D Textured SpatialPanel shader
    public static final String PANEL_VERTEX =
            "#version 300 es\n" +
            "layout(location = 0) in vec3 aPos;\n" +
            "layout(location = 1) in vec2 aUv;\n" +
            "uniform mat4 uMvp;\n" +
            "out vec2 vUv;\n" +
            "void main() {\n" +
            "    vUv = aUv;\n" +
            "    gl_Position = uMvp * vec4(aPos, 1.0);\n" +
            "}\n";

    public static final String PANEL_FRAGMENT =
            "#version 300 es\n" +
            "precision mediump float;\n" +
            "in vec2 vUv;\n" +
            "out vec4 fragColor;\n" +
            "uniform sampler2D uTex;\n" +
            "void main() {\n" +
            "    vec4 c = texture(uTex, vUv);\n" +
            "    if (c.a < 0.02) discard;\n" +
            "    fragColor = c;\n" +
            "}\n";

    // 3. Solid colored 3D laser ray & reticle shader
    public static final String LINE_VERTEX =
            "#version 300 es\n" +
            "layout(location = 0) in vec3 aPos;\n" +
            "uniform mat4 uVp;\n" +
            "uniform float uPointSize;\n" +
            "void main() {\n" +
            "    gl_PointSize = uPointSize;\n" +
            "    gl_Position = uVp * vec4(aPos, 1.0);\n" +
            "}\n";

    public static final String LINE_FRAGMENT =
            "#version 300 es\n" +
            "precision mediump float;\n" +
            "uniform vec4 uColor;\n" +
            "out vec4 fragColor;\n" +
            "void main() {\n" +
            "    fragColor = uColor;\n" +
            "}\n";

    // 4. Screen post-process barrel distortion shader (blits left/right eye FBOs to screen)
    public static final String BLIT_VERTEX =
            "#version 300 es\n" +
            "layout(location = 0) in vec2 aPos;\n" +
            "layout(location = 1) in vec2 aUv;\n" +
            "out vec2 vUv;\n" +
            "void main() {\n" +
            "    vUv = aUv;\n" +
            "    gl_Position = vec4(aPos, 0.0, 1.0);\n" +
            "}\n";

    public static final String BLIT_FRAGMENT =
            "#version 300 es\n" +
            "precision mediump float;\n" +
            "in vec2 vUv;\n" +
            "out vec4 fragColor;\n" +
            "uniform sampler2D uEyeTex;\n" +
            "uniform int uDistortionOn;\n" +
            "uniform float uK1;\n" +
            "uniform float uK2;\n" +
            "uniform float uChromatic;\n" +
            "uniform float uScale;\n" +
            "uniform vec2 uLensCenterOffset;\n" +
            "uniform int uIsRightEye;\n" +
            "\n" +
            "vec2 barrel(vec2 p, float k1, float k2) {\n" +
            "    float r2 = dot(p, p);\n" +
            "    return p * (1.0 + k1 * r2 + k2 * r2 * r2);\n" +
            "}\n" +
            "\n" +
            "void main() {\n" +
            "    float eyeSign = uIsRightEye == 1 ? 1.0 : -1.0;\n" +
            "    vec2 centered = (vUv - 0.5) * 2.0 - vec2(uLensCenterOffset.x * eyeSign, uLensCenterOffset.y);\n" +
            "    centered *= uScale;\n" +
            "    vec2 uvR, uvG, uvB;\n" +
            "    if (uDistortionOn == 1) {\n" +
            "        uvR = barrel(centered, uK1 + uChromatic, uK2) * 0.5 + 0.5;\n" +
            "        uvG = barrel(centered, uK1, uK2) * 0.5 + 0.5;\n" +
            "        uvB = barrel(centered, uK1 - uChromatic, uK2) * 0.5 + 0.5;\n" +
            "    } else {\n" +
            "        uvR = uvG = uvB = centered * 0.5 + 0.5;\n" +
            "    }\n" +
            "    if (uvG.x < 0.0 || uvG.x > 1.0 || uvG.y < 0.0 || uvG.y > 1.0) {\n" +
            "        fragColor = vec4(0.0, 0.0, 0.0, 1.0);\n" +
            "        return;\n" +
            "    }\n" +
            "    vec3 col = vec3(\n" +
            "        texture(uEyeTex, clamp(uvR, 0.001, 0.999)).r,\n" +
            "        texture(uEyeTex, clamp(uvG, 0.001, 0.999)).g,\n" +
            "        texture(uEyeTex, clamp(uvB, 0.001, 0.999)).b\n" +
            "    );\n" +
            "    col *= smoothstep(1.38, 0.88, length(centered));\n" +
            "    fragColor = vec4(col, 1.0);\n" +
            "}\n";
}
