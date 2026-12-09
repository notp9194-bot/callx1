package com.callx.app.conversation.canvas;

import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.Typeface;

/**
 * FILE BUBBLE DRAW — card-style: icon circle | name+meta | action button.
 *
 * Moved verbatim out of MessageBubbleCanvasView (feature-based file split,
 * no behavior change) — bind/measure/touch logic for the file bubble
 * stays on the host view; this class only owns the draw() call.
 *
 * PERF: this instance is created once per MessageBubbleCanvasView (see the
 * `final FileBubbleRenderer fileBubbleRenderer = ...` field on the host)
 * and reused across every rebind while the view is recycled by the
 * RecyclerView, so all Paint/Path objects below are allocated once in the
 * constructor and only mutated (color/style/geometry) inside draw() —
 * no per-frame `new Paint()`/`new Path()` churn during scroll.
 */
final class FileBubbleRenderer {

    private final MessageBubbleCanvasView host;

    // ── Pooled drawing objects — allocated once, reused every draw() ───────
    private final Paint iconBgPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Path glyphPath = new Path();
    private final Paint glyphPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint actionBgPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint actionIconPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    // Shared by the "open" (right-arrow) and "download" (down-arrow) glyphs —
    // only one of the two is ever drawn per frame, so one reusable Path
    // covers both; reset() before each shape.
    private final Path actionArrowPath = new Path();
    // v1283: one filtered bitmap paint (icon + action masks), medium-weight name face built once per process
    private final Paint bmpPaint = new Paint(Paint.FILTER_BITMAP_FLAG);
    private static final Typeface NAME_FACE = Typeface.create("sans-serif-medium", Typeface.NORMAL);

    // ── Ellipsize/measure cache — fileNameText/fileSizeMimeText only
    // change on rebind (bindFile()), but the old code ran measureText() +
    // TextUtils.ellipsize() on every single draw() during scroll. Cache the
    // displayed string and only recompute when either the raw text or the
    // available column width (textColW, tied to the card's layout) changes.
    private String lastNameRaw;
    private float lastNameColW = -1f;
    private String cachedNameDisplay;
    private String lastMetaRaw;
    private float lastMetaColW = -1f;
    private String cachedMetaDisplay;

    // ── Action-button geometry, cached for drawIndeterminateSpinnerOnly() ──
    // Set at the top of every draw() call (cheap — a few float ops derived
    // from host.bubbleRect + fixed dp constants), read back by
    // drawIndeterminateSpinnerOnly() so it draws the live ring at the exact
    // same spot without recomputing the whole layout.
    private float lastActionCx, lastActionCy, lastActionR;

    FileBubbleRenderer(MessageBubbleCanvasView host) {
        this.host = host;
        // Colors/styles that never change frame-to-frame are set once here.
        glyphPaint.setColor(0xFFFFFFFF);
        glyphPaint.setStyle(Paint.Style.FILL);
        actionBgPaint.setColor(0x22000000);
    }

    void draw(Canvas canvas) {
        draw(canvas, false);
    }

    /**
     * @param spinnerHandledSeparately when true, skips drawing the LIVE
     *        indeterminate progress ring (fileDownloadPercent < 0) inline —
     *        the action-button circle behind it is still drawn (static).
     *        Caller must then call drawIndeterminateSpinnerOnly() every
     *        frame on top of a cached Picture/RenderNode — see
     *        MessageBubbleCanvasView#drawFileBubbleWithOptionalCache().
     *        Mirrors MediaRenderer's spinnerHandledSeparately split.
     */
    void draw(Canvas canvas, boolean spinnerHandledSeparately) {
        final long _t0 = com.callx.app.debug.BubblePerfStats.t();
        try { drawImpl(canvas); } finally { com.callx.app.debug.BubblePerfStats.acT(com.callx.app.debug.BubblePerfStats.A_FILE_DRAW, _t0); }
    }

