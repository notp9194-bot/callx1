package com.callx.app.utils;

import android.content.res.Resources;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.ColorFilter;
import android.graphics.Paint;
import android.graphics.PixelFormat;
import android.graphics.RectF;
import android.graphics.drawable.BitmapDrawable;
import android.graphics.drawable.Drawable;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

/**
 * Frame-1 content for the chat media viewer: the chat bubble's already-decoded bitmap.
 * ──────────────────────────────────────────────────────────────────────
 * The bubble bitmap is decoded {@code override(slotW, slotH).centerCrop()}, i.e. it is ONLY the centre crop
 * of the photo (bubble aspect), not the whole photo. Dropped as-is into the viewer's fit-centre PhotoView it was
 * treated as the full photo: (a) the open animation looked right but the real photo then "popped" to its true
 * aspect when it landed, and (b) anything that read the drawable's aspect (dock geometry) got the bubble's ratio.
 *
 * This drawable reports the photo's TRUE aspect as its intrinsic size and paints the bubble crop exactly where
 * it belongs inside that frame (centred, same scale). The viewer therefore fits it like the real photo, the dock
 * geometry is correct from frame 1, and the real photo replaces it without any jump.
 */
public final class BubbleCropDrawable extends Drawable {

    private final Bitmap bmp;
    private final int iw, ih;                 // intrinsic size = true-aspect frame
    private final float cropL, cropT, cropR, cropB;   // where the crop sits inside the intrinsic frame
    private final Paint paint = new Paint(Paint.FILTER_BITMAP_FLAG);
    private final RectF dst = new RectF();

    private BubbleCropDrawable(Bitmap b, int iw, int ih, float l, float t, float r, float bt) {
        this.bmp = b;
        this.iw = iw; this.ih = ih;
        this.cropL = l; this.cropT = t; this.cropR = r; this.cropB = bt;
    }

    /**
     * @param trueAspect the photo's real width/height (0 or negative = unknown)
     * @return a plain BitmapDrawable when the aspect is unknown or already ≈ the bubble's; else a crop-aware drawable
     */
    @Nullable
    public static Drawable create(@NonNull Resources res, @Nullable Bitmap b, float trueAspect) {
        if (b == null) return null;
        final float bw = b.getWidth(), bh = b.getHeight();
        if (bw <= 0f || bh <= 0f) return null;
        final float rb = bw / bh;
        if (trueAspect <= 0f || Float.isNaN(trueAspect) || Math.abs(trueAspect - rb) / rb < 0.02f) {
            return new BitmapDrawable(res, b);
        }
        final float fw, fh;
        if (trueAspect > rb) { fh = bh; fw = bh * trueAspect; }   // wider photo: bubble crop spans full height
        else { fw = bw; fh = bw / trueAspect; }                     // taller photo: bubble crop spans full width
        final float l = (fw - bw) / 2f, t = (fh - bh) / 2f;
        return new BubbleCropDrawable(b, Math.max(1, Math.round(fw)), Math.max(1, Math.round(fh)),
                l, t, l + bw, t + bh);
    }

    @Override public void draw(@NonNull Canvas canvas) {
        final android.graphics.Rect bd = getBounds();
        if (bd.isEmpty()) return;
        final float sx = bd.width() / (float) iw, sy = bd.height() / (float) ih;
        dst.set(bd.left + cropL * sx, bd.top + cropT * sy, bd.left + cropR * sx, bd.top + cropB * sy);
        canvas.drawBitmap(bmp, null, dst, paint);
    }

    @Override public int getIntrinsicWidth() { return iw; }
    @Override public int getIntrinsicHeight() { return ih; }
    @Override public void setAlpha(int alpha) { paint.setAlpha(alpha); invalidateSelf(); }
    @Override public void setColorFilter(@Nullable ColorFilter cf) { paint.setColorFilter(cf); invalidateSelf(); }
    @Override public int getOpacity() { return PixelFormat.TRANSLUCENT; }
}
