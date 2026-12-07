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

    @Override protected void onBoundsChange(Rect b) {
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
    }

    private void paint(int i, float x0, float y0, float x1, float y1) {
        fill[i].setShader(new LinearGradient(x0, y0, x1, y1, waveA, waveB, Shader.TileMode.CLAMP));
        edge[i].setShader(new LinearGradient(x0, y0, x1, y1, (accent & 0x00FFFFFF) | 0xAA000000, accent & 0x00FFFFFF, Shader.TileMode.CLAMP));
    }

    @Override public void draw(Canvas c) {
        c.drawColor(base);
        for (int i = 0; i < 3; i++) {
            c.drawPath(wave[i], fill[i]);
            c.drawPath(wave[i], edge[i]);
        }
    }

    @Override public void setAlpha(int a) { }
    @Override public void setColorFilter(ColorFilter f) { }
    @Override public int getOpacity() { return PixelFormat.OPAQUE; }
}
