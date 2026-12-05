package com.callx.app.conversation.canvas;

import android.graphics.Bitmap;
import android.graphics.BitmapShader;
import android.graphics.Canvas;
import android.graphics.LinearGradient;
import android.graphics.Path;
import android.graphics.RectF;
import android.graphics.Shader;
import android.text.TextUtils;

/**
 * Draws the media-group (album grid) slot: per-cell centerCrop bitmap (or
 * placeholder), per-video play-glyph + duration badge, per-item caption
 * strip, "+N" overflow overlay, per-cell/master download gates, group
 * caption or captionless timestamp/tick pill.
 *
 * Moved verbatim out of MessageBubbleCanvasView (feature-based file
 * split, no behavior change) — bind/measure/touch logic for the media
 * group stays on the host view; this class only owns the draw() call.
 *
 * PERF: this instance is created once per MessageBubbleCanvasView and
 * reused across every rebind while the view is recycled, so per-cell
 * BitmapShaders/gradients and scratch RectF/Path objects below are cached
 * as fields and only rebuilt when the underlying bitmap or geometry they
 * depend on actually changes — not on every draw() during scroll.
 */
final class MediaGroupRenderer {

    // Localized "Download N photos" — rebuilt only when the count changes, not every draw.
    private String cachedGateLabel;
    private int cachedGateLabelCount = -1;
    private String cachedGateLabelSize;

    // v1056: play triangle built ONCE around (0,0) for the current radius and stamped per cell with a translate
    // (was Path.reset() + moveTo + 2x lineTo + close on every video cell, every re-record). Own Path: the host's
    // groupPlayTrianglePath is shared with MediaRenderer's single-video glyph.
    private final android.graphics.Path playTriPath = new android.graphics.Path();
    private float playTriR = -1f;
    // v1056: "+N" overflow label — string rebuilt only when N changes.
    private String moreLabel;
    private int moreLabelCount = -1;

    private final MessageBubbleCanvasView host;

    MediaGroupRenderer(MessageBubbleCanvasView host) {
        this.host = host;
    }

    // ── Per-cell BitmapShader cache ─────────────────────────────────────────
    // One slot per possible grid cell (GROUP_MAX_VISIBLE). A shader is only
    // rebuilt when the cell's bitmap reference or its scale/translate
    // (derived from the cell rect) actually changed since the last draw —
    // otherwise the previously-built shader is reused as-is.
    private final BitmapShader[] cellShaders = new BitmapShader[MessageBubbleCanvasView.GROUP_MAX_VISIBLE];
    private final Bitmap[] cellShaderBitmaps = new Bitmap[MessageBubbleCanvasView.GROUP_MAX_VISIBLE];
    private final float[] cellShaderScale = new float[MessageBubbleCanvasView.GROUP_MAX_VISIBLE];
    private final float[] cellShaderDx = new float[MessageBubbleCanvasView.GROUP_MAX_VISIBLE];
    private final float[] cellShaderDy = new float[MessageBubbleCanvasView.GROUP_MAX_VISIBLE];

    // ── Other pooled scratch objects (avoid per-draw() `new RectF()`/`new
    // LinearGradient()` for the duration badge + caption-strip scrims) ─────
    private final RectF durBgRect = new RectF();

    // Per-cell caption-strip gradient cache (mirrors the BitmapShader cache
    // above): only rebuilt when the strip's top/bottom Y actually changes.
    private final LinearGradient[] itemCaptionGradients = new LinearGradient[MessageBubbleCanvasView.GROUP_MAX_VISIBLE];
    private final float[] itemCaptionGradientTop = new float[MessageBubbleCanvasView.GROUP_MAX_VISIBLE];
    private final float[] itemCaptionGradientBottom = new float[MessageBubbleCanvasView.GROUP_MAX_VISIBLE];

