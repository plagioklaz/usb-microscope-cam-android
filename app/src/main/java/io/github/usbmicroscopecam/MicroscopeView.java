package io.github.usbmicroscopecam;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Matrix;
import android.graphics.Paint;
import android.graphics.RectF;
import android.view.GestureDetector;
import android.view.MotionEvent;
import android.view.ScaleGestureDetector;
import android.view.View;

import java.util.Locale;

public final class MicroscopeView extends View {
    private static final double[] NICE_STEPS_MM = {
            10.0, 5.0, 2.0, 1.0, 0.5, 0.2, 0.1, 0.05, 0.02, 0.01, 0.005
    };

    private final Paint imagePaint = new Paint(Paint.FILTER_BITMAP_FLAG);
    private final Paint gridPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint crossPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint scalePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint textPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint bgPaint = new Paint(Paint.ANTI_ALIAS_FLAG);

    private final ScaleGestureDetector scaleDetector;
    private final GestureDetector gestureDetector;

    private volatile Bitmap frameBitmap;
    private float userScale = 1.0f;
    private float panX = 0f;
    private float panY = 0f;
    private float pixelsPerMm = 200.0f;
    private boolean showGrid = true;

    public MicroscopeView(Context context) {
        super(context);
        gridPaint.setColor(Color.argb(115, 0, 255, 160));
        gridPaint.setStrokeWidth(1.5f);

        crossPaint.setColor(Color.argb(190, 255, 220, 40));
        crossPaint.setStrokeWidth(2.0f);

        scalePaint.setColor(Color.WHITE);
        scalePaint.setStrokeWidth(4.0f);

        textPaint.setColor(Color.WHITE);
        textPaint.setTextSize(34f);

        bgPaint.setColor(Color.argb(165, 0, 0, 0));

        scaleDetector = new ScaleGestureDetector(context, new ScaleGestureDetector.SimpleOnScaleGestureListener() {
            @Override
            public boolean onScale(ScaleGestureDetector detector) {
                float prev = userScale;
                userScale = Math.max(1.0f, Math.min(12.0f, userScale * detector.getScaleFactor()));
                float ratio = userScale / prev;
                float fx = detector.getFocusX() - getWidth() * 0.5f;
                float fy = detector.getFocusY() - getHeight() * 0.5f;
                panX = (panX - fx) * ratio + fx;
                panY = (panY - fy) * ratio + fy;
                clampPan();
                invalidate();
                return true;
            }
        });

        gestureDetector = new GestureDetector(context, new GestureDetector.SimpleOnGestureListener() {
            @Override
            public boolean onScroll(MotionEvent e1, MotionEvent e2, float dx, float dy) {
                if (e2.getPointerCount() == 1) {
                    panX -= dx;
                    panY -= dy;
                    clampPan();
                    invalidate();
                    return true;
                }
                return false;
            }

            @Override
            public boolean onDoubleTap(MotionEvent e) {
                resetView();
                return true;
            }
        });
    }

    public void setFrameBitmap(Bitmap bmp) {
        this.frameBitmap = bmp;
        postInvalidateOnAnimation();
    }

    public void setPixelsPerMm(float ppm) {
        this.pixelsPerMm = Math.max(1.0f, ppm);
        invalidate();
    }

    public float getPixelsPerMm() {
        return pixelsPerMm;
    }

    public void toggleGrid() {
        showGrid = !showGrid;
        invalidate();
    }

    public void resetView() {
        userScale = 1.0f;
        panX = 0f;
        panY = 0f;
        invalidate();
    }

    private void clampPan() {
        float maxX = getWidth() * (userScale - 1f) * 0.5f;
        float maxY = getHeight() * (userScale - 1f) * 0.5f;
        panX = Math.max(-maxX, Math.min(maxX, panX));
        panY = Math.max(-maxY, Math.min(maxY, panY));
    }

    @Override
    public boolean onTouchEvent(MotionEvent event) {
        boolean s = scaleDetector.onTouchEvent(event);
        boolean g = gestureDetector.onTouchEvent(event);
        return s || g || super.onTouchEvent(event);
    }

