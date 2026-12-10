package com.callx.app.conversation.canvas;

import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.RectF;
import android.text.TextPaint;
import android.util.LongSparseArray;

import androidx.annotation.Nullable;

/**
 * v1131: process-wide pre-baked Admin/Owner pills.
 *
 * The pill (tinted rounded rect + role text) only depends on (name colour, role) at a fixed text size /
 * pill height, and the colour palette is tiny. So each combination is rasterised once into a small
 * bitmap and every view just blits it: one drawBitmap instead of an AA drawRoundRect + a glyph run.
 *
 * v1335: primitive-keyed (LongSparseArray -> no Long boxing per lookup) and filled off-thread on group open
 * ({@link #prebake}) so the first scroll never rasterises on the main thread. All access is guarded by the
 * cache's own monitor (uncontended on the hot path). Bitmaps are never recycled on eviction (a RenderNode may
 * still reference one); the GC reclaims them once the last node re-records.
 */
final class GroupBadgePillCache {

    private static final int MAX = 64;
    private static final LongSparseArray<Bitmap> CACHE = new LongSparseArray<>(32);
    private static float sTextSize = -1f, sPillH = -1f;

    private GroupBadgePillCache() {}

    static int bmpW(float pillW) { return (int) Math.ceil(pillW); }
    static int bmpH(float pillH) { return (int) Math.ceil(pillH); }

    private static long key(int nameColor, byte role) {
        return ((nameColor & 0xFFFFFFFFL) << 8) | (role & 0xFFL);
    }

    /** Resets the cache if the pill's text size / height changed (font scale, density). Caller holds the lock. */
    private static void stamp(float ts, float pillH) {
        if (ts != sTextSize || pillH != sPillH) {
            CACHE.clear();
            sTextSize = ts; sPillH = pillH;
        }
    }

    /**
     * @param nameColor solid name colour (pill text); fill = same colour at {@code bgAlpha}
     * @return the pill bitmap, or null if it could not be built (caller draws inline)
     */
    @Nullable
    static Bitmap get(TextPaint textPaintTemplate, byte role, String label, int nameColor, int bgAlpha,
                      float pillW, float pillH, float textBaselineInPill, float padH) {
        final float ts = textPaintTemplate.getTextSize();
        final long k = key(nameColor, role);
        synchronized (CACHE) {
            stamp(ts, pillH);
            final Bitmap hit = CACHE.get(k);
            if (hit != null) return hit;
        }
        final Bitmap bmp = build(textPaintTemplate, label, nameColor, bgAlpha, pillW, pillH, textBaselineInPill, padH);
        if (bmp == null) return null;
        synchronized (CACHE) {
            if (ts != sTextSize || pillH != sPillH) return bmp;   // stamp moved on meanwhile: use once, don't cache
            final Bitmap raced = CACHE.get(k);
            if (raced != null) return raced;
            if (CACHE.size() >= MAX) CACHE.clear();
            CACHE.put(k, bmp);
        }
        return bmp;
    }

    /** Any thread. Rasterises every (colour x role) pill that is not cached yet. Arrays are parallel per role. */
    static void prebake(TextPaint tpl, int[] colors, byte[] roles, String[] labels, float[] pillWs,
                        float pillH, float textBaselineInPill, float padH, int bgAlpha) {
        final float ts = tpl.getTextSize();
        for (int r = 0; r < roles.length; r++) {
            for (int c = 0; c < colors.length; c++) {
                final long k = key(colors[c], roles[r]);
                synchronized (CACHE) {
                    stamp(ts, pillH);
                    if (CACHE.get(k) != null) continue;
                }
                final Bitmap bmp = build(tpl, labels[r], colors[c], bgAlpha, pillWs[r], pillH, textBaselineInPill, padH);
                if (bmp == null) continue;
                synchronized (CACHE) {
                    if (ts != sTextSize || pillH != sPillH) return;
                    if (CACHE.get(k) == null && CACHE.size() < MAX) CACHE.put(k, bmp);
                }
            }
        }
    }

    @Nullable
    private static Bitmap build(TextPaint tpl, String label, int nameColor, int bgAlpha,
                                float pillW, float pillH, float textBaselineInPill, float padH) {
        final int bw = bmpW(pillW), bh = bmpH(pillH);
        if (bw <= 0 || bh <= 0) return null;
        try {
            final Bitmap bmp = Bitmap.createBitmap(bw, bh, Bitmap.Config.ARGB_8888);
            final Canvas c = new Canvas(bmp);
            final Paint bg = new Paint(Paint.ANTI_ALIAS_FLAG);
            bg.setColor((nameColor & 0x00FFFFFF) | (bgAlpha << 24));
            final float r = pillH / 2f;
            c.drawRoundRect(new RectF(0f, 0f, pillW, pillH), r, r, bg);
            final TextPaint tp = new TextPaint(tpl);
            tp.setColor(nameColor);
            c.drawText(label, padH, textBaselineInPill, tp);
            return bmp;
        } catch (Throwable t) { // OOM etc. -> inline fallback
            return null;
        }
    }
}
