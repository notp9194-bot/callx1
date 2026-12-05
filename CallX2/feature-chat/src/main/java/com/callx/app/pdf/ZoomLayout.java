package com.callx.app.pdf;

import android.content.Context;
import android.util.AttributeSet;
import android.view.GestureDetector;
import android.view.MotionEvent;
import android.view.ScaleGestureDetector;
import android.view.View;
import android.view.ViewConfiguration;
import android.widget.FrameLayout;

/**
 * Pinch / double-tap zoom + horizontal pan, GPU transform se (koi re-layout / re-render nahi
 * jab tak gesture chal raha hai). Child ko H/scale height di jaati hai taaki scale ke baad bhi
 * poori screen bhare aur child ka vertical scroll bina kisi hack ke chale.
 *
 * Perf: pinch / animation ke dauran sirf scale+translate (RenderNode property) lagta hai — requestLayout
 * NAHI hota. Child ki height ({@code H / layoutScale}) sirf gesture khatam hone par (settled) ek baar
 * badalti hai. Gesture ke beech scale < layoutScale ho to neeche thodi der khaali patti dikh sakti hai
 * (settle par theek ho jaati hai); scale > layoutScale par kuch nahi dikhta (parent clip karta hai).
 */
public class ZoomLayout extends FrameLayout {

    public interface Listener {
        /** @param settled false pinch ke beech me, true jab gesture khatam ho */
        void onZoom(float scale, boolean settled);
        void onSingleTap();
    }

    public static final float MIN = 1f, MAX = 4f;

    private float scale = 1f;
    private float layoutScale = 1f;          // child ki height is scale par measure hui hai
    private float tx = 0f;
    private Listener listener;
    private final ScaleGestureDetector scaleDetector;
    private final GestureDetector tapDetector;
    private final int slop;
    private float lastX, downX, downY;
    private boolean panning, scaling;

    public ZoomLayout(Context c) { this(c, null); }

    public ZoomLayout(Context c, AttributeSet a) {
        super(c, a);
        slop = ViewConfiguration.get(c).getScaledTouchSlop();
        scaleDetector = new ScaleGestureDetector(c, new ScaleGestureDetector.SimpleOnScaleGestureListener() {
            @Override public boolean onScaleBegin(ScaleGestureDetector d) { scaling = true; return true; }
            @Override public boolean onScale(ScaleGestureDetector d) {
                setScale(scale * d.getScaleFactor(), d.getFocusX(), false);
                return true;
            }
            @Override public void onScaleEnd(ScaleGestureDetector d) {
                scaling = false;
                commitLayout();
                if (listener != null) listener.onZoom(scale, true);
            }
        });
        tapDetector = new GestureDetector(c, new GestureDetector.SimpleOnGestureListener() {
            @Override public boolean onDoubleTap(MotionEvent e) {
                animateTo(scale > 1.2f ? 1f : 2.2f, e.getX());
                return true;
            }
            @Override public boolean onSingleTapConfirmed(MotionEvent e) {
                if (listener != null) listener.onSingleTap();
                return true;
            }
        });
    }

    public void setListener(Listener l) { listener = l; }
    public float getScale() { return scale; }

    @Override
    protected void onMeasure(int wSpec, int hSpec) {
        int w = MeasureSpec.getSize(wSpec), h = MeasureSpec.getSize(hSpec);
        setMeasuredDimension(w, h);
        View ch = getChildAt(0);
        if (ch != null) {
            ch.measure(MeasureSpec.makeMeasureSpec(w, MeasureSpec.EXACTLY),
                    MeasureSpec.makeMeasureSpec(Math.max(1, Math.round(h / layoutScale)), MeasureSpec.EXACTLY));
        }
    }

    @Override
    protected void onLayout(boolean changed, int l, int t, int r, int b) {
        View ch = getChildAt(0);
        if (ch == null) return;
        ch.layout(0, 0, ch.getMeasuredWidth(), ch.getMeasuredHeight());
        ch.setPivotX(0f);
        ch.setPivotY(0f);
        apply();
    }

    private void apply() {
        View ch = getChildAt(0);
        if (ch == null) return;
        float w = getWidth();
        tx = scale <= 1f ? 0f : Math.max(w - w * scale, Math.min(0f, tx));
        ch.setScaleX(scale);
        ch.setScaleY(scale);
        ch.setTranslationX(tx);
    }

    /** focusX = screen x jo jagah par fixed rehna chahiye. */
    public void setScale(float s, float focusX, boolean settled) {
        s = Math.max(MIN, Math.min(MAX, s));
        if (s == scale && !settled) return;
        float contentX = (focusX - tx) / scale;          // child coords
        scale = s;
        tx = focusX - contentX * scale;
        apply();                                          // sirf transform — relayout nahi
        if (settled) commitLayout();
        if (listener != null) listener.onZoom(scale, settled);
    }

    /** Gesture khatam: child ki height ek baar naye scale ke hisaab se. */
    private void commitLayout() {
        if (layoutScale != scale) {
            layoutScale = scale;
            requestLayout();
        }
    }

    public void zoomBy(float factor) { setScale(scale * factor, getWidth() / 2f, true); }
    public void reset() { setScale(1f, getWidth() / 2f, true); }

    private void animateTo(final float target, final float focusX) {
        final float from = scale;
        android.animation.ValueAnimator va = android.animation.ValueAnimator.ofFloat(0f, 1f);
        va.setDuration(160);
        va.addUpdateListener(a -> {
            float f = (float) a.getAnimatedValue();
            setScale(from + (target - from) * f, focusX, f >= 1f);
        });
        va.start();
    }

    @Override
    public boolean onInterceptTouchEvent(MotionEvent e) {
        scaleDetector.onTouchEvent(e);
        tapDetector.onTouchEvent(e);
        switch (e.getActionMasked()) {
            case MotionEvent.ACTION_DOWN:
                downX = lastX = e.getX(); downY = e.getY(); panning = false;
                break;
            case MotionEvent.ACTION_MOVE:
                if (e.getPointerCount() > 1 || scaling) return true;
                if (scale > 1f && !panning) {
                    float dx = Math.abs(e.getX() - downX), dy = Math.abs(e.getY() - downY);
                    if (dx > slop && dx > dy * 1.2f) { panning = true; lastX = e.getX(); return true; }
                }
                break;
            default: break;
        }
        return panning || scaling;
    }

    @Override
    public boolean onTouchEvent(MotionEvent e) {
        scaleDetector.onTouchEvent(e);
        tapDetector.onTouchEvent(e);
        switch (e.getActionMasked()) {
            case MotionEvent.ACTION_MOVE:
                if (panning && e.getPointerCount() == 1) {
                    tx += e.getX() - lastX;
                    lastX = e.getX();
                    apply();
                }
                break;
            case MotionEvent.ACTION_UP:
            case MotionEvent.ACTION_CANCEL:
                panning = false;
                break;
            default: break;
        }
        return true;
    }
}