    private void drawImpl(Canvas canvas) {
        int hPad = Math.round(MessageBubbleCanvasView.H_PADDING_DP * host.density);
        int vPad = Math.round(MessageBubbleCanvasView.V_PADDING_DP * host.density);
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
        host.fileActionRect.set(actCx - actR, actCy - actR, actCx + actR, actCy + actR);
        lastActionCx = actCx; lastActionCy = actCy; lastActionR = actR;
        final int ms = Math.round(MessageBubbleCanvasView.FILE_ACTION_COL_DP * 0.76f * host.density);   // same formula as bindFile()'s prewarm
        final Bitmap mk = FileTypeIcons.mask(host.fileIsDownloading ? FileTypeIcons.M_STOP
                : (host.fileIsCached ? FileTypeIcons.M_OPEN : FileTypeIcons.M_DOWNLOAD), ms);
        if (mk != null) {
            bmpPaint.setColor(base);
            canvas.drawBitmap(mk, actCx - mk.getWidth() / 2f, actCy - mk.getHeight() / 2f, bmpPaint);
        }
        // (progress / spinner ring while downloading is drawn live from the overlay layer: drawRingLive())

        // ── Name + meta text (centre column) ──────────────────────────────────
        float textLeft = left + iconCol + rowPad;
        float textRight = aLeft - rowPad;
        float textColW = Math.max(1f, textRight - textLeft);
        host.textPaint.setTextSize(host.spToPx(14f));
        host.textPaint.setTypeface(NAME_FACE);
        host.textPaint.setColor(base);
        String displayName;
        if (cachedNameDisplay != null && host.fileNameText.equals(lastNameRaw) && textColW == lastNameColW) {
            displayName = cachedNameDisplay;
            com.callx.app.debug.BubblePerfStats.ac(com.callx.app.debug.BubblePerfStats.A_FILE_TXT_HIT);
        } else {
            displayName = host.fileNameText;
            if (host.textPaint.measureText(host.fileNameText) > textColW) {
                displayName = android.text.TextUtils.ellipsize(
                        host.fileNameText, host.textPaint, textColW, android.text.TextUtils.TruncateAt.MIDDLE).toString();
            }
            lastNameRaw = host.fileNameText;
            lastNameColW = textColW;
            cachedNameDisplay = displayName;
            com.callx.app.debug.BubblePerfStats.ac(com.callx.app.debug.BubblePerfStats.A_FILE_TXT_MISS);
        }
        float nameLineH = host.textPaint.getFontSpacing();
        float metaLineH;
        {
            host.textPaint.setTextSize(host.spToPx(11.5f));
            host.textPaint.setTypeface(Typeface.DEFAULT);
            metaLineH = host.textPaint.getFontSpacing();
            host.textPaint.setTextSize(host.spToPx(14f));
            host.textPaint.setTypeface(NAME_FACE);
        }
        float totalTxtH = nameLineH + 2f * host.density + metaLineH;
        float nameY = top + (host.fileCardHeight - totalTxtH) / 2f + nameLineH * 0.85f;
        canvas.drawText(displayName, textLeft, nameY, host.textPaint);
        host.textPaint.setTextSize(host.spToPx(11.5f));
        host.textPaint.setTypeface(Typeface.DEFAULT);
        host.textPaint.setColor((base & 0x00FFFFFF) | 0xB3000000);   // dimmed meta, follows the bubble's text colour
        float metaY = nameY + 2f * host.density + metaLineH * 0.85f;
        String displayMeta;
        if (cachedMetaDisplay != null && host.fileSizeMimeText.equals(lastMetaRaw) && textColW == lastMetaColW) {
            displayMeta = cachedMetaDisplay;
        } else {
            displayMeta = host.fileSizeMimeText;
            if (host.textPaint.measureText(displayMeta) > textColW) {
                displayMeta = android.text.TextUtils.ellipsize(
                        displayMeta, host.textPaint, textColW, android.text.TextUtils.TruncateAt.END).toString();
            }
            lastMetaRaw = host.fileSizeMimeText;
            lastMetaColW = textColW;
            cachedMetaDisplay = displayMeta;
        }
        canvas.drawText(displayMeta, textLeft, metaY, host.textPaint);

        // ── Footer ─────────────────────────────────────────────────────────────
        int footerH = Math.round(host.spToPx(MessageBubbleCanvasView.FOOTER_TEXT_SP) + MessageBubbleCanvasView.FOOTER_GAP_DP * host.density);
        host.drawFooter(canvas, host.bubbleRect.bottom - vPad * 0.4f, host.bubbleRect.right - hPad);
    }

    /**
     * Draws ONLY the live indeterminate spinner ring, at the exact position
     * the last draw(canvas, true) call computed and cached in
     * lastActionCx/lastActionCy/lastActionR. Meant to be called every frame
     * on top of a cached Picture/RenderNode that has everything else
     * (icon circle, action-button circle, name/meta text, footer) already
     * baked in — see MessageBubbleCanvasView#drawFileBubbleWithOptionalCache().
     * No-ops unless still actually in the indeterminate-downloading state.
     */
    /** v853: progress / spinner ring on the action button, painted from the host's overlay layer. */
    void drawRingLive(Canvas canvas) {
        if (!host.fileIsDownloading) return;
        actionIconPaint.setColor(host.fileTextColor);
        actionIconPaint.setStyle(Paint.Style.FILL);
        host.drawProgressRing(canvas, lastActionCx, lastActionCy, lastActionR * 1.4f, actionIconPaint, host.fileDownloadPercent);
    }

    void drawIndeterminateSpinnerOnly(Canvas canvas) {
        if (!host.fileIsDownloading || host.fileDownloadPercent >= 0) return;
        actionIconPaint.setColor(host.fileTextColor);
        actionIconPaint.setStyle(Paint.Style.FILL);
        host.drawProgressRing(canvas, lastActionCx, lastActionCy, lastActionR * 1.4f, actionIconPaint, host.fileDownloadPercent);
    }
}
