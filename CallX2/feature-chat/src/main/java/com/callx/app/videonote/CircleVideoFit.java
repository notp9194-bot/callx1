package com.callx.app.videonote;

import android.graphics.Matrix;
import android.view.TextureView;

import androidx.annotation.Nullable;
import androidx.media3.common.Player;
import androidx.media3.common.VideoSize;

/**
 * Centre-crop ("cover") for ExoPlayer video drawn on a plain TextureView inside the circular video-note frame.
 * <p>
 * ExoPlayer's setVideoTextureView() stretches the video to the TextureView's bounds with no aspect handling. The circle is
 * square, the recording is 4:3 / 3:4, so the preview/trim screen (and the full-screen note player) showed the video squeezed
 * ("sikuda hua"). The live camera preview (PreviewView FILL_CENTER) crops instead, so recording looked right and playback did
 * not. This applies the same cover scaling: the stretched content is scaled back to the video's true aspect about the
 * centre, and the circle's outline clip trims the overflow.
 */
final class CircleVideoFit {

    private CircleVideoFit() {}

    /** Own tiny interface: java.util.function.Supplier is API 24+ and minSdk here is 23. */
    interface PlayerSource { @Nullable Player get(); }

    /** Safe to call any time (before the size is known / before layout it is a no-op); call again on size/layout change. */
    static void cover(@Nullable TextureView tv, @Nullable Player p) {
        if (tv == null || p == null) return;
        final VideoSize vs = p.getVideoSize();
        final int w = tv.getWidth(), h = tv.getHeight();
        if (vs.width <= 0 || vs.height <= 0 || w <= 0 || h <= 0) return;

        float va = vs.width * (vs.pixelWidthHeightRatio > 0f ? vs.pixelWidthHeightRatio : 1f) / vs.height;
        if (vs.unappliedRotationDegrees == 90 || vs.unappliedRotationDegrees == 270) va = 1f / va;

        final float viewAspect = w / (float) h;
        float sx = 1f, sy = 1f;
        if (va > viewAspect) sx = va / viewAspect;      // wider than the frame: widen, crop left/right
        else sy = viewAspect / va;                      // taller than the frame: heighten, crop top/bottom

        final Matrix m = new Matrix();
        m.setScale(sx, sy, w / 2f, h / 2f);
        tv.setTransform(m);
    }

    /** Re-applies cover() whenever the TextureView gets laid out (first layout happens after the player may know the size). */
    static void keepCovered(final TextureView tv, final PlayerSource player) {
        tv.addOnLayoutChangeListener((v, l, t, r, b, ol, ot, or, ob) -> {
            if (r - l != or - ol || b - t != ob - ot) cover(tv, player.get());
        });
    }
}
