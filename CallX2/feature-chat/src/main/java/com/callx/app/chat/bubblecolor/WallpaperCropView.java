package com.callx.app.chat.bubblecolor;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Matrix;
import android.graphics.Paint;
import android.graphics.RectF;
import android.view.GestureDetector;
import android.view.MotionEvent;
import android.view.ScaleGestureDetector;
import android.view.View;

/**
 * v1072 — full-bleed wallpaper positioner. The view has the SAME aspect ratio as the chat screen, so
 * what the user frames here is exactly what the chat shows (WYSIWYG crop instead of the old blind
 * square centre-crop). One bitmap + one Matrix, drag to move, pinch to zoom, double-tap to reset.
 *
 * Image always covers the view (min scale = cover, translation clamped), so there are never empty
 * edges in the final wallpaper. No allocation in onDraw / touch.
 */
final class WallpaperCropView extends View {

    private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG | Paint.FILTER_BITMAP_FLAG);
    private final Matrix matrix = new Matrix();
    private final float[] v = new float[9];
    private final RectF bounds = new RectF();
    private Bitmap bitmap;
    private int solidColor;          // used when bitmap == null
    private boolean fitted;
    private float minScale = 1f, maxScale = 6f;

    private final ScaleGestureDetector scaler;
    private final GestureDetector gestures;

    WallpaperCropView(Context c) {
        super(c);
        scaler = new ScaleGestureDetector(c, new ScaleGestureDetector.SimpleOnScaleGestureListener() {
            @Override public boolean onScale(ScaleGestureDetector d) {
                if (bitmap == null) return true;
                float f = d.getScaleFactor();
                final float cur = scale();
                final float target = Math.max(minScale, Math.min(maxScale, cur * f));
                f = target / cur;
                matrix.postScale(f, f, d.getFocusX(), d.getFocusY());
                clamp();
                invalidate();
                return true;
            }
        });
        gestures = new GestureDetector(c, new GestureDetector.SimpleOnGestureListener() {
            @Override public boolean onScroll(MotionEvent e1, MotionEvent e2, float dx, float dy) {
                if (bitmap == null) return true;
                matrix.postTranslate(-dx, -dy);
                clamp();
                invalidate();
                return true;
            }
            @Override public boolean onDoubleTap(MotionEvent e) {
                resetFit();
                return true;
            }
        });
    }

    void setBitmap(Bitmap b) {
        bitmap = b;
        fitted = false;
        fitIfReady();
        invalidate();
    }

    void setSolidColor(int color) { solidColor = color; bitmap = null; invalidate(); }

    boolean hasBitmap() { return bitmap != null; }

    Bitmap bitmap() { return bitmap; }

    /** True while the framing is still the initial cover-fit (user did not drag / zoom). */
    boolean isAtFit() {
        if (bitmap == null || !fitted) return false;
        final float s = Math.max(getWidth() / (float) bitmap.getWidth(), getHeight() / (float) bitmap.getHeight());
        matrix.getValues(v);
        return Math.abs(v[Matrix.MSCALE_X] - s) < 1e-3f
                && Math.abs(v[Matrix.MTRANS_X] - (getWidth() - bitmap.getWidth() * s) / 2f) < 1f
                && Math.abs(v[Matrix.MTRANS_Y] - (getHeight() - bitmap.getHeight() * s) / 2f) < 1f;
    }

    void resetFit() { fitted = false; fitIfReady(); invalidate(); }

    @Override
    protected void onSizeChanged(int w, int h, int ow, int oh) {
        super.onSizeChanged(w, h, ow, oh);
        fitted = false;
        fitIfReady();
    }

    private void fitIfReady() {
        if (bitmap == null || getWidth() == 0 || getHeight() == 0 || fitted) return;
        final float s = Math.max(getWidth() / (float) bitmap.getWidth(), getHeight() / (float) bitmap.getHeight());
        minScale = s;
        maxScale = s * 6f;
        matrix.reset();
        matrix.postScale(s, s);
        matrix.postTranslate((getWidth() - bitmap.getWidth() * s) / 2f, (getHeight() - bitmap.getHeight() * s) / 2f);
        fitted = true;
    }

    private float scale() { matrix.getValues(v); return v[Matrix.MSCALE_X]; }

    private void clamp() {
        bounds.set(0, 0, bitmap.getWidth(), bitmap.getHeight());
        matrix.mapRect(bounds);
        float dx = 0, dy = 0;
        if (bounds.left > 0) dx = -bounds.left;
        else if (bounds.right < getWidth()) dx = getWidth() - bounds.right;
        if (bounds.top > 0) dy = -bounds.top;
        else if (bounds.bottom < getHeight()) dy = getHeight() - bounds.bottom;
        if (dx != 0 || dy != 0) matrix.postTranslate(dx, dy);
    }

    @Override
    protected void onDraw(Canvas c) {
        if (bitmap == null) { c.drawColor(solidColor); return; }
        c.drawBitmap(bitmap, matrix, paint);
    }

    @Override
    public boolean onTouchEvent(MotionEvent e) {
        if (bitmap == null) return false;
        getParent().requestDisallowInterceptTouchEvent(true);
        scaler.onTouchEvent(e);
        if (!scaler.isInProgress()) gestures.onTouchEvent(e);
        return true;
    }

    /** Snapshot of the current framing — take on the main thread, hand to {@link #bake}. */
    Matrix matrixSnapshot() { return new Matrix(matrix); }

    /**
     * Renders exactly the framed region into a new {@code outW x outH} bitmap. Thread-safe: works only
     * on the passed snapshot, so it can run on a background thread while the UI stays responsive.
     */
    static Bitmap bake(Bitmap src, Matrix snapshot, int viewW, int outW, int outH, int dimAlpha) {
        if (src == null || viewW <= 0) return null;
        final Matrix m = new Matrix(snapshot);
        final float k = outW / (float) viewW;
        m.postScale(k, k);
        final Bitmap out = Bitmap.createBitmap(outW, outH, Bitmap.Config.ARGB_8888);
        final Canvas cv = new Canvas(out);
        cv.drawBitmap(src, m, new Paint(Paint.ANTI_ALIAS_FLAG | Paint.FILTER_BITMAP_FLAG));
        // v1074: brightness is baked into the file -> the chat pays nothing at runtime for dimming
        if (dimAlpha > 0) cv.drawColor(dimAlpha << 24);
        return out;
    }
}
