package com.pocketvr.app.home;

import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.RectF;
import android.opengl.GLES30;
import android.opengl.GLUtils;

import java.util.ArrayList;
import java.util.List;

/**
 * Floating 3D frosted-glass UI panel in Meta Quest VR Home space.
 * Supports world-space positioning, yaw billboarding toward the user, smooth hand-based moving,
 * one-hand corner scaling, two-hand pinch-to-scale, and ray-plane UV hit testing.
 */
public final class SpatialPanel {
    public static final int HIT_NONE = 0;
    public static final int HIT_BODY = 1;
    public static final int HIT_MOVE_BAR = 2;
    public static final int HIT_SCALE_HANDLE = 3;
    public static final int HIT_BUTTON = 4;

    public static final float MIN_SCALE = 0.55f;
    public static final float MAX_SCALE = 1.85f;

    public final String id;
    public final String title;
    public final int texWidth;
    public final int texHeight;
    public final float baseWidthM;
    public final float baseHeightM;
    public final boolean isDock;

    // Default transform (for Reset Layout)
    public final float defX, defY, defZ, defYawDeg, defScale;

    // Live world transform (OpenVR coordinates: +X right, +Y up, -Z forward)
    public float posX, posY, posZ;
    public float yawDeg;
    public float scale;
    public boolean visible = true;

    // Interaction visual states
    public boolean hovered = false;
    public boolean hoverMoveBar = false;
    public boolean hoverScaleHandle = false;
    public boolean grabbedMove = false;
    public boolean grabbedScale = false;
    public String hoveredButtonId = null;

    // Buttons in bitmap pixel space
    public final List<PanelButton> buttons = new ArrayList<>();

    // Offscreen Canvas + GL texture
    public final Bitmap bitmap;
    public final Canvas canvas;
    public int glTexId = 0;
    public boolean dirty = true;

    // Special grab regions (bitmap pixel coordinates)
    public final RectF moveBarRect = new RectF();
    public final RectF headerDragRect = new RectF();
    public final RectF scaleHandleRect = new RectF();

    // Scratch math for raycast
    private final float[] normal = new float[3];
    private final float[] right = new float[3];
    private final float[] up = new float[]{0f, 1f, 0f};

    public SpatialPanel(
            String id,
            String title,
            int texWidth,
            int texHeight,
            float baseWidthM,
            float baseHeightM,
            float x, float y, float z,
            float yawDeg,
            float scale,
            boolean isDock) {
        this.id = id;
        this.title = title;
        this.texWidth = texWidth;
        this.texHeight = texHeight;
        this.baseWidthM = baseWidthM;
        this.baseHeightM = baseHeightM;
        this.defX = x;
        this.defY = y;
        this.defZ = z;
        this.defYawDeg = yawDeg;
        this.defScale = scale;
        this.isDock = isDock;

        this.bitmap = Bitmap.createBitmap(texWidth, texHeight, Bitmap.Config.ARGB_8888);
        this.canvas = new Canvas(bitmap);

        if (isDock) {
            moveBarRect.set(texWidth * 0.30f, texHeight - 24f, texWidth * 0.70f, texHeight);
            headerDragRect.setEmpty();
            scaleHandleRect.set(texWidth - 46f, texHeight - 46f, texWidth, texHeight);
        } else {
            headerDragRect.set(0f, 0f, texWidth, 64f);
            moveBarRect.set(texWidth * 0.24f, texHeight - 42f, texWidth * 0.76f, texHeight);
            scaleHandleRect.set(texWidth - 78f, texHeight - 78f, texWidth, texHeight);
        }

        resetTransform();
    }

    public void resetTransform() {
        this.posX = defX;
        this.posY = defY;
        this.posZ = defZ;
        this.yawDeg = defYawDeg;
        this.scale = defScale;
        this.dirty = true;
    }

    public void faceUser(float userX, float userZ) {
        float dx = userX - posX;
        float dz = userZ - posZ;
        this.yawDeg = (float) Math.toDegrees(Math.atan2(dx, dz));
    }

