package com.pocketvr.app.ui;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.util.AttributeSet;
import android.view.View;

/**
 * Interactive stereo barrel distortion grid preview used in CalibrationActivity.
 */
public final class LensPreviewView extends View {
    private float k1 = 0.22f;
    private float k2 = 0.24f;
    private float ipdMm = 64f;
    private boolean distortionEnabled = true;

    private final Paint gridPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint borderPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint centerPaint = new Paint(Paint.ANTI_ALIAS_FLAG);

    public LensPreviewView(Context context) {
        super(context);
        init();
    }

    public LensPreviewView(Context context, AttributeSet attrs) {
        super(context, attrs);
        init();
    }

    private void init() {
        gridPaint.setColor(0xFF00E5FF);
        gridPaint.setStrokeWidth(2f);
        borderPaint.setColor(0xFF334155);
        borderPaint.setStyle(Paint.Style.STROKE);
        borderPaint.setStrokeWidth(3f);
        centerPaint.setColor(0xFF7C4DFF);
        centerPaint.setStrokeWidth(3f);
    }

    public void updateParams(float k1, float k2, float ipdMm, boolean enabled) {
        this.k1 = k1;
        this.k2 = k2;
        this.ipdMm = ipdMm;
        this.distortionEnabled = enabled;
        invalidate();
    }

    @Override
    protected void onDraw(Canvas canvas) {
        super.onDraw(canvas);
        int w = getWidth();
        int h = getHeight();
        if (w <= 0 || h <= 0) return;

        canvas.drawColor(0xFF070B14);
        int halfW = w / 2;
        float ipdShift = (ipdMm - 64f) * 0.015f;

        drawEye(canvas, 0, halfW, h, -ipdShift);
        drawEye(canvas, halfW, halfW, h, ipdShift);
        canvas.drawLine(halfW, 0, halfW, h, centerPaint);
        canvas.drawRect(1, 1, w - 1, h - 1, borderPaint);
    }

    private void drawEye(Canvas c, int ox, int ew, int eh, float shift) {
        float cx = ox + ew * (0.5f + shift);
        float cy = eh * 0.5f;
        float rx = ew * 0.44f;
        float ry = eh * 0.42f;
        int lines = 6;
        int steps = 18;

        for (int i = -lines / 2; i <= lines / 2; i++) {
            float fixed = (float) i / (lines / 2f);
            drawDistortedLine(c, cx, cy, rx, ry, fixed, true, steps);
            drawDistortedLine(c, cx, cy, rx, ry, fixed, false, steps);
        }
    }

    private void drawDistortedLine(Canvas c, float cx, float cy, float rx, float ry,
                                   float fixed, boolean horizontal, int steps) {
        float prevX = 0f, prevY = 0f;
        for (int s = 0; s <= steps; s++) {
            float t = -1f + (2f * s) / steps;
            float nx = horizontal ? t : fixed;
            float ny = horizontal ? fixed : t;

            float dx = nx, dy = ny;
            if (distortionEnabled) {
                float r2 = nx * nx + ny * ny;
                float f = 1f / (1f + k1 * r2 + k2 * r2 * r2);
                dx = nx * f;
                dy = ny * f;
            }
            float px = cx + dx * rx;
            float py = cy + dy * ry;
            if (s > 0) {
                c.drawLine(prevX, prevY, px, py, gridPaint);
            }
            prevX = px;
            prevY = py;
        }
    }
}
