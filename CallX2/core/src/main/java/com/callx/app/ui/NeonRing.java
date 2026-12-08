package com.callx.app.ui;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.ColorFilter;
import android.graphics.Paint;
import android.graphics.PixelFormat;
import android.graphics.RectF;
import android.graphics.drawable.Drawable;
import android.view.View;
import android.widget.ImageView;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

/**
 * v1206 — code replacement for {@code circle_status_unseen.xml} / {@code circle_status_seen.xml}
 * (1.5dp oval stroke, transparent fill). Same pixels as the XML GradientDrawable, but no XML parse /
 * GradientDrawable inflate per status/call row: one tiny drawable with a single pre-colored Paint.
 * Colors are the same tokens the XMLs used (brand_accent = unseen, text_muted = seen) and are
 * resolved against the row's context, so light/dark behave exactly as before.
 */
public final class NeonRing {
    private NeonRing() { }

    private static final float STROKE_DP = 1.5f;

    private static final class State extends Drawable.ConstantState {
        final int color;
        final float strokePx;
        State(int color, float strokePx) { this.color = color; this.strokePx = strokePx; }
        @NonNull @Override public Drawable newDrawable() { return new RingDrawable(this); }
        @Override public int getChangingConfigurations() { return 0; }
    }

    private static final class RingDrawable extends Drawable {
        private final State state;
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final RectF rect = new RectF();

        RingDrawable(State s) {
            state = s;
            paint.setStyle(Paint.Style.STROKE);
            paint.setStrokeWidth(s.strokePx);
            paint.setColor(s.color);
        }

        @Override protected void onBoundsChange(@NonNull android.graphics.Rect b) {
            final float h = state.strokePx / 2f;   // GradientDrawable draws the stroke inside the bounds
            rect.set(b.left + h, b.top + h, b.right - h, b.bottom - h);
        }

        @Override public void draw(@NonNull Canvas c) {
            if (rect.width() > 0f) c.drawOval(rect, paint);
        }

        @Override public void setAlpha(int alpha) { paint.setAlpha(alpha); invalidateSelf(); }
        @Override public void setColorFilter(@Nullable ColorFilter cf) { paint.setColorFilter(cf); invalidateSelf(); }
        @Override public int getOpacity() { return PixelFormat.TRANSLUCENT; }
        @Nullable @Override public ConstantState getConstantState() { return state; }
        int color() { return state.color; }
    }

    private static int colorOf(Context ctx, boolean unseen) {
        return ctx.getColor(unseen ? com.callx.app.core.R.color.brand_accent
                                   : com.callx.app.core.R.color.text_muted);
    }

    private static Drawable make(Context ctx, boolean unseen) {
        return new RingDrawable(new State(colorOf(ctx, unseen),
                STROKE_DP * ctx.getResources().getDisplayMetrics().density));
    }

    /** Ring as the ImageView image. No-op when the same ring (same color) is already set. */
    public static void set(@NonNull ImageView iv, boolean unseen) {
        final Context c = iv.getContext();
        final Drawable cur = iv.getDrawable();
        if (cur instanceof RingDrawable && ((RingDrawable) cur).color() == colorOf(c, unseen)) return;
        iv.setImageDrawable(make(c, unseen));
    }

    /** Ring as a view background (call-row avatar host). */
    public static void setBackground(@NonNull View v, boolean unseen) {
        final Context c = v.getContext();
        final Drawable cur = v.getBackground();
        if (cur instanceof RingDrawable && ((RingDrawable) cur).color() == colorOf(c, unseen)) return;
        v.setBackground(make(c, unseen));
    }
}
