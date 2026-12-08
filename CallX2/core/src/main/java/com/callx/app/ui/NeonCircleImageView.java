package com.callx.app.ui;

import android.content.Context;
import android.graphics.Outline;
import android.util.AttributeSet;
import android.view.View;
import android.view.ViewOutlineProvider;

import androidx.appcompat.widget.AppCompatImageView;

/**
 * v1205 — drop-in circular ImageView for the neon status / call rows.
 *
 * de.hdodenhof CircleImageView rebuilds a BitmapShader + Matrix (and, for non-Bitmap drawables, a whole new
 * Bitmap) on EVERY setImage*() call — i.e. on every bind and every Glide delivery. This view does the circle crop
 * with a shared, static outline (setClipToOutline) instead: zero allocation per image change, no shader, no
 * intermediate bitmap, and the clip is anti-aliased by RenderThread. Any Drawable (Bitmap / vector placeholder /
 * Glide transition drawable) is clipped the same way, so existing binders that take a plain ImageView work as-is.
 */
public class NeonCircleImageView extends AppCompatImageView {

    /** One provider for every instance — no per-view allocation. */
    private static final ViewOutlineProvider CIRCLE = new ViewOutlineProvider() {
        @Override public void getOutline(View v, Outline o) {
            final int w = v.getWidth(), h = v.getHeight();
            if (w <= 0 || h <= 0) { o.setEmpty(); return; }
            o.setRoundRect(0, 0, w, h, Math.min(w, h) / 2f);
        }
    };

    public NeonCircleImageView(Context c) { this(c, null); }

    public NeonCircleImageView(Context c, AttributeSet a) { this(c, a, 0); }

    public NeonCircleImageView(Context c, AttributeSet a, int defStyle) {
        super(c, a, defStyle);
        setScaleType(ScaleType.CENTER_CROP);   // same as CircleImageView
        setOutlineProvider(CIRCLE);
        setClipToOutline(true);
    }
}