    // ── Ellipsize cache — per-cell file/audio label and per-item caption
    // only actually change on rebind, but the old code ran
    // TextUtils.ellipsize() on every single draw() during scroll, for every
    // visible cell. Cache the result per cell index and only recompute when
    // that cell's raw text or available width changes.
    private final String[] cellLabelRaw = new String[MessageBubbleCanvasView.GROUP_MAX_VISIBLE];
    private final float[] cellLabelMaxW = new float[MessageBubbleCanvasView.GROUP_MAX_VISIBLE];
    private final CharSequence[] cellLabelDisplay = new CharSequence[MessageBubbleCanvasView.GROUP_MAX_VISIBLE];
    private final String[] cellCaptionRaw = new String[MessageBubbleCanvasView.GROUP_MAX_VISIBLE];
    private final float[] cellCaptionMaxW = new float[MessageBubbleCanvasView.GROUP_MAX_VISIBLE];
    private final CharSequence[] cellCaptionDisplay = new CharSequence[MessageBubbleCanvasView.GROUP_MAX_VISIBLE];

    void draw(Canvas canvas, float vPad) {
        draw(canvas, vPad, false);
    }

    /**
     * @param spinnerHandledSeparately when true, skips drawing any cell's
     *        LIVE indeterminate spinner ring (progress < 0) inline — the
     *        dim overlay + badge circle behind it are still drawn (static),
     *        only the moving arc is left out. Caller is then responsible for
     *        calling drawIndeterminateSpinnersOnly() on top, every frame,
     *        while recording this into a cached Picture/RenderNode — see
     *        MessageBubbleCanvasView#drawMediaGroupWithOptionalCache().
     *        Determinate cells (progress >= 0) are unaffected — they only
     *        change on real progress events, not every frame, so there's no
     *        repeated-redraw problem for those to solve.
     */
    void draw(Canvas canvas, float vPad, boolean spinnerHandledSeparately) {
        float cellR = MessageBubbleCanvasView.GROUP_CORNER_R * host.density;
        for (int i = 0; i < host.groupVisibleCount; i++) {
            RectF rect = host.groupRects[i];
            boolean isLastOverlay = (i == host.groupVisibleCount - 1) && host.groupRemaining > 0;
            GridItem item = i < host.groupItems.size() ? host.groupItems.get(i) : null;
            Bitmap bmp = host.groupBitmaps[i];
            boolean isAudioOrFileCell = item != null && (item.isAudio || item.isFile);

            if (isAudioOrFileCell) {
                // Audio/file cell — no thumbnail bitmap is ever requested for
                // these (see MessagePagingAdapter's per-cell Glide-load loop),
                // so just draw the dark placeholder + glyph + filename/duration
                // label, mirroring MediaGroupLayoutHelper.buildCell()'s
                // isAudio||isFile branch (icon ImageView + centered TextView).
                canvas.drawRoundRect(rect, cellR, cellR, host.groupFileCellBgPaint);
                drawFileOrAudioGlyph(canvas, rect, item.isAudio);

                String label = (item.label != null && !item.label.isEmpty())
                        ? item.label : (item.isAudio ? "Audio" : "File");
                float maxTextW = rect.width() - 4 * host.density;
                CharSequence ellipsized;
                if (cellLabelDisplay[i] != null && label.equals(cellLabelRaw[i]) && maxTextW == cellLabelMaxW[i]) {
                    ellipsized = cellLabelDisplay[i];
                } else {
                    ellipsized = TextUtils.ellipsize(
                            label, host.groupFileLabelPaint, maxTextW, TextUtils.TruncateAt.MIDDLE);
                    cellLabelRaw[i] = label;
                    cellLabelMaxW[i] = maxTextW;
                    cellLabelDisplay[i] = ellipsized;
                }
                float baseline = rect.bottom - 4 * host.density - host.groupFileLabelPaint.descent();
                canvas.drawText(ellipsized, 0, ellipsized.length(), rect.centerX(), baseline, host.groupFileLabelPaint);
            } else if (bmp != null) {
                float scale = Math.max(rect.width() / bmp.getWidth(), rect.height() / bmp.getHeight());
                float dx = rect.left - (bmp.getWidth() * scale - rect.width()) / 2f;
                float dy = rect.top - (bmp.getHeight() * scale - rect.height()) / 2f;

                BitmapShader shader = cellShaders[i];
                boolean needsRebuild = shader == null
                        || cellShaderBitmaps[i] != bmp
                        || cellShaderScale[i] != scale
                        || cellShaderDx[i] != dx
                        || cellShaderDy[i] != dy;
                if (needsRebuild) {
                    shader = new BitmapShader(bmp, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP);
                    host.groupShaderMatrix.reset();
                    host.groupShaderMatrix.setScale(scale, scale);
                    host.groupShaderMatrix.postTranslate(dx, dy);
                    shader.setLocalMatrix(host.groupShaderMatrix);
                    cellShaders[i] = shader;
                    cellShaderBitmaps[i] = bmp;
                    cellShaderScale[i] = scale;
                    cellShaderDx[i] = dx;
                    cellShaderDy[i] = dy;
                }
                host.groupBitmapPaint.setShader(shader);
                canvas.drawRoundRect(rect, cellR, cellR, host.groupBitmapPaint);
            } else {
                canvas.drawRoundRect(rect, cellR, cellR, host.groupCellBgPaint);
                // Bitmap for this cell was cleared (e.g. recycled bind) —
                // drop the stale shader cache so a later bitmap always
                // triggers a fresh build rather than comparing against a
                // now-irrelevant previous reference.
                cellShaders[i] = null;
                cellShaderBitmaps[i] = null;
            }

            // v39: same hairline "glass card" edge single-media bubbles get
            // (MediaRenderer's mediaBorderPaint pass) — traced on top of the
            // bitmap/placeholder/file-cell fill for every grid cell, using
            // the light/dark-aware groupCellBorderPaint resolved per-bind
            // in bindMediaGroup().
            canvas.drawRoundRect(rect, cellR, cellR, host.groupCellBorderPaint);

            if (item != null && item.isVideo && !isLastOverlay) {
                float cx = rect.centerX(), cy = rect.centerY();
                float circleR = (MessageBubbleCanvasView.GROUP_PLAY_CIRCLE_DP * host.density) / 2f;
                canvas.drawCircle(cx, cy, circleR, host.groupPlayCirclePaint);
                canvas.drawCircle(cx, cy, circleR - host.groupPlayRingPaint.getStrokeWidth() / 2f, host.groupPlayRingPaint);

                float triR = (MessageBubbleCanvasView.GROUP_PLAY_TRIANGLE_DP * host.density) / 2f;
                if (playTriR != triR) {
                    playTriPath.reset();
                    playTriPath.moveTo(-triR * 0.5f, -triR * 0.8f);
                    playTriPath.lineTo(-triR * 0.5f, triR * 0.8f);
                    playTriPath.lineTo(triR * 0.9f, 0f);
                    playTriPath.close();
                    playTriR = triR;
                }
                canvas.save();
                canvas.translate(cx, cy);
                canvas.drawPath(playTriPath, host.groupPlayTrianglePaint);
                canvas.restore();

                boolean hasItemCaption = item.caption != null && !item.caption.isEmpty();
                if (item.duration != null && !item.duration.isEmpty()) {
                    float durPadH = 5 * host.density, durPadV = 2 * host.density;
                    float textW = host.groupDurationTextPaint.measureText(item.duration);
                    float textH = host.groupDurationTextPaint.descent() - host.groupDurationTextPaint.ascent();
                    if (hasItemCaption) {
                        // Duration moves to the top-end corner so it doesn't
                        // collide with the caption strip pinned to the bottom
                        // (same conflict-avoidance MediaGroupLayoutHelper uses).
                        float right = rect.right - 4 * host.density;
                        float top = rect.top + 4 * host.density;
                        durBgRect.set(right - textW - durPadH * 2, top, right, top + textH + durPadV * 2);
                    } else {
                        float left = rect.left + 4 * host.density;
                        float bottom = rect.bottom - 4 * host.density;
                        durBgRect.set(left, bottom - textH - durPadV * 2, left + textW + durPadH * 2, bottom);
                    }
                    float durR = MessageBubbleCanvasView.GROUP_DURATION_CORNER_DP * host.density;
                    canvas.drawRoundRect(durBgRect, durR, durR, host.groupDurationBgPaint);
                    canvas.drawRoundRect(durBgRect, durR, durR, host.groupDurationBorderPaint);
                    float textBaseline = hasItemCaption
                            ? durBgRect.top + durPadV - host.groupDurationTextPaint.ascent()
                            : durBgRect.bottom - durPadV - host.groupDurationTextPaint.descent();
                    canvas.drawText(item.duration, durBgRect.left + durPadH, textBaseline, host.groupDurationTextPaint);
                }
            }

            // Per-item caption: small gradient strip + single-line ellipsized
            // text pinned to this cell's bottom edge — mirrors
            // MediaGroupLayoutHelper's per-item caption exactly, just Canvas-
            // drawn. Skipped on the "+N" overflow cell (nothing legible fits
            // under the dark overlay+count already covering it).
            if (item != null && !isLastOverlay && item.caption != null && !item.caption.isEmpty()) {
                float stripH = MessageBubbleCanvasView.GROUP_ITEM_CAPTION_STRIP_H_DP * host.density;
                float stripTop = rect.bottom - stripH;

                LinearGradient grad = itemCaptionGradients[i];
                if (grad == null || itemCaptionGradientTop[i] != stripTop || itemCaptionGradientBottom[i] != rect.bottom) {
                    grad = new LinearGradient(
                            0, stripTop, 0, rect.bottom, 0x00000000, 0x99000000, Shader.TileMode.CLAMP);
                    itemCaptionGradients[i] = grad;
                    itemCaptionGradientTop[i] = stripTop;
                    itemCaptionGradientBottom[i] = rect.bottom;
                }
                host.groupItemCaptionScrimPaint.setShader(grad);
                canvas.drawRect(rect.left, stripTop, rect.right, rect.bottom, host.groupItemCaptionScrimPaint);

                float margin = MessageBubbleCanvasView.GROUP_ITEM_CAPTION_MARGIN_DP * host.density;
                float maxTextW = rect.width() - margin * 2;
                CharSequence ellipsized;
                if (cellCaptionDisplay[i] != null && item.caption.equals(cellCaptionRaw[i]) && maxTextW == cellCaptionMaxW[i]) {
                    ellipsized = cellCaptionDisplay[i];
                } else {
                    ellipsized = TextUtils.ellipsize(item.caption, host.groupItemCaptionPaint, maxTextW, TextUtils.TruncateAt.END);
                    cellCaptionRaw[i] = item.caption;
                    cellCaptionMaxW[i] = maxTextW;
                    cellCaptionDisplay[i] = ellipsized;
                }
                float baseline = rect.bottom - MessageBubbleCanvasView.GROUP_ITEM_CAPTION_BOTTOM_DP * host.density - host.groupItemCaptionPaint.descent();
                canvas.drawText(ellipsized, 0, ellipsized.length(), rect.left + margin, baseline, host.groupItemCaptionPaint);
            }

            if (isLastOverlay) {
                canvas.drawRoundRect(rect, cellR, cellR, host.groupMoreOverlayPaint);
                if (moreLabelCount != host.groupRemaining) {
                    moreLabelCount = host.groupRemaining;
                    moreLabel = "+" + moreLabelCount;
                }
                canvas.drawText(moreLabel, rect.centerX(),
                        rect.centerY() - (host.groupMoreTextPaint.ascent() + host.groupMoreTextPaint.descent()) / 2f,
                        host.groupMoreTextPaint);
            }

            // v854: per-cell download/upload badge (dim + circle + ring/icon) is drawn LIVE — drawCellBadgesLive().
        }

        if (host.groupGateActive) {
            // Master "Download N photos" pill — mirrors
            // MediaGroupLayoutHelper.addMasterDownloadOverlay(): a single
            // dim scrim over the whole grid with a centered pill, tap
            // anywhere in the grid to dismiss + start every pending cell.
            canvas.drawRect(host.groupContentRect, host.groupGateScrimPaint);

            if (cachedGateLabel == null || cachedGateLabelCount != host.groupGatePendingCount
                    || !java.util.Objects.equals(cachedGateLabelSize, host.groupGatePendingSizeText)) {
                cachedGateLabelCount = host.groupGatePendingCount;
                cachedGateLabelSize = host.groupGatePendingSizeText;
                android.content.res.Resources res = host.getContext().getResources();
                String base = res.getQuantityString(
                        com.callx.app.chat.R.plurals.media_group_download_photos,
                        cachedGateLabelCount, cachedGateLabelCount);
                cachedGateLabel = cachedGateLabelSize == null ? base
                        : res.getString(com.callx.app.chat.R.string.media_gate_label_with_size, base, cachedGateLabelSize);
            }
            String label = cachedGateLabel;
            float iconSize = MessageBubbleCanvasView.GROUP_GATE_PILL_ICON_DP * host.density;
            float iconGap = MessageBubbleCanvasView.GROUP_GATE_PILL_ICON_GAP_DP * host.density;
            float padH = MessageBubbleCanvasView.GROUP_GATE_PILL_PAD_H_DP * host.density;
            float padV = MessageBubbleCanvasView.GROUP_GATE_PILL_PAD_V_DP * host.density;
            float textW = host.groupGatePillTextPaint.measureText(label);
            float contentH = Math.max(iconSize, host.groupGatePillTextPaint.descent() - host.groupGatePillTextPaint.ascent());
            float pillW = padH * 2 + iconSize + iconGap + textW;
            float pillH = padV * 2 + contentH;
            float cx = host.groupContentRect.centerX(), cy = host.groupContentRect.centerY();
            host.groupGatePillRect.set(cx - pillW / 2f, cy - pillH / 2f, cx + pillW / 2f, cy + pillH / 2f);

            float pillR = MessageBubbleCanvasView.GROUP_GATE_PILL_CORNER_DP * host.density;
            canvas.drawRoundRect(host.groupGatePillRect, pillR, pillR, host.groupGatePillBgPaint);

            float iconCx = host.groupGatePillRect.left + padH + iconSize / 2f;
            float iconCy = host.groupGatePillRect.centerY();
            host.drawGateIcon(canvas, iconCx, iconCy, iconSize, host.groupGatePillIconPaint);

            float textBaselineY = host.groupGatePillRect.centerY()
                    - (host.groupGatePillTextPaint.ascent() + host.groupGatePillTextPaint.descent()) / 2f;
            canvas.drawText(label, iconCx + iconSize / 2f + iconGap, textBaselineY, host.groupGatePillTextPaint);
        }

        if (host.groupHasCaption && host.groupCaptionLayout != null) {
            // Telegram-style: caption is its own row BELOW the grid (never
            // an overlay/scrim on top of the images), followed by the same
            // timestamp+tick footer row a text bubble uses — mirrors
            // MediaRenderer's single-image caption path exactly.
            float captionTop = host.groupContentRect.bottom + MessageBubbleCanvasView.MEDIA_CAPTION_GAP_DP * host.density;
            canvas.save();
            // v1059: grid sits at the tight 2dp inset, caption/footer keep the normal text hPad.
            final float capLeft = host.bubbleRect.left
                    + MessageBubbleCanvasView.H_PADDING_DP * host.density;
            final float capRight = host.bubbleRect.right
                    - MessageBubbleCanvasView.H_PADDING_DP * host.density;
            canvas.translate(capLeft, captionTop);
            host.groupCaptionLayout.draw(canvas);
            canvas.restore();

            // ── Read-more / Read-less strip (long caption) ────────────
            if (host.hasLongText) {
                host.drawReadMoreStrip(canvas, capLeft,
                        captionTop + host.groupCaptionLayout.getHeight());
            } else {
                host.readMoreRect.setEmpty();
            }

            host.drawFooter(canvas, host.bubbleRect.bottom - vPad * 0.4f, capRight);
        } else {
            host.readMoreRect.setEmpty();
            // v853: the captionless time/tick pill is drawn LIVE from the overlay layer (drawPill()).
        }
    }

