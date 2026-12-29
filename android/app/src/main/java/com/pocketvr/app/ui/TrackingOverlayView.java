package com.pocketvr.app.ui;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.RectF;
import android.util.AttributeSet;
import android.view.View;

import com.pocketvr.app.model.ControllerState;
import com.pocketvr.app.model.HandDetection;
import com.pocketvr.app.model.TrackingSnapshot;

/**
 * Live rear-camera overlay drawing VIO optical flow vectors, Left/Right hand bounding boxes,
 * fingertip peaks, pinch/trigger bars, wrist axes, and head 6DoF telemetry.
 */
public final class TrackingOverlayView extends View {
    private final TrackingSnapshot snap = new TrackingSnapshot();
    private final float[] euler = new float[3];

    private final Paint flowPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint boxLeft = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint boxRight = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint tipPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint textPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint bgPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint barBg = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint barFg = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final RectF rect = new RectF();

    public TrackingOverlayView(Context context) {
        super(context);
        init();
    }

    public TrackingOverlayView(Context context, AttributeSet attrs) {
        super(context, attrs);
        init();
    }

    private void init() {
        flowPaint.setColor(0xBB10B981);
        flowPaint.setStrokeWidth(3f);

        boxLeft.setColor(0xFF00E5FF);
        boxLeft.setStyle(Paint.Style.STROKE);
        boxLeft.setStrokeWidth(4f);

        boxRight.setColor(0xFF7C4DFF);
        boxRight.setStyle(Paint.Style.STROKE);
        boxRight.setStrokeWidth(4f);

        tipPaint.setColor(0xFFFFD166);
        tipPaint.setStyle(Paint.Style.FILL);

        textPaint.setColor(0xFFF3F6FC);
        textPaint.setTextSize(28f);

        bgPaint.setColor(0xAA090D16);
        bgPaint.setStyle(Paint.Style.FILL);

        barBg.setColor(0x66FFFFFF);
        barFg.setColor(0xFF00E5FF);
    }

    public void updateSnapshot(TrackingSnapshot newSnap) {
        snap.copyFrom(newSnap);
        postInvalidateOnAnimation();
    }

    @Override
    protected void onDraw(Canvas canvas) {
        super.onDraw(canvas);
        int w = getWidth();
        int h = getHeight();
        if (w <= 0 || h <= 0) return;

        // 1. Optical-flow VIO vectors (green arrows across background features)
        for (int i = 0; i < snap.flowVectorCount; i++) {
            int b = i * 4;
            float x0 = snap.flowVectors[b] * w;
            float y0 = snap.flowVectors[b + 1] * h;
            float x1 = snap.flowVectors[b + 2] * w;
            float y1 = snap.flowVectors[b + 3] * h;
            canvas.drawCircle(x0, y0, 4f, flowPaint);
            canvas.drawLine(x0, y0, x1, y1, flowPaint);
        }

        // 2. Left & Right Hand Controller overlays
        drawHand(canvas, snap.leftDet, snap.left, w, h, boxLeft, "LEFT", 0xFF00E5FF);
        drawHand(canvas, snap.rightDet, snap.right, w, h, boxRight, "RIGHT", 0xFF7C4DFF);

        // 3. Top-left 6DoF Telemetry pill
        snap.head.toEulerDegrees(euler);
        rect.set(20f, 20f, 540f, 150f);
        canvas.drawRoundRect(rect, 16f, 16f, bgPaint);
        canvas.drawText(
                String.format("POS: %.2f, %.2f, %.2f m", snap.head.px, snap.head.py, snap.head.pz),
                40f, 60f, textPaint);
        canvas.drawText(
                String.format("ROT: P%.0f Y%.0f R%.0f°", euler[0], euler[1], euler[2]),
                40f, 96f, textPaint);
        canvas.drawText(
                String.format("VIO: %d pts  |  CAM: %.1f ms", snap.vioFeatureCount, snap.cameraFrameMs),
                40f, 132f, textPaint);
    }

    private void drawHand(Canvas c, HandDetection det, ControllerState ctrl, int w, int h,
                          Paint boxPaint, String label, int accentColor) {
        if (!det.active) return;

        rect.set(det.minX * w, det.minY * h, det.maxX * w, det.maxY * h);
        c.drawRoundRect(rect, 18f, 18f, boxPaint);

        float cx = det.cx * w;
        float cy = det.cy * h;
        // Wrist axis line
        float ax = (float) Math.cos(det.wristAngleRad) * 55f;
        float ay = (float) Math.sin(det.wristAngleRad) * 55f;
        c.drawLine(cx - ax, cy - ay, cx + ax, cy + ay, boxPaint);
        c.drawCircle(cx, cy, 10f, boxPaint);

        // Fingertip peaks
        for (int i = 0; i < det.tipCount; i++) {
            float tx = det.tipX[i] * w;
            float ty = det.tipY[i] * h;
            c.drawLine(cx, cy, tx, ty, boxPaint);
            c.drawCircle(tx, ty, 11f, tipPaint);
        }

        // Info badge above hand
        float lx = Math.max(16f, Math.min(w - 280f, rect.left));
        float ly = Math.max(170f, rect.top - 12f);
        RectF badge = new RectF(lx, ly - 78f, lx + 270f, ly);
        c.drawRoundRect(badge, 12f, 12f, bgPaint);
        String gText = label + " • " + ControllerState.gestureLabel(det.gesture);
        c.drawText(gText, lx + 12f, ly - 48f, textPaint);
        c.drawText(String.format("Z: %.2fm  T:%.0f%% G:%.0f%%",
                det.estimatedDepthM, ctrl.trigger * 100f, ctrl.grip * 100f),
                lx + 12f, ly - 16f, textPaint);

        // Trigger progress bar
        float bw = badge.width() - 24f;
        barFg.setColor(accentColor);
        c.drawRect(lx + 12f, ly - 6f, lx + 12f + bw, ly - 2f, barBg);
        c.drawRect(lx + 12f, ly - 6f, lx + 12f + bw * Math.max(ctrl.trigger, ctrl.grip), ly - 2f, barFg);
    }
}