    public float worldWidth() {
        return baseWidthM * scale;
    }

    public float worldHeight() {
        return baseHeightM * scale;
    }

    public void clampScale(float s) {
        this.scale = Math.max(MIN_SCALE, Math.min(MAX_SCALE, s));
    }

    public void markDirty() {
        this.dirty = true;
    }

    public void clearInteraction() {
        if (hovered || hoverMoveBar || hoverScaleHandle || hoveredButtonId != null) {
            hovered = false;
            hoverMoveBar = false;
            hoverScaleHandle = false;
            hoveredButtonId = null;
            dirty = true;
        }
    }

    public void ensureGlTexture() {
        if (glTexId == 0) {
            int[] ids = new int[1];
            GLES30.glGenTextures(1, ids, 0);
            glTexId = ids[0];
            GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, glTexId);
            GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MIN_FILTER, GLES30.GL_LINEAR);
            GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MAG_FILTER, GLES30.GL_LINEAR);
            GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_S, GLES30.GL_CLAMP_TO_EDGE);
            GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_T, GLES30.GL_CLAMP_TO_EDGE);
            GLUtils.texImage2D(GLES30.GL_TEXTURE_2D, 0, bitmap, 0);
            dirty = false;
        } else if (dirty) {
            GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, glTexId);
            GLUtils.texSubImage2D(GLES30.GL_TEXTURE_2D, 0, 0, 0, bitmap);
            dirty = false;
        }
    }

    public void releaseGl() {
        if (glTexId != 0) {
            GLES30.glDeleteTextures(1, new int[]{glTexId}, 0);
            glTexId = 0;
        }
    }

    public void release() {
        releaseGl();
        if (!bitmap.isRecycled()) bitmap.recycle();
    }

    /** Raycast result container. */
    public static final class RayHit {
        public float distance;
        public float u, v;       // 0..1 panel UV (top-left origin)
        public float px, py;     // Bitmap pixel coords
        public float wx, wy, wz; // World hit point
        public int hitZone;
        public PanelButton button;
    }

    /**
     * Intersect a world-space ray against this oriented vertical quad panel.
     */
    public boolean intersectRay(
            float ox, float oy, float oz,
            float dx, float dy, float dz,
            RayHit out) {
        if (!visible) return false;

        double rad = Math.toRadians(yawDeg);
        float sy = (float) Math.sin(rad);
        float cy = (float) Math.cos(rad);
        // Panel front normal points toward +Z when yawDeg == 0
        normal[0] = sy;
        normal[1] = 0f;
        normal[2] = cy;

        float denom = normal[0] * dx + normal[1] * dy + normal[2] * dz;
        // Allow hitting front face (ray moving opposite normal)
        if (denom > -1e-4f) return false;

        float t = ((posX - ox) * normal[0] + (posY - oy) * normal[1] + (posZ - oz) * normal[2]) / denom;
        if (t <= 0.12f || t > 8.0f) return false;

        float hx = ox + dx * t;
        float hy = oy + dy * t;
        float hz = oz + dz * t;

        // Right vector when facing +Z is +X -> rotated around Y by yawDeg
        right[0] = cy;
        right[1] = 0f;
        right[2] = -sy;

        float relX = hx - posX;
        float relY = hy - posY;
        float relZ = hz - posZ;

        float localX = relX * right[0] + relY * right[1] + relZ * right[2];
        float localY = relX * up[0] + relY * up[1] + relZ * up[2];

        float halfW = worldWidth() * 0.5f;
        float halfH = worldHeight() * 0.5f;

        if (Math.abs(localX) > halfW || Math.abs(localY) > halfH) return false;

        float u = (localX / worldWidth()) + 0.5f;
        float v = 0.5f - (localY / worldHeight());
        float px = u * texWidth;
        float py = v * texHeight;

        out.distance = t;
        out.u = u;
        out.v = v;
        out.px = px;
        out.py = py;
        out.wx = hx;
        out.wy = hy;
        out.wz = hz;
        out.button = null;

        // Check corner scale handle first (highest priority on edge)
        if (scaleHandleRect.contains(px, py)) {
            out.hitZone = HIT_SCALE_HANDLE;
            return true;
        }

        // Check buttons
        for (int i = 0; i < buttons.size(); i++) {
            PanelButton b = buttons.get(i);
            if (b.contains(px, py)) {
                out.hitZone = HIT_BUTTON;
                out.button = b;
                return true;
            }
        }

        // Check bottom grab bar or top header drag bar
        if (moveBarRect.contains(px, py) || headerDragRect.contains(px, py)) {
            out.hitZone = HIT_MOVE_BAR;
            return true;
        }

        out.hitZone = HIT_BODY;
        return true;
    }

    /** Draw common frosted-glass card chrome, move pill bar, and corner scale handle. */
    public void drawGlassChrome(Canvas c, Paint p, boolean accentMr, int accentColor) {
        c.drawColor(0, android.graphics.PorterDuff.Mode.CLEAR);
        RectF full = new RectF(6, 6, texWidth - 6, texHeight - 6);
        float radius = isDock ? 42f : 32f;

        // Frosted glass panel fill (slightly more translucent in MR mode so room stays visible)
        p.reset();
        p.setAntiAlias(true);
        p.setStyle(Paint.Style.FILL);
        p.setColor(accentMr ? 0xBD0E1626 : 0xDA10182B);
        c.drawRoundRect(full, radius, radius, p);

        // Soft inner top sheen
        p.setColor(0x16FFFFFF);
        c.drawRoundRect(new RectF(10, 10, texWidth - 10, isDock ? 40 : 62), radius * 0.7f, radius * 0.7f, p);

        // Outer glass border glow when hovered/grabbed
        p.setStyle(Paint.Style.STROKE);
        if (grabbedMove || grabbedScale) {
            p.setColor(0xFFFFD166);
            p.setStrokeWidth(5f);
        } else if (hovered) {
            p.setColor(accentColor);
            p.setStrokeWidth(3.5f);
        } else {
            p.setColor(0x558AA8D4);
            p.setStrokeWidth(2f);
        }
        c.drawRoundRect(full, radius, radius, p);

        if (!isDock) {
            // Header title
            p.setStyle(Paint.Style.FILL);
            p.setColor(0xFFF3F6FC);
            p.setTextSize(26f);
            p.setFakeBoldText(true);
            c.drawText(title, 30f, 44f, p);

            // Subtle scale indicator badge in header
            p.setFakeBoldText(false);
            p.setTextSize(17f);
            p.setColor(grabbedScale ? 0xFFFFD166 : 0xFF94A3B8);
            String sLabel = String.format("%.0f%%", scale * 100f);
            float sw = p.measureText(sLabel);
            c.drawText(sLabel, texWidth - 32f - sw, 41f, p);

            // Bottom Quest-style Move Grab Bar pill
            float barW = 190f;
            float barH = 12f;
            float bx = (texWidth - barW) * 0.5f;
            float by = texHeight - 24f;
            p.setColor(grabbedMove ? 0xFFFFD166 : (hoverMoveBar ? accentColor : 0x99FFFFFF));
            c.drawRoundRect(new RectF(bx, by, bx + barW, by + barH), 6f, 6f, p);

            // Bottom-right corner Scale Handle (curved diagonal lines like Quest resize grip)
            p.setStyle(Paint.Style.STROKE);
            p.setStrokeWidth(hoverScaleHandle || grabbedScale ? 5f : 3.5f);
            p.setStrokeCap(Paint.Cap.ROUND);
            p.setColor(grabbedScale ? 0xFFFFD166 : (hoverScaleHandle ? accentColor : 0xAA94A3B8));
            float rx = texWidth - 22f;
            float ry = texHeight - 22f;
            c.drawLine(rx - 22f, ry, rx, ry - 22f, p);
            c.drawLine(rx - 12f, ry, rx, ry - 12f, p);
        }
    }
}
