package com.callx.app.conversation.canvas;

import android.graphics.Bitmap;
import android.graphics.BitmapShader;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Shader;
import android.text.TextUtils;

/**
 * Draws the reel-share card — mirrors layout_msg_reel_share.xml: rounded
 * 165×348dp (9:19) thumbnail (or #1A1A1A placeholder), top gradient + avatar/
 * username header, centered play glyph, bottom gradient + caption + "⬡
 * Reels" label, and the timestamp/tick pill in the bottom-end corner
 * (always shown, same as ll_msg_footer there).
 *
 * Moved verbatim out of MessageBubbleCanvasView (feature-based file split,
 * no behavior change) — bind/measure/touch logic for the reel-share card
 * stays on the host view; this class only owns the draw() call.
 */
final class ReelShareRenderer {

    private final MessageBubbleCanvasView host;

    // PERF (ultra-opt pass): username only actually changes on rebind
    // (bindReelShare()/setReelShareUsername()), but TextUtils.ellipsize()
    // was re-running (and re-allocating its result) on every single draw()
    // during scroll — same pattern already fixed in ContactRenderer/
    // FileBubbleRenderer. Cache and only recompute when the raw text or
    // available width actually changes.
    private String lastUsernameRaw;
    private float lastUsernameMaxW = -1f;
    private String cachedUsernameDisplay;

    // PERF (v985): BitmapShaders are cached per bitmap + rect. Before, every
    // record (late avatar/username/caption swap, rebind) allocated two new
    // BitmapShaders and re-uploaded them; now a shader is rebuilt only when the
    // bitmap instance or the target rect actually changes.
    private BitmapShader thumbShader;
    private Bitmap thumbShaderBmp;
    private float tsL = Float.NaN, tsT, tsR, tsB;
    private BitmapShader avatarShader;
    private Bitmap avatarShaderBmp;
    private float asL = Float.NaN, asT, asR, asB;

    // PERF: reused across every draw() instead of the no-arg
    // paint.getFontMetrics(), which allocates a new FontMetrics object
    // every call — same GC-pressure-at-60fps class of bug already fixed
    // for the reactions badge / audio waveform.
    private final Paint.FontMetrics usernameFm = new Paint.FontMetrics();
    private final Paint.FontMetrics playIconFm = new Paint.FontMetrics();
    private final Paint.FontMetrics labelFm = new Paint.FontMetrics();

    ReelShareRenderer(MessageBubbleCanvasView host) {
        this.host = host;
    }

    // ── v986: shared static overlay (see draw()) ──────────────────────────
    private static final Object OVERLAY_LOCK = new Object();
    private static Bitmap sOverlay;
    private static int sOverlayW = -1, sOverlayH = -1;
    private static float sOverlayDensity = -1f;
    private final Paint overlayPaint = new Paint(Paint.FILTER_BITMAP_FLAG);