    /** v853: captionless album time/tick pill — called from the host's dynamic overlay layer. */
    void drawPill(Canvas canvas) {
        {
            // Translucent timestamp/tick pill overlaid
            // on the grid's bottom-right corner — same treatment as the
            // single-image bubble's captionless pill.
            float rr = MessageBubbleCanvasView.MEDIA_PILL_CORNER_DP * host.density;
            canvas.drawRoundRect(host.mediaPillRect, rr, rr, host.mediaPillBgPaint);
            float pillPadH = MessageBubbleCanvasView.MEDIA_PILL_PADDING_H_DP * host.density;
            float textBaselineY = host.mediaPillRect.bottom - (host.mediaPillRect.height()
                    - (host.mediaPillTextPaint.descent() - host.mediaPillTextPaint.ascent())) / 2f
                    - host.mediaPillTextPaint.descent();
            float tickReserve = host.sent ? (MessageBubbleCanvasView.TICK_SIZE_DP + MessageBubbleCanvasView.TICK_GAP_DP) * host.density : 0;
            float timeX = host.mediaPillRect.right - pillPadH - tickReserve - host.mediaPillTextPaint.measureText(host.footerTimeText);
            canvas.drawText(host.footerTimeText, timeX, textBaselineY, host.mediaPillTextPaint);
            if (host.hasExpiry) {
                canvas.drawText(host.expiryText, timeX - host.expiryReserveWidth(), textBaselineY, host.expiryPaint);
            }
            if (host.sent) {
                // Any cell still uploading / failed → pending clock instead of a sent tick.
                host.drawTick(canvas, host.mediaPillRect.right - pillPadH - MessageBubbleCanvasView.TICK_SIZE_DP * host.density, textBaselineY, host.hasPendingGroupUpload(), true);
            }
        }
    }

