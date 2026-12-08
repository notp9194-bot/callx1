package com.callx.app.ui;

import android.graphics.*;
import android.graphics.drawable.Drawable;

/** Black Chats-tab backdrop with soft green waves (top and bottom). Paths are rebuilt only on size change. */
public final class NeonBackground extends Drawable {
    private final Paint[] fill = new Paint[3];
    private final Paint[] edge = new Paint[3];
    private final Path[] wave = new Path[3];
    private final float d;

    private final int base, waveA, waveB, accent;
    private final android.content.Context appCtx;

    public NeonBackground(android.content.Context c) {
        appCtx = c.getApplicationContext() != null ? c.getApplicationContext() : c;
        d = c.getResources().getDisplayMetrics().density;
        base = c.getColor(com.callx.app.core.R.color.neon_bg);
        waveA = c.getColor(com.callx.app.core.R.color.neon_wave_a);
        waveB = c.getColor(com.callx.app.core.R.color.neon_wave_b);
        accent = c.getColor(com.callx.app.core.R.color.neon_accent);
        // v1203: Paints/Paths are built lazily (ensureGfx) - an Activity re-create that finds sBmp never needs them.
    }

    private void ensureGfx() {
        if (wave[0] != null) return;
        for (int i = 0; i < 3; i++) {
            fill[i] = new Paint(Paint.ANTI_ALIAS_FLAG);
            edge[i] = new Paint(Paint.ANTI_ALIAS_FLAG);
            edge[i].setStyle(Paint.Style.STROKE);
            edge[i].setStrokeWidth(d);
            wave[i] = new Path();
        }
    }

    private static final String PREF = NeonExec.PREFS;

    /** v1193: call from Application.onCreate (UI thread). Rasterises the last-seen window size off-thread,
     *  so the first MainActivity frame already finds sBmp and skips drawColor + path build + raster. */
    public static void prewarm(android.content.Context app) {
        try {
            if (sBmp != null) return;
            final android.content.Context ctx = app.getApplicationContext() != null ? app.getApplicationContext() : app;
            NeonExec.io().execute(() -> {   // v1202: prefs file load stays off the main thread
                try {
                    final android.content.SharedPreferences sp = ctx.getSharedPreferences(PREF, 0);
                    final int w = sp.getInt("bg_w", 0), h = sp.getInt("bg_h", 0);
                    if (w <= 0 || h <= 0) return;
                    NeonExec.main().post(() -> {
                        try {
                            if (sBmp == null) new NeonBackground(ctx).setBounds(0, 0, w, h);   // onBoundsChange -> renderAsync -> publishes sBmp
                        } catch (Throwable ignored) { }
                    });
                } catch (Throwable ignored) { }
            });
        } catch (Throwable ignored) { }
    }

    private Bitmap cache;
    private static final Paint blit = new Paint(Paint.FILTER_BITMAP_FLAG);   // v1203: read-only, shared by every instance

    private final android.os.Handler main = NeonExec.main();
    private int generation;

    /** Last raster, shared across Activity re-creates. UI thread only. */
    private static Bitmap sBmp;
    private static int sW, sH, sBase, sA, sB, sAccent;

