package com.callx.app.conversation.canvas;

import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Typeface;

/**
 * FILE BUBBLE DRAW — card-style: icon circle | name+meta | action button.
 *
 * Moved verbatim out of MessageBubbleCanvasView (feature-based file split,
 * no behavior change) — bind/measure/touch logic for the file bubble
 * stays on the host view; this class only owns the draw() call.
 *
 * PERF: created on the host view's first bindFile() (v1286), then reused (see the
 * `fileBubbleRenderer` field on the host)
 * and reused across every rebind while the view is recycled by the
 * RecyclerView, so all Paint objects below are allocated once in the
 * constructor and only mutated (color/style/geometry) inside draw() —
 * no per-frame `new Paint()` churn during scroll.
 */
final class FileBubbleRenderer {

    private final MessageBubbleCanvasView host;

    // ── Pooled drawing objects — allocated once, reused every draw() ───────
    private final Paint iconBgPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint actionIconPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    // v1283: one filtered bitmap paint (icon + action masks), medium-weight name face built once per process
    private final Paint bmpPaint = new Paint(Paint.FILTER_BITMAP_FLAG);
    private static final Typeface NAME_FACE = Typeface.create("sans-serif-medium", Typeface.NORMAL);

    // v1285: ellipsize results are process-wide, so a recycled row does not measure the same name again.
    private static final class Ell {
        final float width, textSize; final String out;
        Ell(float width, float textSize, String out) { this.width = width; this.textSize = textSize; this.out = out; }
    }
    private static final android.util.LruCache<String, Ell> NAME_CACHE = new android.util.LruCache<>(200);
    private static final android.util.LruCache<String, Ell> META_CACHE = new android.util.LruCache<>(64);
    // v1285: line heights, computed once per font scale
    private static float sNameSize = -1f, sNameLineH, sMetaLineH;

    private static String ellipsized(android.util.LruCache<String, Ell> cache, String raw, android.text.TextPaint paint,
                                     float width, android.text.TextUtils.TruncateAt at, boolean count) {
        final Ell hit = cache.get(raw);
        if (hit != null && Math.abs(hit.width - width) < 0.5f && hit.textSize == paint.getTextSize()) {
            if (count) com.callx.app.debug.BubblePerfStats.ac(com.callx.app.debug.BubblePerfStats.A_FILE_TXT_HIT);
            return hit.out;
        }
        String out = raw;
        if (paint.measureText(raw) > width) {
            out = android.text.TextUtils.ellipsize(raw, paint, width, at).toString();
        }
        cache.put(raw, new Ell(width, paint.getTextSize(), out));
        if (count) com.callx.app.debug.BubblePerfStats.ac(com.callx.app.debug.BubblePerfStats.A_FILE_TXT_MISS);
        return out;
    }

    /** v1288: one width formula for draw() and the off-main prewarm. */
    private static float textColWidth(float contentW, float d) {
        return Math.max(1f, contentW - (MessageBubbleCanvasView.FILE_ACTION_COL_DP
                + MessageBubbleCanvasView.FILE_ICON_COL_DP + 2f * MessageBubbleCanvasView.FILE_ROW_PAD_DP) * d);
    }

    private static android.text.TextPaint sWarmPaint;   // guarded by the class lock

    /** v1288: IO thread. Fills NAME_CACHE with a private paint, so the first draw does no measureText/ellipsize. */
    static synchronized void prewarmName(String name, android.util.DisplayMetrics dm) {
        if (sWarmPaint == null) {
            sWarmPaint = new android.text.TextPaint(Paint.ANTI_ALIAS_FLAG);
            sWarmPaint.setTypeface(NAME_FACE);
        }
        sWarmPaint.setTextSize(android.util.TypedValue.applyDimension(
                android.util.TypedValue.COMPLEX_UNIT_SP, 14f, dm));
        final float cardW = Math.round(MessageBubbleCanvasView.FILE_CARD_W_DP * dm.density);
        ellipsized(NAME_CACHE, name, sWarmPaint, textColWidth(cardW, dm.density),
                android.text.TextUtils.TruncateAt.MIDDLE, false);
    }

    // ── Action-button geometry, cached for drawRingLive() ──
    // Set at the top of every draw() call (cheap — a few float ops derived
    // from host.bubbleRect + fixed dp constants), read back by
    // drawRingLive() so it draws the live ring at the exact
    // same spot without recomputing the whole layout.
    private float lastActionCx, lastActionCy, lastActionR;

    FileBubbleRenderer(MessageBubbleCanvasView host) {
        this.host = host;
    }

    void draw(Canvas canvas) {
        final long _t0 = com.callx.app.debug.BubblePerfStats.t();
        try { drawImpl(canvas); } finally { com.callx.app.debug.BubblePerfStats.acT(com.callx.app.debug.BubblePerfStats.A_FILE_DRAW, _t0); }
    }