    public void renderScene(Canvas canvas, int w, int h) {
        canvas.drawColor(Color.BLACK);
        Bitmap bmp = frameBitmap;
        float baseScale = 1f;
        float left = 0f;
        float top = 0f;

        if (bmp != null && !bmp.isRecycled()) {
            boolean rotate90 = (h > w) && (bmp.getWidth() > bmp.getHeight());
            float effW = rotate90 ? bmp.getHeight() : bmp.getWidth();
            float effH = rotate90 ? bmp.getWidth() : bmp.getHeight();
            float sx = (float) w / effW;
            float sy = (float) h / effH;
            baseScale = Math.min(sx, sy);
            float totalScale = baseScale * userScale;

            Matrix m = new Matrix();
            m.postTranslate(-bmp.getWidth() * 0.5f, -bmp.getHeight() * 0.5f);
            if (rotate90) {
                m.postRotate(90f);
            }
            m.postScale(totalScale, totalScale);
            m.postTranslate(w * 0.5f + panX, h * 0.5f + panY);
            canvas.drawBitmap(bmp, m, imagePaint);
        }

        float screenPxPerMm = Math.max(0.01f, pixelsPerMm * baseScale * userScale);
        double stepMm = pickStepMm(screenPxPerMm, Math.min(w, h) * 0.14f);
        float stepPx = (float) (stepMm * screenPxPerMm);

        if (showGrid && stepPx >= 18f) {
            float cx = w * 0.5f + panX;
            float cy = h * 0.5f + panY;
            for (float x = cx; x <= w; x += stepPx) canvas.drawLine(x, 0, x, h, gridPaint);
            for (float x = cx - stepPx; x >= 0; x -= stepPx) canvas.drawLine(x, 0, x, h, gridPaint);
            for (float y = cy; y <= h; y += stepPx) canvas.drawLine(0, y, w, y, gridPaint);
            for (float y = cy - stepPx; y >= 0; y -= stepPx) canvas.drawLine(0, y, w, y, gridPaint);

            canvas.drawLine(cx - 24f, cy, cx + 24f, cy, crossPaint);
            canvas.drawLine(cx, cy - 24f, cx, cy + 24f, crossPaint);
        }

        // Millimeter / sub-millimeter scale bar at bottom-left
        float barX = 36f;
        float barY = h - 54f;
        String label = formatMm(stepMm) + String.format(Locale.US, "  (%.1fx)", userScale);
        float textW = textPaint.measureText(label);
        float boxW = Math.max(stepPx, textW) + 32f;
        canvas.drawRoundRect(new RectF(barX - 16f, barY - 58f, barX - 16f + boxW, barY + 20f), 12f, 12f, bgPaint);
        canvas.drawLine(barX, barY, barX + stepPx, barY, scalePaint);
        canvas.drawLine(barX, barY - 10f, barX, barY + 10f, scalePaint);
        canvas.drawLine(barX + stepPx, barY - 10f, barX + stepPx, barY + 10f, scalePaint);
        canvas.drawText(label, barX, barY - 18f, textPaint);
    }

    @Override
    protected void onDraw(Canvas canvas) {
        super.onDraw(canvas);
        renderScene(canvas, getWidth(), getHeight());
    }

    private double pickStepMm(float pxPerMm, float targetPx) {
        double best = NICE_STEPS_MM[0];
        double bestDiff = Double.MAX_VALUE;
        for (double s : NICE_STEPS_MM) {
            double px = s * pxPerMm;
            double diff = Math.abs(px - targetPx);
            if (diff < bestDiff) {
                bestDiff = diff;
                best = s;
            }
        }
        return best;
    }

    private String formatMm(double mm) {
        if (mm >= 1.0) return String.format(Locale.US, "%.0f mm", mm);
        if (mm >= 0.1) return String.format(Locale.US, "%.1f mm", mm);
        if (mm >= 0.01) return String.format(Locale.US, "%.2f mm", mm);
        return String.format(Locale.US, "%.3f mm", mm);
    }
}