    /**
     * Small centered glyph for a mixed-group audio/file cell — a simple
     * speaker/waveform shape for audio, a dog-eared page shape (same idea
     * as FileBubbleRenderer's file glyph) for file. Sits above the
     * filename/duration label, same vertical arrangement as the legacy
     * ImageView(icon)+TextView(label) pair in MediaGroupLayoutHelper.
     */
    private final Path fileOrAudioGlyphPath = new Path();

    private void drawFileOrAudioGlyph(Canvas canvas, RectF rect, boolean isAudio) {
        float cx = rect.centerX();
        // Icon center sits slightly above the cell's middle to leave room
        // for the label pinned to the bottom edge, mirroring the legacy
        // icon's bottomMargin=14dp inside a bottom-gravity TextView row.
        float cy = rect.centerY() - MessageBubbleCanvasView.GROUP_ITEM_CAPTION_MARGIN_DP * host.density;
        float glyphR = Math.min(rect.width(), rect.height()) * 0.16f;

        if (isAudio) {
            // Waveform-style glyph: three rounded bars of varying height.
            float barW = glyphR * 0.4f;
            float gap = glyphR * 0.3f;
            float[] heights = {glyphR * 0.9f, glyphR * 1.6f, glyphR * 1.1f};
            float totalW = barW * 3 + gap * 2;
            float x = cx - totalW / 2f;
            for (float h : heights) {
                canvas.drawRoundRect(x, cy - h / 2f, x + barW, cy + h / 2f,
                        barW / 2f, barW / 2f, host.groupFileGlyphPaint);
                x += barW + gap;
            }
        } else {
            // Dog-eared page glyph — same construction as FileBubbleRenderer's.
            fileOrAudioGlyphPath.reset();
            float fw = glyphR * 1.1f, fh = glyphR * 1.45f;
            float fx = cx - fw / 2f, fy = cy - fh / 2f;
            float fold = fw * 0.30f;
            fileOrAudioGlyphPath.moveTo(fx, fy + fold);
            fileOrAudioGlyphPath.lineTo(fx, fy + fh);
            fileOrAudioGlyphPath.lineTo(fx + fw, fy + fh);
            fileOrAudioGlyphPath.lineTo(fx + fw, fy);
            fileOrAudioGlyphPath.lineTo(fx + fw - fold, fy);
            fileOrAudioGlyphPath.close();
            canvas.drawPath(fileOrAudioGlyphPath, host.groupFileGlyphPaint);
        }
    }

