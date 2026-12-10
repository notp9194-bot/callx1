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
    private final Paint bmpPaint = new Paint();   // v1296: every icon/mask/pill is drawn 1:1 at whole pixels -> no bitmap filtering
    private int lastMaskSize;
    // v1304: dedicated text paints (was: mutating the host's shared textPaint - size + typeface + colour - twice per record).
    // Typeface is set once; size/colour only when they actually change.
    private final android.text.TextPaint namePaint = new android.text.TextPaint(Paint.ANTI_ALIAS_FLAG);
    private final android.text.TextPaint metaPaint = new android.text.TextPaint(Paint.ANTI_ALIAS_FLAG);
    private float namePaintSize = -1f, metaPaintSize = -1f;
    private int namePaintColor, metaPaintColor;
    private boolean paintColorsSet;
    private float ringPaintStroke = -1f;
    static final Typeface NAME_FACE = Typeface.create("sans-serif-medium", Typeface.NORMAL);

    // v1285: ellipsize results are process-wide, so a recycled row does not measure the same name again.
    // v1305: each entry holds up to THREE (width -> result) slots, newest first: card width (prewarm), reply-widened bubble and
    // expiry-reserved name line. Immutable: the IO-thread prewarm and the main thread share entries safely.
    private static final class Ell {
        final float w0, w1, w2, textSize; final String o0, o1, o2;
        Ell(float w0, String o0, float w1, String o1, float w2, String o2, float textSize) {
            this.w0 = w0; this.o0 = o0; this.w1 = w1; this.o1 = o1; this.w2 = w2; this.o2 = o2; this.textSize = textSize;
        }
    }
    private static final android.util.LruCache<String, Ell> NAME_CACHE = new android.util.LruCache<>(200);
    private static final android.util.LruCache<String, Ell> META_CACHE = new android.util.LruCache<>(64);
    // v1285: line heights, computed once per font scale
    private static float sNameSize = -1f, sNameLineH, sMetaLineH;

    private static String ellipsized(android.util.LruCache<String, Ell> cache, String raw, android.text.TextPaint paint,
                                     float width, android.text.TextUtils.TruncateAt at, boolean count) {
        final float ts = paint.getTextSize();
        final Ell hit = cache.get(raw);
        if (hit != null && hit.textSize == ts) {
            String r = null;
            if (Math.abs(hit.w0 - width) < 0.5f) r = hit.o0;
            else if (hit.o1 != null && Math.abs(hit.w1 - width) < 0.5f) r = hit.o1;
            else if (hit.o2 != null && Math.abs(hit.w2 - width) < 0.5f) r = hit.o2;
            if (r != null) {
                if (count) com.callx.app.debug.BubblePerfStats.ac(com.callx.app.debug.BubblePerfStats.A_FILE_TXT_HIT);
                return r;
            }
        }
        String out = raw;
        if (paint.measureText(raw) > width) {
            out = android.text.TextUtils.ellipsize(raw, paint, width, at).toString();
        }
        // a miss means no slot matched: push in front, oldest drops off
        final Ell next = (hit != null && hit.textSize == ts)
                ? new Ell(width, out, hit.w0, hit.o0, hit.w1, hit.o1, ts)
                : new Ell(width, out, Float.NaN, null, Float.NaN, null, ts);
        cache.put(raw, next);
        if (count) com.callx.app.debug.BubblePerfStats.ac(com.callx.app.debug.BubblePerfStats.A_FILE_TXT_MISS);
        return out;
    }

    private static final float META_FOOTER_CLEAR_DP = 40f;   // room the footer can take from the size line
    private static final float ICON_LEFT_DP = 6f;   // same as the 6dp gap above and below the icon

    /** v1288: one width formula for draw() and the off-main prewarm. */
    private static float textColWidth(float contentW, float d) {
        // v1313: the icon starts ICON_LEFT_DP from the edge, so the text column gains the difference to H_PADDING_DP
        return Math.max(1f, contentW + (MessageBubbleCanvasView.H_PADDING_DP - ICON_LEFT_DP) * d
                - (MessageBubbleCanvasView.FILE_ACTION_COL_DP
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
        FileTypeIcons.ensureKindAsync(FileTypeIcons.kindOf(name, null), dm.density);   // v1294: this kind's icon is baked before the bind
    }

    // ── Action-button geometry, cached for drawRingLive() ──
    // Set at the top of every draw() call (cheap — a few float ops derived
    // from host.bubbleRect + fixed dp constants), read back by
    // drawRingLive() so it draws the live ring at the exact
    // same spot without recomputing the whole layout.
    private float lastActionCx, lastActionCy, lastActionR;

    FileBubbleRenderer(MessageBubbleCanvasView host) {
        this.host = host;
        namePaint.setTypeface(NAME_FACE);
        metaPaint.setTypeface(Typeface.DEFAULT);
    }

    void draw(Canvas canvas) {
        final long _t0 = com.callx.app.debug.BubblePerfStats.t();
        try { drawImpl(canvas); } finally { com.callx.app.debug.BubblePerfStats.acT(com.callx.app.debug.BubblePerfStats.A_FILE_DRAW, _t0); }
    }

    private void drawImpl(Canvas canvas) {
        int hPad = Math.round(MessageBubbleCanvasView.H_PADDING_DP * host.density);
        int vPad = Math.round(MessageBubbleCanvasView.AUDIO_MUSIC_VPAD_DP * host.density);
        int replyGap = host.hasReply ? Math.round(MessageBubbleCanvasView.REPLY_GAP_TO_MESSAGE_DP * host.density) : 0;
        float top  = host.bubbleTop + host.headH + replyGap + vPad;
        float left = host.bubbleRect.left + Math.round(ICON_LEFT_DP * host.density);
        float rowPad  = MessageBubbleCanvasView.FILE_ROW_PAD_DP * host.density;
        float iconCol = MessageBubbleCanvasView.FILE_ICON_COL_DP * host.density;
        float actCol  = MessageBubbleCanvasView.FILE_ACTION_COL_DP * host.density;
        float contentW = host.bubbleRect.width() - hPad * 2f;

        // ── Icon: one pre-baked per-extension bitmap (v1283) ───────────────────────────────────────────────────────────
        final float cy = top + host.fileCardHeight / 2f;
        final Bitmap ic0 = FileTypeIcons.icon(host.fileKind, host.density);
        Bitmap ic = (ic0 != null && FileTypeIcons.usableOn(ic0, canvas)) ? ic0 : null;   // v1297: HARDWARE icon never meets a software canvas
        if (ic == null && ic0 != null) ic = FileTypeIcons.softIcon(host.fileKind, host.density);   // v1346: software copy keeps the glyph
        if (ic != null) {
            canvas.drawBitmap(ic, Math.round(left), Math.round(cy - ic.getHeight() / 2f), bmpPaint);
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
        final float lift = MessageBubbleCanvasView.FILE_LIFT_DP * host.density;
        float actCy  = cy - lift;
        float actR   = actCol * 0.38f;
        lastActionCx = actCx; lastActionCy = actCy; lastActionR = actR;
        final int ms = Math.round(MessageBubbleCanvasView.FILE_ACTION_COL_DP * 0.76f * host.density);   // same formula as bindFile()'s prewarm
        lastMaskSize = ms;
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
            if (host.fileIsDownloading) {   // v1296: dimmed ring = the progress track; the live arc (drawRingLive) fills it
                final Bitmap tr = FileTypeIcons.mask(FileTypeIcons.M_TRACK, ms);
                if (tr != null) {
                    bmpPaint.setColor((base & 0x00FFFFFF) | 0x55000000);
                    canvas.drawBitmap(tr, Math.round(actCx - tr.getWidth() / 2f), Math.round(actCy - tr.getHeight() / 2f), bmpPaint);
                }
            }
            bmpPaint.setColor(base);
            canvas.drawBitmap(mk, Math.round(actCx - mk.getWidth() / 2f), Math.round(actCy - mk.getHeight() / 2f), bmpPaint);
        }
        // (progress / spinner ring while downloading is drawn live from the overlay layer: drawRingLive())

        // ── Name + meta text (centre column) ──────────────────────────────────
        float textLeft = left + iconCol + rowPad;
        float textColW = textColWidth(contentW, host.density);
        final float nameSize = host.spToPx(14f), metaSize = host.spToPx(11.5f);
        // v1304: dedicated paints - size/colour are set only when they changed (typeface once, in the constructor).
        if (namePaintSize != nameSize) { namePaint.setTextSize(nameSize); namePaintSize = nameSize; }
        if (metaPaintSize != metaSize) { metaPaint.setTextSize(metaSize); metaPaintSize = metaSize; }
        if (sNameSize != nameSize) {
            sMetaLineH = metaPaint.getFontSpacing();
            sNameLineH = namePaint.getFontSpacing();
            sNameSize = nameSize;
        }
        final int metaColor = (base & 0x00FFFFFF) | 0xB3000000;   // dimmed meta, follows the bubble's text colour
        if (!paintColorsSet || namePaintColor != base) { namePaint.setColor(base); namePaintColor = base; }
        if (!paintColorsSet || metaPaintColor != metaColor) { metaPaint.setColor(metaColor); metaPaintColor = metaColor; }
        paintColorsSet = true;
        // v1303/v1304: expiry countdown rides the name line (live, right-aligned) so the size label is never squeezed by it.
        // The reserve is STABLE (digits measured as '8'), so a ticking countdown never changes the name's ellipsis width.
        final boolean expOnName = host.hasExpiry && host.expiryText != null && !host.expiryText.isEmpty();
        final float expW = expOnName ? host.expiryStableReserveWidth() : 0f;
        final String displayName = ellipsized(NAME_CACHE, host.fileNameText, namePaint, Math.max(1f, textColW - expW),
                android.text.TextUtils.TruncateAt.MIDDLE, true);
        final float totalTxtH = sNameLineH + 2f * host.density + sMetaLineH;
        final float nameY = top + (host.fileCardHeight - totalTxtH) / 2f + sNameLineH * 0.85f - lift;
        canvas.drawText(displayName, textLeft, nameY, namePaint);
        final float metaY = nameY + 2f * host.density + sMetaLineH * 0.85f;
        canvas.drawText(ellipsized(META_CACHE, host.fileSizeMimeText, metaPaint,
                // v1317: fixed width. A time-text-dependent width missed META_CACHE (and re-measured) per message.
                Math.max(1f, textColW - META_FOOTER_CLEAR_DP * host.density),
                android.text.TextUtils.TruncateAt.END, false), textLeft, metaY, metaPaint);

        // ── Footer ─────────────────────────────────────────────────────────────
        // v1310: bottom padding, right-aligned to the bubble edge (under the action button).
        host.drawFooter(canvas, host.bubbleRect.bottom - 4f * host.density, host.bubbleRect.right - hPad);
        // expiry stays on the name line, left of the action target ("Open" pill can be wider than the 44dp column)
        final float footerRight = Math.min(aLeft, host.fileActionRect.left) - rowPad;
        if (expOnName) {
            host.footerExpiryBaseY = nameY;
            host.footerExpiryRightX = footerRight;
        }
    }

    /** v853: progress / spinner ring on the action button, painted from the host's overlay layer. */
    void drawRingLive(Canvas canvas) {
        if (!host.fileIsDownloading || lastMaskSize <= 0) return;
        // v1296: was FILL style with no stroke set -> drawArc painted a filled wedge. Now a STROKE arc on the mask's own
        // ring radius (same stroke, a touch bolder), over the dimmed TRACK ring. Paint configured once per mask size.
        final float sw = FileTypeIcons.ringStroke(lastMaskSize);
        if (ringPaintStroke != sw) {
            actionIconPaint.setStyle(Paint.Style.STROKE);
            actionIconPaint.setStrokeCap(Paint.Cap.ROUND);
            actionIconPaint.setStrokeWidth(sw * 1.25f);
            ringPaintStroke = sw;
        }
        actionIconPaint.setColor(host.fileTextColor);
        host.drawProgressRing(canvas, lastActionCx, lastActionCy, lastMaskSize - 2f * sw, actionIconPaint, host.fileDownloadPercent);
    }
}
