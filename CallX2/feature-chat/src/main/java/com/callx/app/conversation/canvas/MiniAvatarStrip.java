package com.callx.app.conversation.canvas;

import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.RectF;
import android.text.TextPaint;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

/**
 * A row of small overlapping circular avatars (+ optional grey "+N" chip),
 * drawn straight onto the bubble's Canvas — used for the reaction-badge
 * reactors, the poll-voters strip AND (v1122) the "Seen by" strip under a sent
 * group bubble (one implementation instead of an inline copy per view).
 *
 * v1122 allocation diet: a strip is now just a few ints + a key — no Paint /
 * TextPaint / FontMetrics / RectF / Bitmap[] per instance. The paints are
 * process-wide statics (draw is main-thread only; fillPaint's colour is set
 * before every use) and the Bitmap[] is created on the first set(), so a
 * bubble that never shows a strip (every 1:1 row, every received row) pays
 * nothing at inflate time.
 *
 * State-only + draw: the host decides WHERE (left/top/size/overlap) and WHEN
 * to invalidate. Zero per-frame allocation: each slot is ONE drawBitmap of the
 * (already circle-cropped) avatar into a reused RectF — no BitmapShader / Matrix
 * (v1121; the shader was re-aimed with setLocalMatrix every frame, which discards
 * the native shader). A slot without a bitmap (no photo / not loaded yet) draws a
 * flat grey circle.
 *
 * {@code key} identifies the set currently shown (uids + photo hashes, built
 * by the adapter): set() returns false when nothing changed so a rebind can
 * skip re-requesting bitmaps, and setBitmap() drops a late async result whose
 * key no longer matches (recycled / rebound row) instead of pinning a wrong face.
 */
final class MiniAvatarStrip {

    static final int MAX = 5;
    private static final int PLACEHOLDER_COLOR = 0xFFBDBDBD;
    private static final int CHIP_COLOR        = 0xFF9E9E9E;
    private static final int RING_COLOR        = 0xB3FFFFFF;

    /** Shared draw state (main thread only). Rebuilt only if the display density changes. */
    private static final class Shared {
        final float density;
        final Paint avatar = new Paint(Paint.ANTI_ALIAS_FLAG | Paint.FILTER_BITMAP_FLAG);
        final Paint fill = new Paint(Paint.ANTI_ALIAS_FLAG);
        final Paint ring = new Paint(Paint.ANTI_ALIAS_FLAG);
        final RectF dst = new RectF();
        // tiny chip-text cache: the reaction/poll strips (7sp) and the seen-by strip (10sp) each get one paint
        final TextPaint[] chip = new TextPaint[2];
        final float[] chipPx = new float[2];
        final float[] chipBaselineOff = new float[2];
        Shared(float density) {
            this.density = density;
            ring.setStyle(Paint.Style.STROKE);
            ring.setStrokeWidth(Math.max(1f, density));
            ring.setColor(RING_COLOR);
        }
        int chipSlot(float px) {
            for (int i = 0; i < 2; i++) {
                if (chip[i] != null && chipPx[i] == px) return i;
            }
            final int i = chip[0] == null ? 0 : 1;
            final TextPaint tp = new TextPaint(Paint.ANTI_ALIAS_FLAG);
            tp.setTextSize(px);
            tp.setColor(0xFFFFFFFF);
            tp.setFakeBoldText(true);
            tp.setTextAlign(Paint.Align.CENTER);
            final Paint.FontMetrics fm = tp.getFontMetrics();
            chip[i] = tp;
            chipPx[i] = px;
            chipBaselineOff[i] = -(fm.ascent + fm.descent) / 2f;
            return i;
        }
    }
    private static Shared shared;

    private static Shared shared(float density) {
        Shared s = shared;
        if (s == null || s.density != density) { s = new Shared(density); shared = s; }
        return s;
    }

    private final float density;
    private final float chipTextPx;
    private final int placeholderColor;
    @Nullable private Bitmap[] bitmaps; // lazy: most bubbles never show a strip

    @Nullable private String key;
    private int count;
    private int overflow;
    private String overflowText = "";

    MiniAvatarStrip(float density, float chipTextPx, int placeholderColor) {
        this.density = density;
        this.chipTextPx = chipTextPx;
        this.placeholderColor = placeholderColor;
    }

