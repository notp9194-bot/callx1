package com.callx.app.chat.ui;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RectF;
import android.graphics.drawable.BitmapDrawable;
import android.graphics.drawable.Drawable;
import android.util.AttributeSet;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import android.widget.ImageView;

/**
 * v1064 — header avatar without CircleImageView's per-image BitmapShader / matrix / 3 Paints.
 *
 * The chat avatar pipeline (ChatAvatarBinder: circleCrop=true, L2 cache of circle-cropped bitmaps) already delivers a
 * ROUND bitmap, so the common case is a plain drawBitmap into the padded rect (hardware-accelerated blit, no shader,
 * no allocation). Anything else (vector placeholder ic_person / ic_group, a non-bitmap Drawable) is clipped to the
 * padded circle and drawn by ImageView, so the look is the same as CircleImageView. Background (story ring) is drawn
 * by View.draw() before onDraw and is not clipped, same as before.
 */
public final class ChatHeaderAvatarView extends ImageView {

    private final Paint bitmapPaint = new Paint(Paint.ANTI_ALIAS_FLAG | Paint.FILTER_BITMAP_FLAG);
    private final RectF dst = new RectF();
    private final Path clip = new Path();

    public ChatHeaderAvatarView(@NonNull Context c) { this(c, null); }

    public ChatHeaderAvatarView(@NonNull Context c, @Nullable AttributeSet a) {
        super(c, a);
    }

    @Override
    public boolean hasOverlappingRendering() { return false; }

    /** Fixed-size view (EXACTLY 42dp from ChatHeaderBar): skip ImageView's drawable-driven measure maths. */
    @Override
    protected void onMeasure(int wSpec, int hSpec) {
        setMeasuredDimension(MeasureSpec.getSize(wSpec), MeasureSpec.getSize(hSpec));
    }

    /**
     * v1065 (advanced): ImageView.setImageDrawable()/setImageBitmap() call requestLayout() whenever the new drawable's
     * intrinsic size differs from the old one - which is ALWAYS the case for placeholder (vector, dp) -> real avatar
     * (bitmap, px). requestLayout() bubbles to the ViewRootImpl = a full-window measure+layout pass of the whole chat
     * screen just because the header avatar finished loading. This view's size never depends on its drawable, so once
     * it has been laid out the request is dropped (the image still repaints via invalidate()).
     */
    @Override
    public void requestLayout() {
        if (isLaidOut() && getWidth() > 0 && getHeight() > 0) return;
        super.requestLayout();
    }

    @Override
    protected void onDraw(@NonNull Canvas canvas) {
        final Drawable d = getDrawable();
        if (d == null) return;
        final float l = getPaddingLeft(), t = getPaddingTop();
        final float r = getWidth() - getPaddingRight(), b = getHeight() - getPaddingBottom();
        if (r <= l || b <= t) return;

        if (d instanceof BitmapDrawable) {
            final Bitmap bm = ((BitmapDrawable) d).getBitmap();
            if (bm != null && !bm.isRecycled()) {
                dst.set(l, t, r, b);
                canvas.drawBitmap(bm, null, dst, bitmapPaint);
                return;
            }
        }
        final int save = canvas.save();
        clip.rewind();
        clip.addCircle((l + r) / 2f, (t + b) / 2f, Math.min(r - l, b - t) / 2f, Path.Direction.CW);
        canvas.clipPath(clip);
        super.onDraw(canvas);
        canvas.restoreToCount(save);
    }
}
