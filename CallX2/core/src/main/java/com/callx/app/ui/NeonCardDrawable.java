package com.callx.app.ui;

import android.graphics.*;
import android.graphics.drawable.Drawable;

/** Chat row card: dark glass pill, hairline border, green glow on the avatar side. No allocation in draw(). */
public final class NeonCardDrawable extends Drawable {
    private final Paint fill = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint glow = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint stroke = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint over = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final RectF r = new RectF();
    private final float d;
    private boolean strong;
    private int overlay;

    private final int top, bottom, line, glowC, glowStrong, strokeC, strokeStrong;

    public NeonCardDrawable(android.content.Context c) {
        d = c.getResources().getDisplayMetrics().density;
        top = c.getColor(com.callx.app.core.R.color.neon_card_top);
        bottom = c.getColor(com.callx.app.core.R.color.neon_card_bottom);
        line = c.getColor(com.callx.app.core.R.color.neon_line);
        glowC = c.getColor(com.callx.app.core.R.color.neon_glow);
        glowStrong = c.getColor(com.callx.app.core.R.color.neon_glow_strong);
        strokeC = c.getColor(com.callx.app.core.R.color.neon_stroke);
        strokeStrong = c.getColor(com.callx.app.core.R.color.neon_stroke_strong);
        stroke.setStyle(Paint.Style.STROKE);
        stroke.setStrokeWidth(d);
    }

    public void setState(boolean unread, int overlayColor) {
        if (unread == strong && overlayColor == overlay) return;
        strong = unread;
        overlay = overlayColor;
        shade();
        invalidateSelf();
    }

    @Override protected void onBoundsChange(Rect b) {
        r.set(b);
        r.inset(d / 2f, d / 2f);
        shade();
    }

    private void shade() {
        if (r.isEmpty()) return;
        fill.setShader(new LinearGradient(0, r.top, 0, r.bottom, top, bottom, Shader.TileMode.CLAMP));
        glow.setShader(new LinearGradient(r.left, 0, r.left + r.width() * 0.28f, 0,
                strong ? glowStrong : glowC, 0x0000E652, Shader.TileMode.CLAMP));
        stroke.setShader(new LinearGradient(r.left, 0, r.right, 0,
                new int[]{strong ? strokeStrong : strokeC, line, line},
                new float[]{0f, 0.3f, 1f}, Shader.TileMode.CLAMP));
    }

    @Override public void draw(Canvas c) {
        final float rad = Math.min(30f * d, r.height() / 2f);
        c.drawRoundRect(r, rad, rad, fill);
        c.drawRoundRect(r, rad, rad, glow);
        if (overlay != 0) { over.setColor(overlay); c.drawRoundRect(r, rad, rad, over); }
        c.drawRoundRect(r, rad, rad, stroke);
    }

    @Override public void setAlpha(int a) { }
    @Override public void setColorFilter(ColorFilter f) { }
    @Override public int getOpacity() { return PixelFormat.TRANSLUCENT; }
}
