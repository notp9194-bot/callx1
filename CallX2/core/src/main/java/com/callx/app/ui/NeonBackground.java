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

    public NeonBackground(android.content.Context c) {
        d = c.getResources().getDisplayMetrics().density;
        base = c.getColor(com.callx.app.core.R.color.neon_bg);
        waveA = c.getColor(com.callx.app.core.R.color.neon_wave_a);
        waveB = c.getColor(com.callx.app.core.R.color.neon_wave_b);
        accent = c.getColor(com.callx.app.core.R.color.neon_accent);
        for (int i = 0; i < 3; i++) {
            fill[i] = new Paint(Paint.ANTI_ALIAS_FLAG);
            edge[i] = new Paint(Paint.ANTI_ALIAS_FLAG);
            edge[i].setStyle(Paint.Style.STROKE);
            edge[i].setStrokeWidth(d);
            wave[i] = new Path();
        }
    }

    private Bitmap cache;
    private final Paint blit = new Paint(Paint.FILTER_BITMAP_FLAG);

    private static final java.util.concurrent.ExecutorService RENDER =
            java.util.concurrent.Executors.newSingleThreadExecutor();
    private final android.os.Handler main = new android.os.Handler(android.os.Looper.getMainLooper());
    private int generation;

    /** Copies paths/paints on the UI thread, rasterises on RENDER, publishes back if the size is still current. */
    private void renderAsync(int w, int h) {
        final int gen = ++generation;
        final Path[] p = new Path[3];
        final Paint[] f = new Paint[3], e = new Paint[3];
        for (int i = 0; i < 3; i++) {
            p[i] = new Path(wave[i]);
            f[i] = new Paint(fill[i]);
            e[i] = new Paint(edge[i]);
        }
        RENDER.execute(() -> {
            final Bitmap bmp = Bitmap.createBitmap(Math.max(1, w / 2), Math.max(1, h / 2), Bitmap.Config.ARGB_8888);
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
                invalidateSelf();
            });
        });
    }

    @Override protected void onBoundsChange(Rect b) {
        cache = null;
        final float w = b.width(), h = b.height();
        if (w <= 0 || h <= 0) return;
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

    @Override public void draw(Canvas c) {
        final Rect b = getBounds();
        if (b.isEmpty()) return;
        if (cache == null) c.drawColor(base);   // first frame(s) only
        else c.drawBitmap(cache, null, b, blit);
    }

    @Override public void setAlpha(int a) { }
    @Override public void setColorFilter(ColorFilter f) { }
    @Override public int getOpacity() { return PixelFormat.OPAQUE; }
}