    /** Copies paths/paints on the UI thread, rasterises on RENDER, publishes back if the size is still current. */
    private void renderAsync(int w, int h) {
        final int gen = ++generation;
        final Path[] p = new Path[3];
        final Paint[] f = new Paint[3], e = new Paint[3];
        for (int i = 0; i < 3; i++) {
            p[i] = new Path(wave[i]);
            f[i] = new Paint(fill[i]);
            e[i] = new Paint(edge[i]);
            f[i].setDither(true);
            e[i].setDither(true);
        }
        // v1195: dark (near-black) base is exactly representable in RGB_565 → half the memory and half the
        // per-frame sampling bandwidth of this full-screen layer; dithered gradients. Light base keeps ARGB_8888.
        final boolean lowMem = Color.red(base) < 16 && Color.green(base) < 16 && Color.blue(base) < 16;
        NeonExec.io().execute(() -> {
            final Bitmap bmp = Bitmap.createBitmap(Math.max(1, w / 2), Math.max(1, h / 2),
                    lowMem ? Bitmap.Config.RGB_565 : Bitmap.Config.ARGB_8888);
            final Canvas c = new Canvas(bmp);
            c.scale(bmp.getWidth() / (float) w, bmp.getHeight() / (float) h);
            c.drawColor(base);
            for (int i = 0; i < 3; i++) {
                c.drawPath(p[i], f[i]);
                c.drawPath(p[i], e[i]);
            }
            bmp.setHasAlpha(false);
            bmp.prepareToDraw();
            main.post(() -> {
                if (gen != generation) return;
                cache = bmp;
                final boolean sizeChanged = sW != w || sH != h;
                sBmp = bmp; sW = w; sH = h; sBase = base; sA = waveA; sB = waveB; sAccent = accent;
                if (sizeChanged) {   // persist only when the size actually changed
                    try { appCtx.getSharedPreferences(PREF, 0).edit().putInt("bg_w", w).putInt("bg_h", h).apply(); }
                    catch (Throwable ignored) { }
                }
                invalidateSelf();
            });
        });
    }

    @Override protected void onBoundsChange(Rect b) {
        cache = null;
        final float w = b.width(), h = b.height();
        if (w <= 0 || h <= 0) return;
        if (sBmp != null && sW == b.width() && sH == b.height()
                && sBase == base && sA == waveA && sB == waveB && sAccent == accent) {
            generation++;   // drop any older in-flight raster
            cache = sBmp;   // same size + palette: no paths, shaders or raster
            return;
        }
        ensureGfx();
        // top-centre sweep
        Path p = wave[0]; p.reset();
        p.moveTo(w * .30f, 0);
        p.cubicTo(w * .50f, h * .09f, w * .70f, h * .07f, w, 0);
        p.close();
        // right-side ribbon behind search / first rows
        p = wave[1]; p.reset();
        p.moveTo(w, h * .12f);
        p.cubicTo(w * .92f, h * .22f, w * .76f, h * .21f, w * .66f, h * .30f);
        p.cubicTo(w * .84f, h * .25f, w * .94f, h * .28f, w, h * .24f);
        p.close();
        // bottom-left swell under the list / nav
        p = wave[2]; p.reset();
        p.moveTo(0, h * .80f);
        p.cubicTo(w * .18f, h * .90f, w * .60f, h * .82f, w, h * .89f);
        p.lineTo(w, h);
        p.lineTo(0, h);
        p.close();
        paint(0, w * .6f, 0, w * .5f, h * .09f);
        paint(1, w, h * .14f, w * .65f, h * .30f);
        paint(2, 0, h * .81f, w * .6f, h);
        renderAsync(b.width(), b.height());
    }

    private void paint(int i, float x0, float y0, float x1, float y1) {
        fill[i].setShader(new LinearGradient(x0, y0, x1, y1, waveA, waveB, Shader.TileMode.CLAMP));
        edge[i].setShader(new LinearGradient(x0, y0, x1, y1, (accent & 0x00FFFFFF) | 0xAA000000, accent & 0x00FFFFFF, Shader.TileMode.CLAMP));
    }

    /** v1204: true while an opaque full-screen page (Reels, black) covers the whole window. The backdrop then costs one
     *  solid clear instead of a full-screen filtered bitmap sample every frame. Reels' own bars are black too. */
    private boolean covered;

    public void setCovered(boolean on) {
        if (covered == on) return;
        covered = on;
        invalidateSelf();
    }

    @Override public void draw(Canvas c) {
        if (covered) { c.drawColor(Color.BLACK); return; }
        final Rect b = getBounds();
        if (b.isEmpty()) return;
        if (cache == null) c.drawColor(base);   // first frame(s) only
        else c.drawBitmap(cache, null, b, blit);
    }

    @Override public void setAlpha(int a) { }
    @Override public void setColorFilter(ColorFilter f) { }
    @Override public int getOpacity() { return PixelFormat.OPAQUE; }
}