    MiniAvatarStrip(float density) {
        this(density, 7f * density, PLACEHOLDER_COLOR);
    }

    boolean isEmpty() { return count == 0 && overflow == 0; }

    /** True when {@link #set} with these arguments would change nothing (same set, bitmaps still held). */
    boolean matches(@NonNull String newKey, int avatarCount, int overflowCount) {
        final int c = Math.max(0, Math.min(avatarCount, MAX));
        final int of = Math.max(0, overflowCount);
        return newKey.equals(key) && c == count && of == overflow && !(c == 0 && of == 0);
    }

    /** @return true when the shown set changed (caller then requests one bitmap per slot). */
    boolean set(@NonNull String newKey, int avatarCount, int overflowCount) {
        int c = Math.max(0, Math.min(avatarCount, MAX));
        int of = Math.max(0, overflowCount);
        if (c == 0 && of == 0) { clear(); return false; }
        if (newKey.equals(key) && c == count && of == overflow) return false;
        if (bitmaps != null) for (int i = 0; i < MAX; i++) bitmaps[i] = null; // stale set's faces
        key = newKey;
        count = c;
        overflow = of;
        overflowText = of > 0 ? (of > 9 ? "9+" : "+" + of) : "";
        return true;
    }

    /** @return true when the bitmap was applied (key still current, slot valid). */
    boolean setBitmap(@NonNull String forKey, int slot, @Nullable Bitmap bmp) {
        if (isEmpty() || !forKey.equals(key)) return false;
        if (slot < 0 || slot >= count) return false;
        if (bitmaps == null) {
            if (bmp == null) return true;
            bitmaps = new Bitmap[MAX];
        }
        bitmaps[slot] = bmp;
        return true;
    }

    /** Batch variant (v1122): fills slots [0, count) from {@code src} (nulls allowed) with no per-slot call. */
    void setBitmaps(@Nullable Bitmap[] src) {
        if (src == null || isEmpty()) return;
        if (bitmaps == null) bitmaps = new Bitmap[MAX];
        final int n = Math.min(count, Math.min(MAX, src.length));
        for (int i = 0; i < n; i++) bitmaps[i] = src[i];
    }

    /** Drops everything (state + bitmaps). */
    void clear() {
        clearBitmaps();
        key = null;
        count = 0;
        overflow = 0;
        overflowText = "";
    }

    /** Recycle path: release bitmaps but reset the key so the next bind re-requests them. */
    void clearBitmaps() {
        if (bitmaps != null) for (int i = 0; i < MAX; i++) bitmaps[i] = null;
        key = null;
    }

    /** Total drawn width for the current set (avatars + optional chip). */
    float width(float size, float overlap) {
        int circles = count + (overflow > 0 ? 1 : 0);
        return circles > 0 ? size + (circles - 1) * (size - overlap) : 0f;
    }

    /** Draws left→right starting at {@code left}, circles {@code size} px, overlapping by {@code overlap} px. */
    void draw(@NonNull Canvas canvas, float left, float top, float size, float overlap) {
        final Shared sh = shared(density);
        final Paint ring = sh.ring;
        final float step = size - overlap;
        final float r = size / 2f;
        final float ringR = r - ring.getStrokeWidth() / 2f;
        final float cy = top + r;
        final Bitmap[] bms = bitmaps;
        float x = left;
        for (int i = 0; i < count; i++) {
            final float cx = x + r;
            Bitmap bmp = bms != null ? bms[i] : null;
            if (bmp == null || bmp.isRecycled()) {
                sh.fill.setColor(placeholderColor);
                canvas.drawCircle(cx, cy, r, sh.fill);
            } else {
                // bitmaps are already circle-cropped squares -> one plain blit, no shader / matrix
                sh.dst.set(x, top, x + size, top + size);
                canvas.drawBitmap(bmp, null, sh.dst, sh.avatar);
            }
            canvas.drawCircle(cx, cy, ringR, ring); // separates the overlap
            x += step;
        }
        if (overflow > 0) {
            final float cx = x + r;
            sh.fill.setColor(CHIP_COLOR);
            canvas.drawCircle(cx, cy, r, sh.fill);
            canvas.drawCircle(cx, cy, ringR, ring);
            final int slot = sh.chipSlot(chipTextPx);
            canvas.drawText(overflowText, cx, cy + sh.chipBaselineOff[slot], sh.chip[slot]);
        }
    }
}