    /**
     * True while at least one visible cell is in the live indeterminate-
     * spinner state (downloading, progress unknown, master gate already
     * dismissed). Read by MessageBubbleCanvasView#onDraw() to decide
     * whether the outer full-bubble Picture/RenderNode cache must be
     * bypassed for this frame, same role isMedia's mediaGated/
     * mediaDownloading/mediaDownloadProgress<0 check already plays for a
     * single-media bubble.
     */
    boolean hasActiveIndeterminateSpinner() {
        if (host.groupGateActive) return false;
        int last = host.groupVisibleCount - 1;
        boolean lastIsOverlay = host.groupRemaining > 0;
        for (int i = 0; i < host.groupVisibleCount; i++) {
            if (lastIsOverlay && i == last) continue;
            if (i >= host.groupCellPending.length || !host.groupCellPending[i]) continue;
            if (i >= host.groupCellDownloading.length || !host.groupCellDownloading[i]) continue;
            int prog = i < host.groupCellProgress.length ? host.groupCellProgress[i] : -1;
            if (prog < 0) return true;
        }
        return false;
    }

    /**
     * Draws ONLY the live indeterminate spinner arc for each cell currently
     * in that state, at the same cx/cy the main draw() loop computes from
     * host.groupRects[i]. Meant to be called every frame on top of a cached
     * Picture/RenderNode that already has the dim overlay + badge circle
     * for these cells baked in (drawn via draw(canvas, vPad, true)) — see
     * MessageBubbleCanvasView#drawMediaGroupWithOptionalCache(). Mirrors
     * MediaRenderer#drawIndeterminateSpinnerOnly() for the single-media case.
     */
    /**
     * v854: per-cell dim + badge circle + progress ring / retry / download icon, painted from the host's
     * overlay layer, so progress ticks, spinner frames and pending/downloading flips never re-record the grid.
     */
    void drawCellBadgesLive(Canvas canvas) {
        if (host.groupGateActive) return; // master pill covers the grid (baked in the cached node)
        final float cellR = MessageBubbleCanvasView.GROUP_CORNER_R * host.density;
        final int last = host.groupVisibleCount - 1;
        final boolean lastIsOverlay = host.groupRemaining > 0;
        for (int i = 0; i < host.groupVisibleCount; i++) {
            if (lastIsOverlay && i == last) continue;
            if (i >= host.groupCellPending.length || !host.groupCellPending[i]) continue;
            RectF rect = host.groupRects[i];
            canvas.drawRoundRect(rect, cellR, cellR, host.groupCellGateDimPaint);
            float cx = rect.centerX(), cy = rect.centerY();
            float badgeR = (MessageBubbleCanvasView.GROUP_CELL_GATE_BADGE_DP * host.density) / 2f;
            canvas.drawCircle(cx, cy, badgeR, host.groupCellGateBadgeBgPaint);
            final float icon = MessageBubbleCanvasView.GROUP_CELL_GATE_ICON_DP * host.density;
            boolean downloading = i < host.groupCellDownloading.length && host.groupCellDownloading[i];
            if (downloading) {
                int prog = i < host.groupCellProgress.length ? host.groupCellProgress[i] : -1;
                host.drawProgressRing(canvas, cx, cy, icon, host.groupCellGateIconPaint, prog);
            } else if (i < host.groupCellFailed.length && host.groupCellFailed[i]) {
                host.drawRetryIcon(canvas, cx, cy, icon, host.groupCellGateIconPaint);
            } else {
                host.drawGateIcon(canvas, cx, cy, icon, host.groupCellGateIconPaint);
            }
        }
    }

    void drawIndeterminateSpinnersOnly(Canvas canvas) {
        if (host.groupGateActive) return;
        int last = host.groupVisibleCount - 1;
        boolean lastIsOverlay = host.groupRemaining > 0;
        for (int i = 0; i < host.groupVisibleCount; i++) {
            if (lastIsOverlay && i == last) continue;
            if (i >= host.groupCellPending.length || !host.groupCellPending[i]) continue;
            if (i >= host.groupCellDownloading.length || !host.groupCellDownloading[i]) continue;
            int prog = i < host.groupCellProgress.length ? host.groupCellProgress[i] : -1;
            if (prog >= 0) continue;
            RectF rect = host.groupRects[i];
            host.drawProgressRing(canvas, rect.centerX(), rect.centerY(),
                    MessageBubbleCanvasView.GROUP_CELL_GATE_ICON_DP * host.density,
                    host.groupCellGateIconPaint, prog);
        }
    }
}
