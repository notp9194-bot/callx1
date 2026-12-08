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
    /** v1208: exact (res,size) -> (tint -> bitmap); no String concat per lookup, no hash collisions. */
    private static final HashMap<Long, HashMap<Integer, Bitmap>> CACHE = new HashMap<>();

    private NeonIconCache() { }

    /** Square, tinted bitmap of {@code sizePx}; null when the resource can't be loaded. Never recycle/mutate it. */
    @Nullable
    public static Bitmap get(Context ctx, int res, int sizePx, int tint) {
        if (sizePx <= 0) return null;
        final long key = (((long) res) << 32) | (sizePx & 0xFFFFFFFFL);
        synchronized (CACHE) {
            HashMap<Integer, Bitmap> byTint = CACHE.get(key);
            if (byTint == null) { byTint = new HashMap<>(4); CACHE.put(key, byTint); }
            Bitmap b = byTint.get(tint);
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
            byTint.put(tint, b);
            return b;
        }
    }
}
