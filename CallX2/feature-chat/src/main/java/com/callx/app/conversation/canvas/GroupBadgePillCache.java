package com.callx.app.conversation.canvas;

import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.RectF;
import android.text.TextPaint;

import androidx.annotation.Nullable;

import java.util.HashMap;

/**
 * v1131: process-wide pre-baked Admin/Creator pills.
 *
 * The pill (tinted rounded rect + role text) only depends on (name colour, role) at a fixed text size /
 * pill height, and the colour palette is tiny. So each combination is rasterised once into a small
 * bitmap and every view just blits it: one drawBitmap instead of an AA drawRoundRect + a glyph run.
 *
 * Main thread only. Bitmaps are never recycled on eviction (a RenderNode may still reference one);
 * the GC reclaims them once the last node re-records.
 */
final class GroupBadgePillCache {

    private static final int MAX = 32;
    private static final HashMap<Long, Bitmap> CACHE = new HashMap<>(16);
    private static float sTextSize = -1f, sPillH = -1f;

    private GroupBadgePillCache() {}

    /** Whole pixels the bitmap needs for a pill of this size. */
    static int bmpW(float pillW) { return (int) Math.ceil(pillW); }
    static int bmpH(float pillH) { return (int) Math.ceil(pillH); }

    /**
     * @param nameColor solid name colour (pill text); fill = same colour at {@code bgAlpha}
     * @return the pill bitmap, or null if it could not be built (caller draws inline)
     */
    @Nullable
    static Bitmap get(TextPaint textPaintTemplate, byte role, String label, int nameColor, int bgAlpha,
                      float pillW, float pillH, float textBaselineInPill, float padH) {
        final float ts = textPaintTemplate.getTextSize();
        if (ts != sTextSize || pillH != sPillH) {
            CACHE.clear();
            sTextSize = ts; sPillH = pillH;
        }
        final long key = ((nameColor & 0xFFFFFFFFL) << 8) | (role & 0xFFL);
        final Bitmap hit = CACHE.get(key);
        if (hit != null) return hit;
        final int bw = bmpW(pillW), bh = bmpH(pillH);
        if (bw <= 0 || bh <= 0) return null;
        try {
            final Bitmap bmp = Bitmap.createBitmap(bw, bh, Bitmap.Config.ARGB_8888);
            final Canvas c = new Canvas(bmp);
            final Paint bg = new Paint(Paint.ANTI_ALIAS_FLAG);
            bg.setColor((nameColor & 0x00FFFFFF) | (bgAlpha << 24));
            final float r = pillH / 2f;
            c.drawRoundRect(new RectF(0f, 0f, pillW, pillH), r, r, bg);
            final TextPaint tp = new TextPaint(textPaintTemplate);
            tp.setColor(nameColor);
            c.drawText(label, padH, textBaselineInPill, tp);
            if (CACHE.size() >= MAX) CACHE.clear();
            CACHE.put(key, bmp);
            return bmp;
        } catch (Throwable t) { // OOM etc. -> inline fallback
            return null;
        }
    }
}
