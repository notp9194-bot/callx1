package com.callx.app.conversation.canvas;

import android.graphics.Canvas;
import android.graphics.Paint;

/**
 * Draws the link-preview card computed in onMeasure — rounded card
 * background (same #33000000/#22000000 sent/received treatment as the
 * reply-preview strip), an optional top thumbnail band (centerCrop
 * bitmap, or a plain placeholder box while it's still loading), then the
 * domain row and bold title underneath. Card tap handling lives in
 * onTouchEvent (linkCardRect hit-test) on the host.
 *
 * Moved verbatim out of MessageBubbleCanvasView (feature-based file
 * split, no behavior change) — bind/measure/touch logic for the link
 * preview stays on the host view; this class only owns the draw() call.
 */
final class LinkPreviewRenderer {

    private final MessageBubbleCanvasView host;

    LinkPreviewRenderer(MessageBubbleCanvasView host) {
        this.host = host;
    }

    // PERF: reused across every draw() instead of the no-arg
    // paint.getFontMetrics(), which allocates a new FontMetrics object
    // every call — same GC-pressure-at-60fps class of bug already fixed
    // for the reactions badge / audio waveform.
    private final Paint.FontMetrics domainFm = new Paint.FontMetrics();
    // PERF (v1300): uppercase domain cached, was a new String every draw/re-record.
    private String lastDomainRaw;
    private String domainUpper = "";

    // PERF (v1299): no canvas.clipPath(). The thumb band is filled with a cached top-rounded Path
    // (BitmapShader / placeholder paint, AA) so there is no per-frame clip/stencil + save/restore.
    // Rebuilt only when linkThumbRect's bounds or the corner radius change.
    private final android.graphics.Path thumbPath = new android.graphics.Path();
    private final float[] thumbRadii = new float[8];
    private float lastClipLeft = Float.NaN, lastClipTop, lastClipRight, lastClipBottom, lastClipR;

    private void ensureThumbPath(float r) {
        android.graphics.RectF rect = host.linkThumbRect;
        if (rect.left == lastClipLeft && rect.top == lastClipTop && rect.right == lastClipRight
                && rect.bottom == lastClipBottom && r == lastClipR) {
            return;
        }
        thumbRadii[0] = r; thumbRadii[1] = r; thumbRadii[2] = r; thumbRadii[3] = r;
        thumbPath.rewind();
        thumbPath.addRoundRect(rect, thumbRadii, android.graphics.Path.Direction.CW);
        lastClipLeft = rect.left;
        lastClipTop = rect.top;
        lastClipRight = rect.right;
        lastClipBottom = rect.bottom;
        lastClipR = r;
    }

    // PERF: cached thumb BitmapShader — was `new BitmapShader(...)` on
    // every single draw() while a decoded thumb is showing. Same pattern as
    // MediaGroupRenderer's cellShaders: rebuilt only when the bitmap
    // reference or its scale/translate actually changed since the last draw.
    private android.graphics.BitmapShader thumbShader;
    private android.graphics.Bitmap lastThumbBitmap;
    private float lastThumbScale = Float.NaN, lastThumbDx, lastThumbDy;

