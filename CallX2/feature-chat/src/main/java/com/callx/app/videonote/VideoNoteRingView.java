package com.callx.app.videonote;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.RectF;
import android.view.View;

import androidx.annotation.Nullable;

/**
 * One tiny Canvas view = the purple progress ring used for recording AND
 * playback. No layout work after the first measure; progress changes only
 * call invalidate() on this single view (no relayout, no allocations).
 */
public final class VideoNoteRingView extends View {

    public static final int PURPLE = 0xFF7C3AED;
    public static final int PURPLE_LIGHT = 0xFFA78BFA;

    private final Paint track = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint arc = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint glow = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final RectF oval = new RectF();
    private float progress;       // 0..1
    private final float stroke;

    public VideoNoteRingView(Context c) { this(c, 3f); }

    public VideoNoteRingView(Context c, float strokeDp) {
        super(c);
        final float d = c.getResources().getDisplayMetrics().density;
        stroke = strokeDp * d;
        track.setStyle(Paint.Style.STROKE);
        track.setStrokeWidth(stroke);
        track.setColor(0x55FFFFFF);
        arc.setStyle(Paint.Style.STROKE);
        arc.setStrokeWidth(stroke);
        arc.setStrokeCap(Paint.Cap.ROUND);
        arc.setColor(PURPLE);
        glow.setStyle(Paint.Style.STROKE);
        glow.setStrokeWidth(stroke * 2.2f);
        glow.setColor(0x337C3AED);
        setWillNotDraw(false);
    }

    /** Progress 0..1; only invalidates when the arc actually moved by >= ~0.3 deg. */
    public void setProgress(float p) {
        if (p < 0f) p = 0f; else if (p > 1f) p = 1f;
        if (Math.abs(p - progress) < 0.0008f && p != 0f && p != 1f) return;
        progress = p;
        invalidate();
    }

    public void setTrackVisible(boolean v) {
        track.setAlpha(v ? 0x55 : 0);
        invalidate();
    }

    public float getProgress() { return progress; }

    @Override
    protected void onSizeChanged(int w, int h, int ow, int oh) {
        final float inset = stroke * 1.1f;
        oval.set(inset, inset, w - inset, h - inset);
    }

    @Override
    protected void onDraw(Canvas c) {
        c.drawOval(oval, track);
        if (progress > 0f) {
            c.drawArc(oval, -90f, 360f * progress, false, glow);
            c.drawArc(oval, -90f, 360f * progress, false, arc);
        }
    }

    @Override
    public boolean hasOverlappingRendering() { return false; }

    @Nullable
    public static android.graphics.drawable.GradientDrawable oval(int color) {
        android.graphics.drawable.GradientDrawable g = new android.graphics.drawable.GradientDrawable();
        g.setShape(android.graphics.drawable.GradientDrawable.OVAL);
        g.setColor(color);
        return g;
    }
}