    private Bitmap staticOverlay(int w, int h) {
        if (w <= 0 || h <= 0) return null;
        synchronized (OVERLAY_LOCK) {
            Bitmap b = sOverlay;
            if (b != null && !b.isRecycled() && sOverlayW == w && sOverlayH == h
                    && sOverlayDensity == host.density) {
                return b;
            }
            try {
                Bitmap nb = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888);
                Canvas c = new Canvas(nb);
                drawStaticOverlay(c, 0f, 0f, w, h);
                try { nb.prepareToDraw(); } catch (Throwable ignored) { }
                sOverlay = nb;
                sOverlayW = w;
                sOverlayH = h;
                sOverlayDensity = host.density;
                return nb;
            } catch (Throwable t) { // OOM etc. -> caller draws the layers directly
                return null;
            }
        }
    }

    /** Top gradient, bottom gradient, centered play glyph and "Reels" label inside the given card bounds. */
    private void drawStaticOverlay(Canvas canvas, float left, float top, float right, float bottom) {
        host.reelTopGradient.setBounds((int) left, (int) top, (int) right,
                (int) (top + MessageBubbleCanvasView.REEL_TOP_GRADIENT_DP * host.density));
        host.reelTopGradient.draw(canvas);
        host.reelBottomGradient.setBounds((int) left,
                (int) (bottom - MessageBubbleCanvasView.REEL_BOTTOM_GRADIENT_DP * host.density),
                (int) right, (int) bottom);
        host.reelBottomGradient.draw(canvas);

        // v1237: shared rounded play glyph + cheap offset shadow (was a "▶" text glyph with a blur setShadowLayer)
        PlayGlyph.drawShadowed(canvas, (left + right) / 2f, (top + bottom) / 2f,
                host.reelPlayIconPaint.getTextSize() * 0.75f, host.reelPlayIconPaint, host.density);

        host.reelLabelPaint.getFontMetrics(labelFm);
        float labelBaselineY = bottom - MessageBubbleCanvasView.REEL_BOTTOM_PAD_BOTTOM_DP * host.density - labelFm.descent;
        canvas.drawText(MessageBubbleCanvasView.REEL_LABEL_TEXT,
                left + MessageBubbleCanvasView.REEL_BOTTOM_PAD_H_DP * host.density, labelBaselineY, host.reelLabelPaint);
    }

    // v1358: ellipsized username shared across all reel cards (recycled views re-ask for the same name/width).
    private static final class Ell { final float w; final String s; Ell(float w, String s) { this.w = w; this.s = s; } }
    private static final android.util.LruCache<String, Ell> ELLIPSIZE_CACHE = new android.util.LruCache<>(128);

    private static String ellipsizedShared(String raw, Paint paint, float maxW) {
        final Ell e = ELLIPSIZE_CACHE.get(raw);
        if (e != null && e.w == maxW) return e.s;
        final String out = TextUtils.ellipsize(raw, (android.text.TextPaint) paint, maxW, TextUtils.TruncateAt.END).toString();
        ELLIPSIZE_CACHE.put(raw, new Ell(maxW, out));
        return out;
    }

    void draw(Canvas canvas) {
        float r = MessageBubbleCanvasView.REEL_CORNER_RADIUS_DP * host.density;

        // PERF (v985): no canvas.clipPath() any more. A non-rect AA clip on a
        // 165x348dp card forces a stencil/mask pass on every GPU replay frame.
        // Rounding now comes from the single rounded-rect thumbnail draw plus
        // the two gradients carrying their own corner radii (set in the host's
        // init), so nothing paints past the card's rounded outline.

        // ── Thumbnail (or placeholder) ──
        final Bitmap thumb = host.reelThumbBitmap;
        if (thumb != null && !thumb.isRecycled()) {
            final android.graphics.RectF cr = host.reelCardRect;
            if (thumbShader == null || thumbShaderBmp != thumb
                    || cr.left != tsL || cr.top != tsT || cr.right != tsR || cr.bottom != tsB) {
                float scale = Math.max(cr.width() / thumb.getWidth(), cr.height() / thumb.getHeight());
                float dx = cr.left - (thumb.getWidth() * scale - cr.width()) / 2f;
                float dy = cr.top - (thumb.getHeight() * scale - cr.height()) / 2f;
                host.reelShaderMatrix.reset();
                host.reelShaderMatrix.setScale(scale, scale);
                host.reelShaderMatrix.postTranslate(dx, dy);
                if (thumbShader == null || thumbShaderBmp != thumb) {
                    thumbShader = new BitmapShader(thumb, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP);
                    thumbShaderBmp = thumb;
                }
                thumbShader.setLocalMatrix(host.reelShaderMatrix);
                host.reelThumbPaint.setShader(thumbShader);
                tsL = cr.left; tsT = cr.top; tsR = cr.right; tsB = cr.bottom;
            }
            canvas.drawRoundRect(cr, r, r, host.reelThumbPaint);
        } else {
            canvas.drawRoundRect(host.reelCardRect, r, r, host.reelCardBgPaint);
        }

        // ── Static overlay: top gradient + bottom gradient + play glyph + "Reels" label ──
        // PERF (v986): these four layers are identical for EVERY reel card (same size,
        // same constants), yet two of them are text draws with setShadowLayer() (a
        // blurred shadow pass each) re-played every GPU frame for every visible card.
        // They are baked ONCE into one shared bitmap and drawn with a single
        // drawBitmap(). Falls back to the direct draws if the bitmap can't be built.
        final android.graphics.RectF card = host.reelCardRect;
        final Bitmap overlay = staticOverlay(Math.round(card.width()), Math.round(card.height()));
        final boolean overlayDrawn = overlay != null;
        if (overlayDrawn) {
            canvas.drawBitmap(overlay, null, card, overlayPaint);
        } else {
            drawStaticOverlay(canvas, card.left, card.top, card.right, card.bottom);
        }

        // ── Header: avatar + username ──
        final Bitmap av = host.reelAvatarBitmap;
        if (av != null && !av.isRecycled()) {
            final android.graphics.RectF ar = host.reelAvatarRect;
            if (avatarShader == null || avatarShaderBmp != av
                    || ar.left != asL || ar.top != asT || ar.right != asR || ar.bottom != asB) {
                float scale = Math.max(ar.width() / av.getWidth(), ar.height() / av.getHeight());
                float dx = ar.left - (av.getWidth() * scale - ar.width()) / 2f;
                float dy = ar.top - (av.getHeight() * scale - ar.height()) / 2f;
                host.reelAvatarShaderMatrix.reset();
                host.reelAvatarShaderMatrix.setScale(scale, scale);
                host.reelAvatarShaderMatrix.postTranslate(dx, dy);
                if (avatarShader == null || avatarShaderBmp != av) {
                    avatarShader = new BitmapShader(av, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP);
                    avatarShaderBmp = av;
                }
                avatarShader.setLocalMatrix(host.reelAvatarShaderMatrix);
                host.reelAvatarPaint.setShader(avatarShader);
                asL = ar.left; asT = ar.top; asR = ar.right; asB = ar.bottom;
            }
            canvas.drawOval(ar, host.reelAvatarPaint);
        } else {
            canvas.drawOval(host.reelAvatarRect, host.reelAvatarPlaceholderPaint);
        }

        float usernameX = host.reelAvatarRect.right + MessageBubbleCanvasView.REEL_AVATAR_TEXT_GAP_DP * host.density;
        host.reelUsernamePaint.getFontMetrics(usernameFm);
        Paint.FontMetrics ufm = usernameFm;
        float usernameBaselineY = host.reelAvatarRect.centerY() - (ufm.ascent + ufm.descent) / 2f;
        float usernameMaxW = host.reelCardRect.right - MessageBubbleCanvasView.REEL_HEADER_PAD_H_DP * host.density - usernameX;
        float safeUsernameMaxW = Math.max(1, usernameMaxW);
        String usernameToDraw;
        if (cachedUsernameDisplay != null && host.reelUsername.equals(lastUsernameRaw) && safeUsernameMaxW == lastUsernameMaxW) {
            usernameToDraw = cachedUsernameDisplay;
        } else {
            usernameToDraw = ellipsizedShared(host.reelUsername, host.reelUsernamePaint, safeUsernameMaxW);
            lastUsernameRaw = host.reelUsername;
            lastUsernameMaxW = safeUsernameMaxW;
            cachedUsernameDisplay = usernameToDraw;
        }
        canvas.drawText(usernameToDraw, usernameX, usernameBaselineY, host.reelUsernamePaint);

        // ── Bottom: caption + "⬡ Reels" label ──
        float bottomPadH = MessageBubbleCanvasView.REEL_BOTTOM_PAD_H_DP * host.density;
        float bottomPadBottom = MessageBubbleCanvasView.REEL_BOTTOM_PAD_BOTTOM_DP * host.density;
        host.reelLabelPaint.getFontMetrics(labelFm);
        Paint.FontMetrics lfm = labelFm;
        float labelBaselineY = host.reelCardRect.bottom - bottomPadBottom - lfm.descent;

        if (host.reelHasCaption && host.reelCaptionLayout != null) {
            float captionBottom = labelBaselineY + lfm.ascent - MessageBubbleCanvasView.REEL_LABEL_GAP_TOP_DP * host.density;
            canvas.save();
            canvas.translate(host.reelCardRect.left + bottomPadH, captionBottom - host.reelCaptionLayout.getHeight());
            host.reelCaptionLayout.draw(canvas);
            canvas.restore();
        }

        // v853: timestamp/tick pill is drawn LIVE from the overlay layer (drawPill()).
    }

    /** v853: reel-card time/tick pill — called from the host's dynamic overlay layer. */
    // v986: drawPill() runs from the live overlay layer (every frame while visible), so the
    // text width / baseline are cached instead of re-measured per frame.
    private String pillTimeCached;
    private float pillTimeW;
    private float pillBaseCachedBottom = Float.NaN, pillBaseCachedH = Float.NaN, pillBaseCachedY;

    void drawPill(Canvas canvas) {
        // ── Timestamp/tick pill — always shown, bottom-end corner ──
        float rr = MessageBubbleCanvasView.MEDIA_PILL_CORNER_DP * host.density;
        canvas.drawRoundRect(host.mediaPillRect, rr, rr, host.mediaPillBgPaint);
        float pillPadH = MessageBubbleCanvasView.MEDIA_PILL_PADDING_H_DP * host.density;
        float pb = host.mediaPillRect.bottom, ph = host.mediaPillRect.height();
        if (pb != pillBaseCachedBottom || ph != pillBaseCachedH) {
            pillBaseCachedY = pb - (ph - (host.mediaPillTextPaint.descent() - host.mediaPillTextPaint.ascent())) / 2f
                    - host.mediaPillTextPaint.descent();
            pillBaseCachedBottom = pb;
            pillBaseCachedH = ph;
        }
        final float textBaselineY = pillBaseCachedY;
        float tickReserve = host.sent ? (MessageBubbleCanvasView.TICK_SIZE_DP + MessageBubbleCanvasView.TICK_GAP_DP) * host.density : 0;
        if (pillTimeCached == null || !pillTimeCached.equals(host.footerTimeText)) {
            pillTimeCached = host.footerTimeText;
            pillTimeW = host.pillTimeWidth();
        }
        float timeX = host.mediaPillRect.right - pillPadH - tickReserve - pillTimeW;
        canvas.drawText(host.footerTimeText, timeX, textBaselineY, host.mediaPillTextPaint);
        if (host.hasExpiry) {
            canvas.drawText(host.expiryText, timeX - host.expiryReserveWidth(), textBaselineY, host.expiryPaint);
        }
        if (host.sent) {
            // PERF (ultra-opt pass): was `new Paint(host.tickPaint)` — a full
            // Paint object allocation on every single draw() for every sent
            // reel-share bubble on screen, every frame of a fling. Only the
            // color actually needs saving/restoring here, so swap to a plain
            // int — zero allocation, same visual result.
            int savedTickColor = host.tickPaint.getColor();
            host.tickPaint.setColor(MessageBubbleCanvasView.MEDIA_PILL_TEXT);
            host.drawTick(canvas, host.mediaPillRect.right - pillPadH - MessageBubbleCanvasView.TICK_SIZE_DP * host.density, textBaselineY);
            host.tickPaint.setColor(savedTickColor);
        }
    }
}
