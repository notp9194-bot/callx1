package com.callx.app.conversation.canvas;

import android.graphics.Canvas;
import android.graphics.Paint;

/**
 * Draws one of the 3 view-once bubble variants — mirrors
 * item_view_once_bubble.xml / item_view_once_sent_waiting.xml /
 * item_view_once_expired.xml: a rounded solid-colour card (own colour per
 * state, drawn directly instead of via bubbleDrawable), an icon glyph
 * beside a label(+sublabel) column, and a small bottom-end timestamp.
 *
 * Moved verbatim out of MessageBubbleCanvasView (feature-based file split,
 * no behavior change) — bind/measure/touch logic for the view-once bubble
 * stays on the host view; this class only owns the draw() call.
 *
 * v1373 PERF: FontMetrics (JNI) and glyph widths are cached per paint TEXT SIZE — a draw only pays a
 * getTextSize() compare instead of 4x getFontMetrics + measureText; the host switches paint sizes per
 * variant at measure time, so keying on the live size keeps this correct whatever state the paint is in.
 * The opened-at line uses its own paint (no more save/restore of the shared sublabel paint).
 */
final class ViewOnceRenderer {

    private final MessageBubbleCanvasView host;

    ViewOnceRenderer(MessageBubbleCanvasView host) {
        this.host = host;
    }

    /** FontMetrics cache keyed on the paint's current text size. */
    private static final class Fm {
        private final Paint.FontMetrics scratch = new Paint.FontMetrics();
        private float size = Float.NaN;
        float ascent, descent;

        void load(Paint p) {
            final float s = p.getTextSize();
            if (s != size) {
                p.getFontMetrics(scratch);
                ascent = scratch.ascent;
                descent = scratch.descent;
                size = s;
            }
        }
        float height() { return descent - ascent; }
    }

    private final Fm iconFm = new Fm();
    private final Fm labelFm = new Fm();
    private final Fm sublabelFm = new Fm();
    private final Fm timeFm = new Fm();
    private final Fm openedAtFm = new Fm();

    // glyph widths, keyed on icon-paint text size
    private float lockW, lockWSize = Float.NaN;
    private float eyeW, eyeWSize = Float.NaN;

    // dedicated opened-at paint (size/colour fixed per density)
    private final Paint openedAtPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private float openedAtDensity = -1f;

    private float glyphWidth(String glyph, boolean eye) {
        final float s = host.viewOnceIconPaint.getTextSize();
        if (eye) {
            if (s != eyeWSize) { eyeW = host.viewOnceIconPaint.measureText(glyph); eyeWSize = s; }
            return eyeW;
        }
        if (s != lockWSize) { lockW = host.viewOnceIconPaint.measureText(glyph); lockWSize = s; }
        return lockW;
    }

