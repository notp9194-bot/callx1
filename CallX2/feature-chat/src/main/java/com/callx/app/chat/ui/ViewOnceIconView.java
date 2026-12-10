package com.callx.app.chat.ui;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.ColorFilter;
import android.graphics.Paint;
import android.graphics.PorterDuff;
import android.graphics.PorterDuffColorFilter;
import android.util.AttributeSet;
import android.view.View;
import android.view.accessibility.AccessibilityNodeInfo;

import androidx.annotation.Nullable;

/**
 * v1371 ULTRA-OPT: flat leaf view for the input-bar "View Once" toggle.
 *
 * Replaces the old {@code ImageButton} (ImageView: drawable plumbing, scale-type matrix, padding
 * handling, borderless-ripple RippleDrawable inflated after first frame on EVERY chat open).
 * This view only draws one cached bitmap centred in its bounds and dims it to 50% while pressed
 * (no RippleDrawable, no TypedValue/theme attr resolve, no background drawable at all).
 *
 * API is intentionally ImageView-compatible for the calls ChatActivity makes:
 * {@link #setImageBitmap}, {@link #setColorFilter(int)}, {@link #clearColorFilter()}.
 */
public final class ViewOnceIconView extends View {

    /** One shared filter per colour (idle / active, input bar + attach sheet) — no per-toggle allocation. */
    private static final android.util.SparseArray<PorterDuffColorFilter> FILTERS = new android.util.SparseArray<>(4);

    private final Paint paint = new Paint(Paint.FILTER_BITMAP_FLAG);
    private Bitmap bitmap;

    public ViewOnceIconView(Context context) {
        this(context, null);
    }

    public ViewOnceIconView(Context context, @Nullable AttributeSet attrs) {
        super(context, attrs);
        setClickable(true);
    }

    public void setImageBitmap(@Nullable Bitmap bmp) {
        if (bmp == bitmap) return;
        bitmap = bmp;
        invalidate();
    }

    public void setColorFilter(int color) {
        PorterDuffColorFilter f;
        synchronized (FILTERS) {
            f = FILTERS.get(color);
            if (f == null) {
                f = new PorterDuffColorFilter(color, PorterDuff.Mode.SRC_IN);
                FILTERS.put(color, f);
            }
        }
        if (paint.getColorFilter() == f) return;
        paint.setColorFilter(f);
        invalidate();
    }

    public void clearColorFilter() {
        if (paint.getColorFilter() == null) return;
        paint.setColorFilter((ColorFilter) null);
        invalidate();
    }

    @Override
    public void setPressed(boolean pressed) {
        final boolean was = isPressed();
        super.setPressed(pressed);
        if (was != pressed) invalidate();
    }

    @Override
    protected void onDraw(Canvas canvas) {
        final Bitmap b = bitmap;
        if (b == null || b.isRecycled()) return;
        paint.setAlpha(isPressed() ? 128 : 255);
        final float left = (getWidth() - b.getWidth()) * 0.5f;
        final float top = (getHeight() - b.getHeight()) * 0.5f;
        canvas.drawBitmap(b, left, top, paint);
    }

    @Override
    public void onInitializeAccessibilityNodeInfo(AccessibilityNodeInfo info) {
        super.onInitializeAccessibilityNodeInfo(info);
        info.setClassName("android.widget.Button");
    }
}
