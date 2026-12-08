package com.callx.app.ui;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.drawable.Drawable;

import androidx.annotation.Nullable;
import androidx.core.content.ContextCompat;
import androidx.core.graphics.drawable.DrawableCompat;

import java.util.HashMap;

/**
 * v1205 — process-wide pre-tinted icon bitmaps for rows that used to rely on {@code android:tint} on an
 * ImageView/ImageButton (every row then mutate()d its own VectorDrawable and kept its own raster cache).
 * Each (res, size, tint) is rasterized ONCE; every row just shows the shared immutable bitmap.
 */
public final class NeonIconCache {
    private static final HashMap<String, Bitmap> CACHE = new HashMap<>();

    private NeonIconCache() { }

    /** Square, tinted bitmap of {@code sizePx}; null when the resource can't be loaded. Never recycle/mutate it. */
    @Nullable
    public static Bitmap get(Context ctx, int res, int sizePx, int tint) {
        if (sizePx <= 0) return null;
        final String key = res + ":" + sizePx + ":" + tint;
        synchronized (CACHE) {
            Bitmap b = CACHE.get(key);
            if (b != null) return b;
            Drawable d = ContextCompat.getDrawable(ctx, res);
            if (d == null) return null;
            d = d.mutate();
            if (tint != 0) {
                d = DrawableCompat.wrap(d);
                DrawableCompat.setTint(d, tint);
            }
            b = Bitmap.createBitmap(sizePx, sizePx, Bitmap.Config.ARGB_8888);
            d.setBounds(0, 0, sizePx, sizePx);
            d.draw(new Canvas(b));
            CACHE.put(key, b);
            return b;
        }
    }
}
