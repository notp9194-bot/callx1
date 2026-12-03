package com.callx.app.activities;

import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.ColorFilter;
import android.graphics.Paint;
import android.graphics.PixelFormat;
import android.graphics.Rect;
import android.graphics.drawable.Drawable;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.media3.ui.PlayerView;

import com.bumptech.glide.Glide;
import com.bumptech.glide.request.target.CustomTarget;
import com.bumptech.glide.request.transition.Transition;

/**
 * PERF (perceived speed): the chat bubble's thumbnail stays visible inside the
 * player until the first video frame is rendered, instead of a black shutter.
 *
 * Mechanism: the PlayerView's own shutter is made transparent and the thumbnail is
 * drawn as the PlayerView BACKGROUND (fit-center on black). Because it is the view's
 * own background it scales/moves with the open/close animation for free (single mode
 * animates binding.player itself; gallery mode animates the whole pager). The
 * thumbnail comes from Glide's caches only (onlyRetrieveFromCache) — no network.
 * {@link #onFirstFrame} restores a plain black background and drops the bitmap.
 */
final class VideoShutter {

    private VideoShutter() {}

    /** Call before the player is attached. No-op image-wise if thumbUrl is empty/uncached. */
    static void show(@NonNull PlayerView pv, @Nullable String thumbUrl) { show(pv, thumbUrl, null); }

    /** @param immediate the bubble's own decoded bitmap (zero decode, frame 1); skips the Glide lookup when present. */
    static void show(@NonNull PlayerView pv, @Nullable String thumbUrl, @Nullable Bitmap immediate) {
        show(pv, thumbUrl, immediate, 0f);
    }

    /**
     * @param trueAspect the video's real width/height (0 = unknown). The bubble bitmap is only a centre-crop of the
     *                   frame (override(w,h).centerCrop()), so with a known aspect it is painted where it belongs in
     *                   the true-aspect frame; the real first frame then replaces it with no size/position pop.
     */
    static void show(@NonNull PlayerView pv, @Nullable String thumbUrl, @Nullable Bitmap immediate, float trueAspect) {
        pv.setShutterBackgroundColor(Color.TRANSPARENT);
        pv.setBackgroundColor(Color.BLACK);
        pv.setTag(null);
        if (immediate != null && !immediate.isRecycled()) {
            pv.setTag("immediate");
            pv.setBackground(new FitCenterBitmapDrawable(immediate, trueAspect));
            return;
        }
        if (thumbUrl == null || thumbUrl.isEmpty()) return;
        pv.setTag(thumbUrl);
        try {
            Glide.with(pv.getContext())
                    .asBitmap()
                    .load(thumbUrl)
                    .onlyRetrieveFromCache(true)
                    .into(new CustomTarget<Bitmap>(512, 512) {
                        @Override public void onResourceReady(@NonNull Bitmap bmp, @Nullable Transition<? super Bitmap> t) {
                            // Stale guard: the holder may have been recycled / first frame may already be out.
                            if (!thumbUrl.equals(pv.getTag())) return;
                            pv.setBackground(new FitCenterBitmapDrawable(bmp));
                        }
                        @Override public void onLoadCleared(@Nullable Drawable placeholder) {}
                    });
        } catch (Throwable ignored) {
            // Context torn down — the black background is a fine fallback.
        }
    }

    /** First real frame is on screen (or playback started): drop the thumbnail. */
    static void onFirstFrame(@NonNull PlayerView pv) {
        if (pv.getTag() == null) return;
        pv.setTag(null);
        pv.setBackgroundColor(Color.BLACK);
    }

    /** Black, then the bitmap fit-centered — same letterboxing the video itself gets. */
    private static final class FitCenterBitmapDrawable extends Drawable {
        private final Bitmap bmp;
        private final Paint paint = new Paint(Paint.FILTER_BITMAP_FLAG);
        private final Rect dst = new Rect();

        private final float trueAspect;

        FitCenterBitmapDrawable(Bitmap bmp) { this(bmp, 0f); }

        FitCenterBitmapDrawable(Bitmap bmp, float trueAspect) { this.bmp = bmp; this.trueAspect = trueAspect; }

        @Override public void draw(@NonNull Canvas c) {
            Rect b = getBounds();
            if (b.isEmpty() || bmp.getWidth() <= 0 || bmp.getHeight() <= 0) return;
            c.drawColor(Color.BLACK);
            final float bw = bmp.getWidth(), bh = bmp.getHeight(), rb = bw / bh;
            float fw = bw, fh = bh;                       // full-frame size in bitmap pixels
            if (trueAspect > 0f && Math.abs(trueAspect - rb) / rb >= 0.02f) {
                if (trueAspect > rb) { fh = bh; fw = bh * trueAspect; }
                else { fw = bw; fh = bw / trueAspect; }
            }
            final float s = Math.min(b.width() / fw, b.height() / fh);
            final float frameL = b.left + (b.width() - fw * s) / 2f;
            final float frameT = b.top + (b.height() - fh * s) / 2f;
            final float cl = frameL + (fw - bw) / 2f * s, ct = frameT + (fh - bh) / 2f * s;
            dst.set(Math.round(cl), Math.round(ct), Math.round(cl + bw * s), Math.round(ct + bh * s));
            c.drawBitmap(bmp, null, dst, paint);
        }

        @Override public void setAlpha(int alpha) { paint.setAlpha(alpha); }
        @Override public void setColorFilter(@Nullable ColorFilter cf) { paint.setColorFilter(cf); }
        @Override public int getOpacity() { return PixelFormat.OPAQUE; }
    }
}