    void draw(Canvas canvas) {
        float r = MessageBubbleCanvasView.VO_CORNER_RADIUS_DP * host.density;
        int bg;
        float pad;
        switch (host.viewOnceVariant) {
            case MessageBubbleCanvasView.VIEW_ONCE_WAITING:
                bg = MessageBubbleCanvasView.VO_COLOR_WAITING;
                pad = MessageBubbleCanvasView.VO_PAD_WAITING_DP * host.density;
                break;
            case MessageBubbleCanvasView.VIEW_ONCE_EXPIRED:
                bg = MessageBubbleCanvasView.VO_COLOR_EXPIRED;
                pad = MessageBubbleCanvasView.VO_PAD_EXPIRED_DP * host.density;
                break;
            default:
                bg = MessageBubbleCanvasView.VO_COLOR_RECEIVED;
                pad = MessageBubbleCanvasView.VO_PAD_RECEIVED_DP * host.density;
                break;
        }
        host.viewOnceBgPaint.setColor(bg);
        canvas.drawRoundRect(host.viewOnceCardRect, r, r, host.viewOnceBgPaint);

        float left = host.viewOnceCardRect.left + pad;
        float right = host.viewOnceCardRect.right - pad;
        float top = host.viewOnceCardRect.top + pad;

        iconFm.load(host.viewOnceIconPaint);
        float iconH = iconFm.height();

        if (host.viewOnceVariant == MessageBubbleCanvasView.VIEW_ONCE_RECEIVED) {
            labelFm.load(host.viewOnceLabelPaint);
            sublabelFm.load(host.viewOnceSublabelPaint);
            float labelH = labelFm.height();
            float sublabelH = sublabelFm.height();
            float textColH = labelH + MessageBubbleCanvasView.VO_LABEL_SUBLABEL_GAP_DP * host.density + sublabelH;
            float rowH = Math.max(iconH, textColH);
            float rowCenterY = top + rowH / 2f;

            canvas.drawText(MessageBubbleCanvasView.VO_LOCK_GLYPH, left, rowCenterY - (iconFm.ascent + iconFm.descent) / 2f, host.viewOnceIconPaint);
            float textX = left + glyphWidth(MessageBubbleCanvasView.VO_LOCK_GLYPH, false) + MessageBubbleCanvasView.VO_ICON_TEXT_GAP_DP * host.density;
            float blockTop = rowCenterY - textColH / 2f;
            canvas.drawText(MessageBubbleCanvasView.VO_LABEL_TEXT, textX, blockTop - labelFm.ascent, host.viewOnceLabelPaint);
            if (!host.viewOnceSublabel.isEmpty()) {
                canvas.drawText(host.viewOnceSublabel, textX, blockTop + labelH + MessageBubbleCanvasView.VO_LABEL_SUBLABEL_GAP_DP * host.density - sublabelFm.ascent,
                        host.viewOnceSublabelPaint);
            }
        } else if (host.viewOnceVariant == MessageBubbleCanvasView.VIEW_ONCE_WAITING) {
            labelFm.load(host.viewOnceLabelPaint);
            float labelH = labelFm.height();
            float rowH = Math.max(iconH, labelH);
            float rowCenterY = top + rowH / 2f;
            canvas.drawText(MessageBubbleCanvasView.VO_LOCK_GLYPH, left, rowCenterY - (iconFm.ascent + iconFm.descent) / 2f, host.viewOnceIconPaint);
            float textX = left + glyphWidth(MessageBubbleCanvasView.VO_LOCK_GLYPH, false) + MessageBubbleCanvasView.VO_ICON_TEXT_GAP_DP * host.density;
            canvas.drawText(MessageBubbleCanvasView.VO_WAITING_LABEL_TEXT, textX, rowCenterY - (labelFm.ascent + labelFm.descent) / 2f, host.viewOnceLabelPaint);
        } else { // VIEW_ONCE_EXPIRED
            labelFm.load(host.viewOnceLabelPaint);
            float labelH = labelFm.height();
            float rowH = Math.max(iconH, labelH);
            float rowCenterY = top + rowH / 2f;
            canvas.drawText(MessageBubbleCanvasView.VO_EYE_GLYPH, left, rowCenterY - (iconFm.ascent + iconFm.descent) / 2f, host.viewOnceIconPaint);
            float textX = left + glyphWidth(MessageBubbleCanvasView.VO_EYE_GLYPH, true) + MessageBubbleCanvasView.VO_ICON_TEXT_GAP_DP * host.density;
            canvas.drawText(host.viewOnceExpiredLabel, textX, rowCenterY - (labelFm.ascent + labelFm.descent) / 2f, host.viewOnceLabelPaint);

            if (host.viewOnceShowOpenedAt && !host.viewOnceOpenedAtText.isEmpty()) {
                if (openedAtDensity != host.density) {
                    openedAtPaint.setTextSize(MessageBubbleCanvasView.VO_OPENED_AT_SP * host.density);
                    openedAtPaint.setColor(MessageBubbleCanvasView.VO_OPENED_AT_COLOR);
                    openedAtPaint.setTypeface(host.viewOnceSublabelPaint.getTypeface());
                    openedAtDensity = host.density;
                }
                openedAtFm.load(openedAtPaint);
                float openedAtTop = top + rowH + MessageBubbleCanvasView.VO_OPENED_AT_GAP_DP * host.density;
                canvas.drawText(host.viewOnceOpenedAtText, textX, openedAtTop - openedAtFm.ascent, openedAtPaint);
            }
        }

        timeFm.load(host.viewOnceTimePaint);
        float timeBaselineY = host.viewOnceCardRect.bottom - host.footerBottomGapPx;
        canvas.drawText(host.footerTimeText, right, timeBaselineY, host.viewOnceTimePaint);
    }
}