    private void drawImpl(Canvas canvas) {
        int hPad = Math.round(MessageBubbleCanvasView.H_PADDING_DP * host.density);
        int vPad = Math.round(MessageBubbleCanvasView.AUDIO_MUSIC_VPAD_DP * host.density);
        int replyGap = host.hasReply ? Math.round(MessageBubbleCanvasView.REPLY_GAP_TO_MESSAGE_DP * host.density) : 0;
        float top  = host.bubbleTop + host.replyBoxHeight + replyGap + vPad;
        float left = host.bubbleRect.left + hPad;
        float rowPad  = MessageBubbleCanvasView.FILE_ROW_PAD_DP * host.density;
        float iconCol = MessageBubbleCanvasView.FILE_ICON_COL_DP * host.density;
        float actCol  = MessageBubbleCanvasView.FILE_ACTION_COL_DP * host.density;
        float contentW = host.bubbleRect.width() - hPad * 2f;

        // ── Icon: one pre-baked per-extension bitmap (v1283) ───────────────────────────────────────────────────────────
        final float cy = top + host.fileCardHeight / 2f;
        final Bitmap ic = FileTypeIcons.icon(host.fileKind, host.density);
        if (ic != null) {
            canvas.drawBitmap(ic, left, cy - ic.getHeight() / 2f, bmpPaint);
        } else {   // OOM fallback: flat rounded tile in the kind colour
            iconBgPaint.setColor(host.fileIconColor);
            final float fw = FileTypeIcons.iconW(host.density), fh = FileTypeIcons.iconH(host.density);
            canvas.drawRoundRect(left, cy - fh / 2f, left + fw, cy + fh / 2f, 9f * host.density, 9f * host.density, iconBgPaint);
        }

        // ── Action button (right column): baked ring+glyph mask tinted with the text colour ────────────────────────
        final int base = host.fileTextColor;
        float aRight = host.bubbleRect.right - hPad;
        float aLeft  = aRight - actCol;
        float actCx  = aLeft + actCol / 2f;
        float actCy  = cy;
        float actR   = actCol * 0.38f;
        lastActionCx = actCx; lastActionCy = actCy; lastActionR = actR;
        final int ms = Math.round(MessageBubbleCanvasView.FILE_ACTION_COL_DP * 0.76f * host.density);   // same formula as bindFile()'s prewarm
        final boolean openPill = !host.fileIsDownloading && host.fileIsCached;   // v1294: "Open" text pill
        final Bitmap mk = FileTypeIcons.mask(host.fileIsDownloading ? FileTypeIcons.M_STOP
                : (host.fileIsCached ? FileTypeIcons.M_OPEN : FileTypeIcons.M_DOWNLOAD), ms);
        if (openPill && mk != null) {   // tap target = the pill (wider than the 33dp circle), never shorter than the circle
            final float hw = mk.getWidth() / 2f, hh = Math.max(mk.getHeight() / 2f, actR);
            host.fileActionRect.set(actCx - hw, actCy - hh, actCx + hw, actCy + hh);
        } else {
            host.fileActionRect.set(actCx - actR, actCy - actR, actCx + actR, actCy + actR);
        }
        if (mk != null) {
            bmpPaint.setColor(base);
            canvas.drawBitmap(mk, actCx - mk.getWidth() / 2f, actCy - mk.getHeight() / 2f, bmpPaint);
        }
        // (progress / spinner ring while downloading is drawn live from the overlay layer: drawRingLive())

        // ── Name + meta text (centre column) ──────────────────────────────────
        float textLeft = left + iconCol + rowPad;
        float textColW = textColWidth(contentW, host.density);
        final float nameSize = host.spToPx(14f), metaSize = host.spToPx(11.5f);
        if (sNameSize != nameSize) {
            host.textPaint.setTextSize(metaSize);
            host.textPaint.setTypeface(Typeface.DEFAULT);
            sMetaLineH = host.textPaint.getFontSpacing();
            host.textPaint.setTextSize(nameSize);
            host.textPaint.setTypeface(NAME_FACE);
            sNameLineH = host.textPaint.getFontSpacing();
            sNameSize = nameSize;
        }
        host.textPaint.setTextSize(nameSize);
        host.textPaint.setTypeface(NAME_FACE);
        host.textPaint.setColor(base);
        final String displayName = ellipsized(NAME_CACHE, host.fileNameText, host.textPaint, textColW,
                android.text.TextUtils.TruncateAt.MIDDLE, true);
        final float totalTxtH = sNameLineH + 2f * host.density + sMetaLineH;
        final float nameY = top + (host.fileCardHeight - totalTxtH) / 2f + sNameLineH * 0.85f;
        canvas.drawText(displayName, textLeft, nameY, host.textPaint);
        host.textPaint.setTextSize(metaSize);
        host.textPaint.setTypeface(Typeface.DEFAULT);
        host.textPaint.setColor((base & 0x00FFFFFF) | 0xB3000000);   // dimmed meta, follows the bubble's text colour
        final float metaY = nameY + 2f * host.density + sMetaLineH * 0.85f;
        final float footerW = host.footerReserveWidth;   // time + tick (+ expiry), set in measure
        canvas.drawText(ellipsized(META_CACHE, host.fileSizeMimeText, host.textPaint, Math.max(1f, textColW - footerW),
                android.text.TextUtils.TruncateAt.END, false), textLeft, metaY, host.textPaint);

        // ── Footer ─────────────────────────────────────────────────────────────
        host.drawFooter(canvas, metaY, aLeft - rowPad);   // v1289: same line as the size, like the song bubble
    }

    /** v853: progress / spinner ring on the action button, painted from the host's overlay layer. */
    void drawRingLive(Canvas canvas) {
        if (!host.fileIsDownloading) return;
        actionIconPaint.setColor(host.fileTextColor);
        actionIconPaint.setStyle(Paint.Style.FILL);
        host.drawProgressRing(canvas, lastActionCx, lastActionCy, lastActionR * 1.4f, actionIconPaint, host.fileDownloadPercent);
    }
}
