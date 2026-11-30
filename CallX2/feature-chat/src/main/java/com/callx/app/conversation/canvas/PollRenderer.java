package com.callx.app.conversation.canvas;

import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.RectF;
import android.text.StaticLayout;

/**
 * Draws the poll card inside the normal bubble background.
 * Layout (top-to-bottom inside bubble's vPad):
 *   POLL icon + "POLL" label + chip  — header row
 *   question StaticLayout
 *   subtitle ("Select one/more answer")
 *   N option rows (fill bar + icon + text + pct%)
 *   total-votes footer
 *   timestamp/tick footer (anchor armed by {@link #armFooter()})
 *
 * v989: the card is recorded as TWO child RenderNodes so a vote re-records only the small one.
 *
 *   STATIC node  ({@link #drawStatic}):  header (icon/label/chip), question, subtitle, option TEXT.
 *                Never changes on a vote. These are the expensive ops (StaticLayout.draw = many glyph runs).
 *   DYNAMIC node ({@link #drawDynamic}): option bg, fill bar, stroke, radio/check icon, pct text, votes footer,
 *                + hit geometry (option rects, voters rect). Cheap rects/circles/short strings.
 *
 * Z-ORDER: the host replays DYNAMIC first and STATIC second. That keeps the original paint order where it
 * matters - the translucent fill bar sits UNDER the option text (text was always painted after the fill).
 * Nothing else in the two passes overlaps (header/question/subtitle are above the rows; the icon, the text
 * and the pct label occupy disjoint horizontal bands inside a row), so the result is pixel-identical.
 *
 * All row geometry (row heights, first-row offset) is precomputed by the host's onMeasure (and memoized in
 * PollLayoutSet), so neither pass measures anything.
 */
final class PollRenderer {

    private final MessageBubbleCanvasView host;

    // PERF (ultra-opt pass): reused every draw() instead of `new RectF()`.
    private final RectF chipRect = new RectF();

    // v987: chip text is only "LIVE"/"CLOSED" -> measure once per distinct string instead of every record.
    private String chipTextCached;
    private float chipTxtWCached;

    // Card content box for the current record (same formulas the single draw() used).
    private float left, right, top;

    PollRenderer(MessageBubbleCanvasView host) {
        this.host = host;
    }

    private void geom() {
        final float padH = MessageBubbleCanvasView.POLL_PADDING_H_DP * host.density;
        final float padTop = MessageBubbleCanvasView.POLL_PADDING_TOP_DP * host.density;
        final float vPad = MessageBubbleCanvasView.V_PADDING_DP * host.density;
        final int hPad = Math.round(MessageBubbleCanvasView.H_PADDING_DP * host.density);
        left = host.bubbleLeft + hPad + padH;
        right = host.bubbleLeft + host.bubbleRect.width() - hPad - padH;
        top = host.bubbleTop + vPad + padTop;
    }

    /** Inline (non-RenderNode) path: same visual order as the node replay (dynamic, then static). */
    void draw(Canvas canvas) {
        drawDynamic(canvas);
        drawStatic(canvas);
        armFooter();
    }

    /**
     * Records where the timestamp/tick footer goes (drawFooter() paints nothing - the footer is live in the
     * overlay layer). Called by the host on EVERY outer pass, because the outer pass resets footerLiveValid
     * while the child nodes below may be reused without re-recording.
     */
    void armFooter() {
        final int hPad = Math.round(MessageBubbleCanvasView.H_PADDING_DP * host.density);
        final int fvPad = Math.round(MessageBubbleCanvasView.V_PADDING_DP * host.density);
        host.drawFooter(null, host.bubbleRect.bottom - fvPad * 0.4f, host.bubbleRect.right - hPad);
    }