    void draw(Canvas canvas) {
        host.applyLinkColors();
        if (host.linkModern()) {
            drawCompact(canvas);
            return;
        }
        float r = MessageBubbleCanvasView.LINK_PREVIEW_CORNER_DP * host.density;
        canvas.drawRoundRect(host.linkCardRect, r, r, host.linkCardBgPaint);

        float textLeft = host.linkCardRect.left + MessageBubbleCanvasView.LINK_PREVIEW_PAD_H_DP * host.density;
        float textRight = host.linkCardRect.right - MessageBubbleCanvasView.LINK_PREVIEW_PAD_H_DP * host.density;
        float cursorY;

        if (host.linkHasThumb) {
            if (host.linkThumbBitmap != null) {
                // Rounded-top-corner centerCrop, same BitmapShader technique
                // drawMedia() uses for the single-image bubble — clipped to
                // the card's own round-rect so only the top two corners
                // actually round (bottom corners are covered by the text
                // column below, so a full round-rect clip reads correctly).
                float scale = Math.max(host.linkThumbRect.width() / host.linkThumbBitmap.getWidth(),
                        host.linkThumbRect.height() / host.linkThumbBitmap.getHeight());
                float dx = host.linkThumbRect.left - (host.linkThumbBitmap.getWidth() * scale - host.linkThumbRect.width()) / 2f;
                float dy = host.linkThumbRect.top - (host.linkThumbBitmap.getHeight() * scale - host.linkThumbRect.height()) / 2f;

                if (thumbShader == null || lastThumbBitmap != host.linkThumbBitmap
                        || scale != lastThumbScale || dx != lastThumbDx || dy != lastThumbDy) {
                    host.linkThumbShaderMatrix.reset();
                    host.linkThumbShaderMatrix.setScale(scale, scale);
                    host.linkThumbShaderMatrix.postTranslate(dx, dy);
                    thumbShader = new android.graphics.BitmapShader(
                            host.linkThumbBitmap, android.graphics.Shader.TileMode.CLAMP, android.graphics.Shader.TileMode.CLAMP);
                    thumbShader.setLocalMatrix(host.linkThumbShaderMatrix);
                    lastThumbBitmap = host.linkThumbBitmap;
                    lastThumbScale = scale;
                    lastThumbDx = dx;
                    lastThumbDy = dy;
                }
                host.linkThumbPaint.setShader(thumbShader);
                ensureThumbPath(r);
                canvas.drawPath(thumbPath, host.linkThumbPaint);
            } else {
                // Not decoded yet — plain placeholder band, same rounded-top shape.
                ensureThumbPath(r);
                canvas.drawPath(thumbPath, host.linkThumbPlaceholderPaint);
            }
            if (host.linkIsVideo && (!host.linkLoading || host.linkThumbBitmap != null)) drawPlayButton(canvas);
            cursorY = host.linkThumbRect.bottom + MessageBubbleCanvasView.LINK_PREVIEW_PAD_TOP_DP * host.density;
        } else {
            cursorY = host.linkCardRect.top + MessageBubbleCanvasView.LINK_PREVIEW_PAD_TOP_DP * host.density;
        }

        if (!host.linkDomain.isEmpty()) {
            host.linkDomainPaint.getFontMetrics(domainFm);
            Paint.FontMetrics dfm = domainFm;
            float baselineY = cursorY - dfm.ascent;
            if (!host.linkDomain.equals(lastDomainRaw)) {
                lastDomainRaw = host.linkDomain;
                domainUpper = lastDomainRaw.toUpperCase(java.util.Locale.getDefault());
            }
            canvas.drawText(domainUpper, textLeft, baselineY, host.linkDomainPaint);
            cursorY = baselineY + dfm.descent + MessageBubbleCanvasView.LINK_PREVIEW_TITLE_GAP_DP * host.density;
        }

        if (host.linkTitleLayout == null) return;
        if (host.linkLoading) {
            drawSkeleton(canvas, textLeft, textRight, cursorY, r);
            return;
        }
        // Cached layouts are shared between sent/received rows: set the colour right before drawing.
        host.linkTitleLayout.getPaint().setColor(host.linkTitleColor);
        canvas.save();
        canvas.translate(textLeft, cursorY);
        host.linkTitleLayout.draw(canvas);
        canvas.restore();

        if (!host.linkDescLine.isEmpty()) {
            host.linkDescPaint.getFontMetrics(domainFm);
            float top = cursorY + host.linkTitleLayout.getHeight()
                    + MessageBubbleCanvasView.LINK_PREVIEW_TITLE_GAP_DP * host.density;
            canvas.drawText(host.linkDescLine, textLeft, top - domainFm.ascent, host.linkDescPaint);
        }
    }

