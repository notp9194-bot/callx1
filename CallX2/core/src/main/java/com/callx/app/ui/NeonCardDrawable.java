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

    private final int top, bottom, line;

    public NeonCardDrawable(android.content.Context c) {
        d = c.getResources().getDisplayMetrics().density;
        top = c.getColor(com.callx.app.core.R.color.neon_card_top);
        bottom = c.getColor(com.callx.app.core.R.color.neon_card_bottom);
        line = c.getColor(com.callx.app.core.R.color.neon_line);
        stroke.setStyle(Paint.Style.STROKE);
        stroke.setStrokeWidth(d);
    }

    public void setState(boolean unread, int overlayColor) {
        if (unread == strong && overlayColor == overlay) return;
        if (unread != strong) current = null;
        strong = unread;
        overlay = overlayColor;
        invalidateSelf();
    }

    private Bitmap current;

    @Override protected void onBoundsChange(Rect b) {
        current = null;
        r.set(0, 0, b.width(), b.height());
        r.inset(d / 2f, d / 2f);
    }

    /** UI thread only. All rows share these; a handful of entries (normal/unread, rotation, day/night). */
    private static final java.util.HashMap<String, Bitmap> CACHE = new java.util.HashMap<>();

    private Bitmap card(int w, int h) {
        final String key = w + "x" + h + (strong ? "u" : "n") + top + ":" + line;
        Bitmap bmp = CACHE.get(key);
        if (bmp != null) return bmp;
        if (CACHE.size() >= 4) CACHE.clear();   // not recycled: a display list may still hold one
        bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888);
        final Canvas c = new Canvas(bmp);
        final float rad = Math.min(30f * d, r.height() / 2f);
        fill.setShader(new LinearGradient(0, r.top, 0, r.bottom, top, bottom, Shader.TileMode.CLAMP));
        glow.setShader(new LinearGradient(r.left, 0, r.left + r.width() * 0.28f, 0,
                strong ? 0xB000E652 : 0x4000E652, 0x0000E652, Shader.TileMode.CLAMP));
        stroke.setShader(new LinearGradient(r.left, 0, r.right, 0,
                new int[]{strong ? 0xCC1BF25E : 0x661BF25E, line, line},
                new float[]{0f, 0.3f, 1f}, Shader.TileMode.CLAMP));
        c.drawRoundRect(r, rad, rad, fill);
        c.drawRoundRect(r, rad, rad, glow);
        c.drawRoundRect(r, rad, rad, stroke);
        CACHE.put(key, bmp);
        return bmp;
    }

    @Override public void draw(Canvas c) {
        final Rect b = getBounds();
        if (b.isEmpty()) return;
        if (current == null) current = card(b.width(), b.height());
        c.drawBitmap(current, b.left, b.top, null);
        if (overlay != 0) {   // selection / special tint only
            over.setColor(overlay);
            final float rad = Math.min(30f * d, r.height() / 2f);
            c.save();
            c.translate(b.left, b.top);
            c.drawRoundRect(r, rad, rad, over);
            c.restore();
        }
    }

    @Override public void setAlpha(int a) { }
    @Override public void setColorFilter(ColorFilter f) { }
    @Override public int getOpacity() { return PixelFormat.TRANSLUCENT; }
}
