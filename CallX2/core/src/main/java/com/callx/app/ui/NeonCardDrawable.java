package com.callx.app.ui;

import android.content.Context;
import android.content.SharedPreferences;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.ColorFilter;
import android.graphics.LinearGradient;
import android.graphics.Paint;
import android.graphics.PixelFormat;
import android.graphics.Rect;
import android.graphics.RectF;
import android.graphics.Shader;
import android.graphics.drawable.Drawable;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;

/**
 * Chat row card: dark glass pill, hairline border, green glow on the avatar side. No allocation in draw().
 *
 * v1195: bitmaps are baked by a static, thread-safe {@link #bake}; sizes seen on earlier runs are re-baked
 *        off the UI thread at startup ({@link #prewarm}) and uploaded (prepareToDraw) before first draw, so the
 *        first chat list never bakes gradients on the UI thread. Cache is a small LRU (no clear-all thrash on
 *        rotation / multi-size), palette is static-cached.
 */
public final class NeonCardDrawable extends Drawable {

    // ───────────────────────── palette (static, per uiMode + density) ─────────────────────────
    private static final class Pal {
        final float d;
        final int top, bottom, line, sig;
        Pal(Context c) {
            d = c.getResources().getDisplayMetrics().density;
            top = c.getColor(com.callx.app.core.R.color.neon_card_top);
            bottom = c.getColor(com.callx.app.core.R.color.neon_card_bottom);
            line = c.getColor(com.callx.app.core.R.color.neon_line);
            int h = Float.floatToIntBits(d);
            h = h * 31 + top;
            h = h * 31 + bottom;
            h = h * 31 + line;
            sig = h;
        }
    }

    private static Pal sPal;
    private static int sPalKey;

    private static Pal pal(Context c) {
        final android.content.res.Resources res = c.getResources();
        final int key = res.getConfiguration().uiMode * 31 + Float.floatToIntBits(res.getDisplayMetrics().density);
        Pal p = sPal;
        if (p != null && sPalKey == key) return p;
        p = new Pal(c);
        sPal = p;
        sPalKey = key;
        return p;
    }

    // ───────────────────────── shared LRU bitmap cache (UI thread only) ─────────────────────────
    private static final int CACHE_MAX = 10;
    private static final LinkedHashMap<Long, Bitmap> CACHE = new LinkedHashMap<Long, Bitmap>(16, 0.75f, true) {
        @Override protected boolean removeEldestEntry(Map.Entry<Long, Bitmap> e) {
            return size() > CACHE_MAX;   // not recycled: a display list may still hold one
        }
    };
    private static int sSig;

    private static long key(int w, int h, boolean strong) {
        return ((long) w << 32) | ((long) h << 1) | (strong ? 1L : 0L);
    }

    // ───────────────────────── off-thread pre-bake ─────────────────────────
    private static final String PREF = "neon_card_sizes", PREF_KEY = "k";
    private static final int MAX_SIZES = 4;
    private static final Set<String> SEEN = new HashSet<>();   // UI thread only
    private static java.util.concurrent.ExecutorService sIo;
    private static android.os.Handler sMain;

    private static synchronized java.util.concurrent.ExecutorService io() {
        if (sIo == null) {
            sIo = java.util.concurrent.Executors.newSingleThreadExecutor(r -> {
                final Thread t = new Thread(r, "neon-card-bake");
                t.setDaemon(true);
                t.setPriority(Thread.NORM_PRIORITY - 1);
                return t;
            });
        }
        return sIo;
    }

    private static android.os.Handler main() {
        if (sMain == null) sMain = new android.os.Handler(android.os.Looper.getMainLooper());
        return sMain;
    }

    /** Call once from Application.onCreate (UI thread). */
    public static void prewarm(Context app) {
        try {
            final Context ctx = app.getApplicationContext() != null ? app.getApplicationContext() : app;
            final Pal p = pal(ctx);
            io().execute(() -> {
                try {
                    final Set<String> saved = ctx.getSharedPreferences(PREF, 0).getStringSet(PREF_KEY, null);
                    if (saved == null) return;
                    for (String e : new ArrayList<>(saved)) {
                        final String[] f = e.split(":");
                        if (f.length != 2) continue;
                        final int w = Integer.parseInt(f[0]), h = Integer.parseInt(f[1]);
                        if (w <= 0 || h <= 0) continue;
                        for (int s = 0; s < 2; s++) {
                            final boolean strong = s == 1;
                            final Bitmap bmp = bake(w, h, strong, p);
                            main().post(() -> {
                                if (sSig != 0 && sSig != p.sig) return;   // a real (different) palette already won
                                sSig = p.sig;
                                final long k = key(w, h, strong);
                                if (!CACHE.containsKey(k)) CACHE.put(k, bmp);
                            });
                        }
                    }
                } catch (Throwable ignored) { }
            });
        } catch (Throwable ignored) { }
    }