    /** v37 compact card: 2:1 thumbnail, title, subtitle, badge + domain (time is drawn by the host's footer). */
    private void drawCompact(Canvas canvas) {
        final float d = host.density;
        host.ensureLinkCardPath();
        canvas.drawPath(host.linkCardPath, host.linkCardBgPaint);
        float y = host.linkCardRect.top;
        if (host.linkHasThumb) {
            ensureCompactThumbPath();
            final android.graphics.Bitmap bm = host.linkThumbBitmap;
            if (bm != null) {
                final android.graphics.RectF t = host.linkThumbRect;
                final float scale = Math.max(t.width() / bm.getWidth(), t.height() / bm.getHeight());
                final float dx = t.left - (bm.getWidth() * scale - t.width()) / 2f;
                final float dy = t.top - (bm.getHeight() * scale - t.height()) / 2f;
                if (thumbShader == null || lastThumbBitmap != bm || scale != lastThumbScale
                        || dx != lastThumbDx || dy != lastThumbDy) {
                    host.linkThumbShaderMatrix.reset();
                    host.linkThumbShaderMatrix.setScale(scale, scale);
                    host.linkThumbShaderMatrix.postTranslate(dx, dy);
                    thumbShader = new android.graphics.BitmapShader(bm,
                            android.graphics.Shader.TileMode.CLAMP, android.graphics.Shader.TileMode.CLAMP);
                    thumbShader.setLocalMatrix(host.linkThumbShaderMatrix);
                    lastThumbBitmap = bm;
                    lastThumbScale = scale;
                    lastThumbDx = dx;
                    lastThumbDy = dy;
                }
                host.linkThumbPaint.setShader(thumbShader);
                canvas.drawPath(compactThumbPath, host.linkThumbPaint);
            } else {
                canvas.drawPath(compactThumbPath, host.linkThumbPlaceholderPaint);
            }
            if (host.linkIsVideo && (!host.linkLoading || bm != null)) {
                final float cx = host.linkThumbRect.centerX(), cy = host.linkThumbRect.centerY();
                canvas.drawCircle(cx, cy, 17f * d, host.linkPlayFillPaint);
                canvas.drawCircle(cx, cy, 16.5f * d, host.linkPlayRingPaint);
                PlayGlyph.draw(canvas, cx, cy, 13.5f * d, host.groupPlayTrianglePaint);
            }
            y = host.linkThumbRect.bottom;
        }
        if (host.linkTitleLayout == null) return;
        final float left = host.linkCardRect.left + 9f * d;
        y += 8f * d;
        if (host.linkLoading) {
            drawSkeleton(canvas, left, host.linkCardRect.right - 9f * d, y, 4f * d);
        } else {
            host.linkTitleLayout.getPaint().setColor(host.linkTitleColor);
            canvas.save();
            canvas.translate(left, y);
            host.linkTitleLayout.draw(canvas);
            canvas.restore();
            if (!host.linkDescLine.isEmpty()) {
                host.linkDescPaint.getFontMetrics(domainFm);
                canvas.drawText(host.linkDescLine, left,
                        y + host.linkTitleLayout.getHeight() + 3f * d - domainFm.ascent, host.linkDescPaint);
            }
        }
        if (host.linkDomainLine.isEmpty()) return;
        // Domain row is anchored to the card bottom, level with the time.
        final float mid = host.linkCardRect.bottom - 13f * d;
        canvas.drawCircle(left + 7f * d, mid, 7f * d, host.linkBadgePaint);
        if (!host.linkDomain.equals(lastDomainRaw)) {
            lastDomainRaw = host.linkDomain;
            domainUpper = lastDomainRaw.substring(0, 1).toUpperCase(java.util.Locale.getDefault());
        }
        canvas.drawText(domainUpper, left + 7f * d, mid + 3.2f * d, host.linkBadgeTextPaint);
        canvas.drawText(host.linkDomainLine, left + 19f * d, host.linkCardRect.bottom - 9f * d, host.linkDomainPaint);
    }

    private final android.graphics.Path compactThumbPath = new android.graphics.Path();
    private final float[] compactRadii = new float[8];
    private final android.graphics.RectF compactRect = new android.graphics.RectF();

    private void ensureCompactThumbPath() {
        final float[] r = host.linkRadii;
        if (compactRect.equals(host.linkThumbRect) && compactRadii[0] == r[0] && compactRadii[2] == r[2]) return;
        compactRect.set(host.linkThumbRect);
        System.arraycopy(r, 0, compactRadii, 0, 4);   // top corners only
        compactThumbPath.rewind();
        compactThumbPath.addRoundRect(compactRect, compactRadii, android.graphics.Path.Direction.CW);
    }

    /** Same frosted disc + shared PlayGlyph (ic_play_rounded outline) as chat video bubbles. */
    private void drawPlayButton(Canvas canvas) {
        float cx = host.linkThumbRect.centerX(), cy = host.linkThumbRect.centerY();
        float radius = MessageBubbleCanvasView.SINGLE_VIDEO_PLAY_CIRCLE_DP * host.density / 2f;
        canvas.drawCircle(cx, cy, radius, host.groupPlayCirclePaint);
        canvas.drawCircle(cx, cy, radius - host.groupPlayRingPaint.getStrokeWidth() / 2f, host.groupPlayRingPaint);
        float tri = MessageBubbleCanvasView.SINGLE_VIDEO_PLAY_TRIANGLE_DP * host.density / 2f;
        PlayGlyph.draw(canvas, cx, cy, tri * 1.6f, host.groupPlayTrianglePaint);
    }

    /** Static placeholder bars (no shimmer animation = zero per-frame cost). */
    private void drawSkeleton(Canvas canvas, float left, float right, float top, float radius) {
        float line = host.linkTitleLayout.getHeight() / 2f;
        float barH = 9f * host.density;
        float inset = (line - barH) / 2f;
        float w = right - left;
        drawBar(canvas, left, top + inset, w, barH, radius);
        drawBar(canvas, left, top + line + inset, w * 0.6f, barH, radius);
        if (host.linkIsVideo) {
            drawBar(canvas, left, top + line * 2 + 3f * host.density, w * 0.35f, barH, radius);
        }
    }

    private void drawBar(Canvas canvas, float x, float y, float w, float h, float radius) {
        canvas.drawRoundRect(x, y, x + w, y + h, radius, radius, host.linkThumbPlaceholderPaint);
    }
}