    // ═════════════════════════════ STATIC ═════════════════════════════════
    void drawStatic(Canvas canvas) {
        geom();
        final float density = host.density;

        // ── Header row: poll icon dot + "POLL" label + status chip ──────────
        float iconSz  = MessageBubbleCanvasView.POLL_HEADER_ICON_SIZE_DP * density;
        float iconMar = MessageBubbleCanvasView.POLL_HEADER_ICON_MARGIN_DP * density;

        host.pollOptionBgPaint.setColor(MessageBubbleCanvasView.POLL_HEADER_ICON_COLOR);
        canvas.drawCircle(left + iconSz / 2f, top + host.pollHeaderRowH / 2f, iconSz / 2f * 0.7f, host.pollOptionBgPaint);

        // v987: metrics are resolved once in the host's init block -> no JNI per record.
        Paint.FontMetrics hfm = host.pollHeaderFmScratch;
        float labelBaseline = top + host.pollHeaderRowH / 2f - (hfm.ascent + hfm.descent) / 2f;
        canvas.drawText(host.pollLabelText, left + iconSz + iconMar, labelBaseline, host.pollHeaderLabelPaint);

        // Status chip (CLOSED or LIVE)
        String chipText = host.pollChipText;
        if (chipText != chipTextCached) {
            chipTextCached = chipText;
            chipTxtWCached = host.pollChipPaint.measureText(chipText);
        }
        float chipTxtW  = chipTxtWCached;
        float chipPadH  = MessageBubbleCanvasView.POLL_CHIP_PAD_H_DP * density;
        float chipPadV  = MessageBubbleCanvasView.POLL_CHIP_PAD_V_DP * density;
        float chipW     = chipTxtW + chipPadH * 2;
        Paint.FontMetrics cfm = host.pollChipFmScratch;
        float chipH     = cfm.descent - cfm.ascent + chipPadV * 2;
        float chipLeft  = right - chipW;
        float chipTop   = top + (host.pollHeaderRowH - chipH) / 2f;
        host.pollOptionBgPaint.setColor(host.pollClosed ? MessageBubbleCanvasView.POLL_CHIP_CLOSED_BG : MessageBubbleCanvasView.POLL_CHIP_NEUTRAL_BG);
        RectF chipRect = this.chipRect;
        chipRect.set(chipLeft, chipTop, right, chipTop + chipH);
        float chipR = MessageBubbleCanvasView.POLL_CHIP_CORNER_DP * density;
        canvas.drawRoundRect(chipRect, chipR, chipR, host.pollOptionBgPaint);
        float chipBaseline = chipTop + chipH / 2f - (cfm.ascent + cfm.descent) / 2f;
        canvas.drawText(chipText, chipLeft + chipPadH, chipBaseline, host.pollChipPaint);

        // ── Question ────────────────────────────────────────────────────────
        float qTop = top + host.pollHeaderRowH + MessageBubbleCanvasView.POLL_QUESTION_GAP_DP * density;
        float qHeight = 0f;
        if (host.pollQuestionLayout != null) {
            qHeight = host.pollQuestionLayout.getHeight();
            canvas.translate(left, qTop);
            host.pollQuestionLayout.draw(canvas);
            canvas.translate(-left, -qTop);   // v987: cheaper than save/restore
        }

        // ── Subtitle ─────────────────────────────────────────────────────────
        float subTop  = qTop + qHeight + MessageBubbleCanvasView.POLL_SUBTITLE_GAP_DP * density;
        Paint.FontMetrics sfm = host.pollSubtitleFmScratch;
        canvas.drawText(host.pollSubtitleText, left, subTop - sfm.ascent, host.pollSubtitlePaint);

        // ── Option TEXT only (rows/fill/pct are in the dynamic node) ─────────
        final float optPadH   = MessageBubbleCanvasView.POLL_OPTION_PAD_H_DP * density;
        final float optIconSz = MessageBubbleCanvasView.POLL_OPTION_ICON_SIZE_DP * density;
        final float optIconMar = MessageBubbleCanvasView.POLL_OPTION_ICON_MARGIN_DP * density;
        final float optGap    = MessageBubbleCanvasView.POLL_OPTION_GAP_DP * density;
        final float tx = left + optPadH + optIconSz + optIconMar;
        final int n = host.pollOptions.length;
        final float[] rowHs = host.pollRowH;
        final StaticLayout[] lays = host.pollOptionLayouts;
        float rowTop = top + host.pollRowsTopRel;
        for (int i = 0; i < n; i++) {
            final float rowH = rowHs[i];                 // v989: precomputed in onMeasure (was recomputed per record)
            final StaticLayout optLayout = (i < lays.length) ? lays[i] : null;
            if (optLayout != null) {
                float txtTop = rowTop + (rowH - optLayout.getHeight()) / 2f;
                canvas.translate(tx, txtTop);
                optLayout.draw(canvas);
                canvas.translate(-tx, -txtTop);          // v987: no save/restore
            }
            rowTop += rowH + optGap;
        }
    }