    private static void remember(Context app, int w, int h) {
        final String e = w + ":" + h;
        if (!SEEN.add(e)) return;
        io().execute(() -> {
            try {
                final SharedPreferences sp = app.getSharedPreferences(PREF, 0);
                final Set<String> cur = new HashSet<>(sp.getStringSet(PREF_KEY, new HashSet<String>()));
                if (cur.contains(e)) return;
                if (cur.size() >= MAX_SIZES) cur.clear();
                cur.add(e);
                sp.edit().putStringSet(PREF_KEY, cur).apply();
            } catch (Throwable ignored) { }
        });
    }

    /** Thread-safe: owns its Paints/RectF, touches no shared state. */
    private static Bitmap bake(int w, int h, boolean strong, Pal p) {
        final float d = p.d;
        final Paint fill = new Paint(Paint.ANTI_ALIAS_FLAG);
        final Paint glow = new Paint(Paint.ANTI_ALIAS_FLAG);
        final Paint stroke = new Paint(Paint.ANTI_ALIAS_FLAG);
        stroke.setStyle(Paint.Style.STROKE);
        stroke.setStrokeWidth(d);
        final RectF r = new RectF(0, 0, w, h);
        r.inset(d / 2f, d / 2f);
        final float rad = Math.min(30f * d, r.height() / 2f);
        fill.setShader(new LinearGradient(0, r.top, 0, r.bottom, p.top, p.bottom, Shader.TileMode.CLAMP));
        glow.setShader(new LinearGradient(r.left, 0, r.left + r.width() * 0.28f, 0,
                strong ? 0xB000E652 : 0x4000E652, 0x0000E652, Shader.TileMode.CLAMP));
        stroke.setShader(new LinearGradient(r.left, 0, r.right, 0,
                new int[]{strong ? 0xCC1BF25E : 0x661BF25E, p.line, p.line},
                new float[]{0f, 0.3f, 1f}, Shader.TileMode.CLAMP));
        final Bitmap bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888);
        bmp.setDensity(Bitmap.DENSITY_NONE);
        final Canvas c = new Canvas(bmp);
        c.drawRoundRect(r, rad, rad, fill);
        c.drawRoundRect(r, rad, rad, glow);
        c.drawRoundRect(r, rad, rad, stroke);
        bmp.prepareToDraw();   // upload now (off the draw path when called from the bake thread)
        return bmp;
    }

    // ───────────────────────── the drawable ─────────────────────────
    private final Pal pal;
    private final Context app;
    private final Paint over = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final RectF r = new RectF();
    private float rad;
    private boolean strong;
    private int overlay;
    private Bitmap current;

    public NeonCardDrawable(Context c) {
        pal = pal(c);
        app = c.getApplicationContext() != null ? c.getApplicationContext() : c;
    }

    public void setState(boolean unread, int overlayColor) {
        if (unread == strong && overlayColor == overlay) return;
        if (unread != strong) current = null;
        strong = unread;
        overlay = overlayColor;
        invalidateSelf();
    }

    @Override protected void onBoundsChange(Rect b) {
        current = null;
        r.set(0, 0, b.width(), b.height());
        r.inset(pal.d / 2f, pal.d / 2f);
        rad = Math.min(30f * pal.d, r.height() / 2f);
    }

    private Bitmap card(int w, int h) {
        if (pal.sig != sSig) {   // day/night / density switch
            CACHE.clear();
            sSig = pal.sig;
        }
        final long k = key(w, h, strong);
        Bitmap bmp = CACHE.get(k);
        if (bmp != null) return bmp;
        bmp = bake(w, h, strong, pal);
        CACHE.put(k, bmp);
        remember(app, w, h);
        return bmp;
    }

    @Override public void draw(Canvas c) {
        final Rect b = getBounds();
        if (b.isEmpty()) return;
        if (current == null) current = card(b.width(), b.height());
        c.drawBitmap(current, b.left, b.top, null);
        if (overlay != 0) {   // selection / special tint only
            over.setColor(overlay);
            if (b.left == 0 && b.top == 0) {
                c.drawRoundRect(r, rad, rad, over);
            } else {
                c.save();
                c.translate(b.left, b.top);
                c.drawRoundRect(r, rad, rad, over);
                c.restore();
            }
        }
    }

    @Override public void setAlpha(int a) { }
    @Override public void setColorFilter(ColorFilter f) { }
    @Override public int getOpacity() { return PixelFormat.TRANSLUCENT; }
}
