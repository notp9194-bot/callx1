package com.callx.app.chat.bubblecolor;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RectF;
import android.view.MotionEvent;
import android.view.View;

/**
 * v1074 — vertical brightness pill (Android quick-settings style): sun disc on top, light rounded
 * track below with a dark filled pill growing from the bottom and a scalloped "brightness" badge on
 * the fill's top edge. level 1 = original wallpaper, 0 = darkest.
 *
 * Zero allocation in onDraw/touch; only this tiny view invalidates while dragging (the dim itself is a
 * separate overlay whose alpha is changed by the listener, which costs no re-record).
 */
final class WallpaperDimSlider extends View {

    interface Listener { void onLevel(float level, boolean fromUser); }

    private static final int TRACK = 0xFFE8EAEB, FILL = 0xFF171A1C, LINE = 0xFFBDC1C3, WHITE = 0xFFFFFFFF;

    private final Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final RectF r = new RectF();
    private final Path badge = new Path();
    private final float d;
    private final float discSize, gap, pillW, inset, minFill;
    private float level = 1f;
    private float top, bottom;          // pill vertical extent (set in onSizeChanged)
    private Listener listener;
    private float badgeR = -1f;

    WallpaperDimSlider(Context c) {
        super(c);
        d = c.getResources().getDisplayMetrics().density;
        discSize = 48 * d;
        gap = 10 * d;
        pillW = 52 * d;
        inset = 6 * d;
        minFill = pillW - 2 * inset;     // fill is never thinner than a circle
        setContentDescription("Wallpaper brightness");
    }

    void setListener(Listener l) { listener = l; }

    float level() { return level; }

    void setLevel(float v) {
        level = Math.max(0f, Math.min(1f, v));
        invalidate();
    }

    static int desiredWidthPx(Context c) { return Math.round(52 * c.getResources().getDisplayMetrics().density); }

    @Override
    protected void onMeasure(int wSpec, int hSpec) {
        final int w = Math.round(pillW);
        final int h = Math.round(discSize + gap + 210 * d);
        setMeasuredDimension(w, h);
    }

    @Override
    protected void onSizeChanged(int w, int h, int ow, int oh) {
        top = discSize + gap;
        bottom = h;
    }

    @Override
    protected void onDraw(Canvas c) {
        final float cx = pillW / 2f;

        // sun disc
        p.setStyle(Paint.Style.FILL);
        p.setColor(WHITE);
        c.drawCircle(cx, discSize / 2f, discSize / 2f, p);
        drawSun(c, cx, discSize / 2f);

        // track
        p.setColor(TRACK);
        r.set(0, top, pillW, bottom);
        c.drawRoundRect(r, pillW / 2f, pillW / 2f, p);

        // fill height
        final float inner = (bottom - top) - 2 * inset;
        final float fh = minFill + (inner - minFill) * level;
        final float fTop = bottom - inset - fh;

        // unfilled thin line
        if (fTop - (top + inset) > 14 * d) {
            p.setColor(LINE);
            p.setStrokeWidth(3 * d);
            p.setStrokeCap(Paint.Cap.ROUND);
            p.setStyle(Paint.Style.STROKE);
            c.drawLine(cx, top + inset + 8 * d, cx, fTop - 12 * d, p);
            p.setStyle(Paint.Style.FILL);
        }

        // dark fill
        p.setColor(FILL);
        r.set(inset, fTop, pillW - inset, bottom - inset);
        c.drawRoundRect(r, (pillW - 2 * inset) / 2f, (pillW - 2 * inset) / 2f, p);

        // badge on the fill's top
        drawBadge(c, cx, fTop + (pillW - 2 * inset) / 2f);
    }

    private void drawSun(Canvas c, float cx, float cy) {
        p.setColor(FILL);
        p.setStyle(Paint.Style.STROKE);
        p.setStrokeWidth(2f * d);
        p.setStrokeCap(Paint.Cap.ROUND);
        c.drawCircle(cx, cy, 6f * d, p);
        for (int i = 0; i < 8; i++) {
            final double a = Math.PI / 4 * i;
            final float cos = (float) Math.cos(a), sin = (float) Math.sin(a);
            c.drawLine(cx + cos * 10f * d, cy + sin * 10f * d, cx + cos * 13f * d, cy + sin * 13f * d, p);
        }
        p.setStyle(Paint.Style.FILL);
    }

    private void drawBadge(Canvas c, float cx, float cy) {
        if (badgeR < 0f) {
            badgeR = 11f * d;
            badge.reset();
            final int n = 8;
            final float ro = badgeR, ri = badgeR * 0.82f;
            for (int i = 0; i < n * 2; i++) {
                final double a = Math.PI / n * i - Math.PI / 2;
                final float rr = (i % 2 == 0) ? ro : ri;
                final float x = (float) Math.cos(a) * rr, y = (float) Math.sin(a) * rr;
                if (i == 0) badge.moveTo(x, y); else badge.lineTo(x, y);
            }
            badge.close();
        }
        c.save();
        c.translate(cx, cy);
        p.setStyle(Paint.Style.STROKE);
        p.setStrokeJoin(Paint.Join.ROUND);
        p.setStrokeWidth(2f * d);
        p.setColor(WHITE);
        c.drawPath(badge, p);
        p.setStyle(Paint.Style.FILL);
        // lower half-disc, like the reference icon
        r.set(-5f * d, -5f * d, 5f * d, 5f * d);
        c.drawArc(r, 0, 180, true, p);
        c.restore();
    }

    @Override
    public boolean onTouchEvent(MotionEvent e) {
        switch (e.getActionMasked()) {
            case MotionEvent.ACTION_DOWN:
                getParent().requestDisallowInterceptTouchEvent(true);
                update(e.getY());
                return true;
            case MotionEvent.ACTION_MOVE:
                update(e.getY());
                return true;
            case MotionEvent.ACTION_UP:
            case MotionEvent.ACTION_CANCEL:
                return true;
        }
        return super.onTouchEvent(e);
    }

    private void update(float y) {
        final float inner = (bottom - top) - 2 * inset;
        final float fh = (bottom - inset) - y;
        final float v = Math.max(0f, Math.min(1f, (fh - minFill) / (inner - minFill)));
        if (v == level) return;
        level = v;
        invalidate();
        if (listener != null) listener.onLevel(level, true);
    }
}