    // ═════════════════════════════ DYNAMIC ════════════════════════════════
    void drawDynamic(Canvas canvas) {
        geom();
        final float density = host.density;

        float optPadH  = MessageBubbleCanvasView.POLL_OPTION_PAD_H_DP * density;
        float optCorner = MessageBubbleCanvasView.POLL_OPTION_CORNER_DP * density;
        float optIconSz = MessageBubbleCanvasView.POLL_OPTION_ICON_SIZE_DP * density;
        float optGap   = MessageBubbleCanvasView.POLL_OPTION_GAP_DP * density;
        float innerW   = right - left;

        float rowTop = top + host.pollRowsTopRel;
        final int n = host.pollOptions.length;

        // One RectF per option, mutated in place (grown/shrunk only when the option count changes).
        while (host.pollOptionRects.size() < n) host.pollOptionRects.add(new RectF());
        while (host.pollOptionRects.size() > n) host.pollOptionRects.remove(host.pollOptionRects.size() - 1);

        final Paint.FontMetrics pfm = host.pollOptionPctFmScratch;
        final float[] rowHs = host.pollRowH;
        final int total = host.pollTotal;
        final int[] counts = host.pollCounts;
        final boolean[] myVotes = host.pollMyVote;
        final boolean[] leaders = host.pollIsLeader;
        final float[] fills = host.pollFillWidths;

        for (int i = 0; i < n; i++) {
            final float rowH = rowHs[i];
            RectF rowRect = host.pollOptionRects.get(i);
            rowRect.set(left, rowTop, right, rowTop + rowH);

            boolean isMyVote = (i < myVotes.length) && myVotes[i];
            boolean isLeader = (i < leaders.length) && leaders[i];

            final int cnt = (i < counts.length) ? counts[i] : 0;
            final float fillW = total > 0 ? innerW * Math.min(1f, cnt * 1f / total) : 0f;
            if (i < fills.length) fills[i] = fillW;

            // Option background
            host.pollOptionBgPaint.setColor(isMyVote ? MessageBubbleCanvasView.POLL_OPTION_VOTED_BG : MessageBubbleCanvasView.POLL_OPTION_BG);
            canvas.drawRoundRect(rowRect, optCorner, optCorner, host.pollOptionBgPaint);

            // Fill bar (progress)
            if (fillW > 0f) {
                int fillColor = isLeader ? MessageBubbleCanvasView.POLL_OPTION_FILL_LEADER
                        : (isMyVote ? MessageBubbleCanvasView.POLL_OPTION_FILL_COLOR : MessageBubbleCanvasView.POLL_OPTION_FILL_NEUTRAL);
                host.pollFillPaint.setColor(fillColor);
                // v987: rect clip on the fill width + the row's own round rect (no AA path clip).
                if (fillW >= rowRect.width() - 0.5f) {
                    canvas.drawRoundRect(rowRect, optCorner, optCorner, host.pollFillPaint);
                } else {
                    canvas.save();
                    canvas.clipRect(left, rowTop, left + fillW, rowTop + rowH);
                    canvas.drawRoundRect(rowRect, optCorner, optCorner, host.pollFillPaint);
                    canvas.restore();
                }
            }

            // Stroke — leader gets gold, my vote overrides with green
            if (isMyVote) {
                host.pollStrokePaint.setColor(MessageBubbleCanvasView.POLL_VOTED_STROKE_COLOR);
            } else if (isLeader) {
                host.pollStrokePaint.setColor(MessageBubbleCanvasView.POLL_LEADER_STROKE_COLOR);
            } else {
                host.pollStrokePaint.setColor(MessageBubbleCanvasView.POLL_STROKE_COLOR);
            }
            canvas.drawRoundRect(rowRect, optCorner, optCorner, host.pollStrokePaint);

            // Radio / check icon
            float iconCx = left + optPadH + optIconSz / 2f;
            float iconCy = rowTop + rowH / 2f;
            host.pollOptionBgPaint.setColor(isMyVote ? MessageBubbleCanvasView.POLL_VOTED_STROKE_COLOR : MessageBubbleCanvasView.POLL_STROKE_COLOR);
            if (isMyVote) {
                canvas.drawCircle(iconCx, iconCy, optIconSz / 2f * 0.85f, host.pollOptionBgPaint);
                host.pollOptionBgPaint.setColor(MessageBubbleCanvasView.POLL_OPTION_VOTED_BG);
                canvas.drawCircle(iconCx, iconCy, optIconSz / 2f * 0.45f, host.pollOptionBgPaint);
            } else {
                host.pollStrokePaint.setColor(MessageBubbleCanvasView.POLL_STROKE_COLOR);
                canvas.drawCircle(iconCx, iconCy, optIconSz / 2f * 0.85f, host.pollStrokePaint);
            }

            // Percentage label (v987: no per-record String alloc)
            int pct = total > 0 ? Math.min(100, Math.round(cnt * 100f / total)) : 0;
            float pctBaseline = rowTop + rowH / 2f - (pfm.ascent + pfm.descent) / 2f;
            canvas.drawText(MessageBubbleCanvasView.POLL_PCT_STRINGS[pct], right - optPadH, pctBaseline, host.pollOptionPctPaint);

            rowTop += rowH + optGap;
        }

        // ── Votes footer ─────────────────────────────────────────────────────
        rowTop -= optGap; // remove last gap
        float footerGap = MessageBubbleCanvasView.POLL_FOOTER_GAP_DP * density;
        String footerStr = host.pollFooterText;
        Paint.FontMetrics ffm = host.pollFooterFmScratch;
        float footerBaseline = rowTop + footerGap + (-ffm.ascent);
        canvas.drawText(footerStr, left, footerBaseline, host.pollFooterPaint);
        // Voter avatars (group, non-anonymous): geometry only here; drawn live from the overlay layer.
        host.layoutPollVoters(right, footerBaseline + (ffm.ascent + ffm.descent) / 2f);
        if (host.pollFooterTappable && host.pollVotersRect.isEmpty()) {
            // 1:1: no avatar strip, the footer text itself is the tap target.
            host.pollVotersRect.set(left, footerBaseline + ffm.ascent,
                    left + host.pollFooterPaint.measureText(footerStr), footerBaseline + ffm.descent);
        }
    }
}
