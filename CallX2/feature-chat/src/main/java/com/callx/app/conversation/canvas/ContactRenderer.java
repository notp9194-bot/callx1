package com.callx.app.conversation.canvas;

import android.graphics.Canvas;
import android.graphics.Paint;
import android.text.TextUtils;

/**
 * Draws the contact-share card — mirrors item_msg_contact.xml: one rounded
 * 160dp-wide card (one bubble-coloured background covers both the "top section"
 * and the "View Contact" row — only the divider line is visually distinct), a circular
 * avatar (placeholder ic_person glyph if no photo), name + phone stacked
 * beside it, and the "View Contact" label (left) sharing a row with the time + tick
 * below a thin divider.
 *
 * Moved verbatim out of MessageBubbleCanvasView (feature-based file split,
 * no behavior change) — bind/measure/touch logic for the contact card
 * stays on the host view; this class only owns the draw() call.
 */
final class ContactRenderer {

    private final MessageBubbleCanvasView host;

    ContactRenderer(MessageBubbleCanvasView host) {
        this.host = host;
    }

    // ── Ellipsize cache — name/phone only actually change on rebind
    // (bindContact()), but the old code re-ran TextUtils.ellipsize() (which
    // internally remeasures the whole string) on every single draw() during
    // scroll. Cache the result and only recompute when either the raw text
    // or the available column width (textMaxW, which tracks the card's
    // layout) has changed since the last draw.
    private String lastNameRaw;
    private float lastNameMaxW = -1f;
    private String cachedNameDisplay;
    private String lastPhoneRaw;
    private float lastPhoneMaxW = -1f;
    private String cachedPhoneDisplay;

    // PERF: reused across every draw() call instead of the no-arg
    // paint.getFontMetrics(), which allocates a brand-new FontMetrics
    // object every single call — same GC-pressure-at-60fps class of bug
    // already fixed for the reactions badge / audio waveform.
    private final Paint.FontMetrics nameFm = new Paint.FontMetrics();
    private final Paint.FontMetrics phoneFm = new Paint.FontMetrics();
    private final Paint.FontMetrics buttonFm = new Paint.FontMetrics();

    // PERF: cached avatar BitmapShader — was `new BitmapShader(...)` on
    // every single draw() while a photo avatar is showing. Same pattern as
    // MediaGroupRenderer's cellShaders: rebuilt only when the bitmap
    // reference or its scale/translate (derived from the avatar rect)
    // actually changed since the last draw.
    private android.graphics.BitmapShader avatarShader;
    private android.graphics.Bitmap lastAvatarBitmap;
    private float lastAvatarScale = Float.NaN, lastAvatarDx, lastAvatarDy;

    void draw(Canvas canvas) {
        float r = MessageBubbleCanvasView.CONTACT_CORNER_RADIUS_DP * host.density;
        // PERF (v1299): no canvas.clipPath(). The card bg is one AA round-rect; the divider and
        // button row sit inset from the corners, so nothing paints outside the rounded shape.
        canvas.drawRoundRect(host.contactCardRect, r, r, host.contactCardBgPaint);

        // Hairline edge so the card separates from the chat background (v1674: contact card too).
        canvas.drawRoundRect(host.contactCardRect, r, r, host.inviteStrokePaint);

        // ── Avatar (photo or placeholder) ──
        if (host.contactAvatarBitmap != null) {
            float scale = Math.max(host.contactAvatarRect.width() / host.contactAvatarBitmap.getWidth(),
                    host.contactAvatarRect.height() / host.contactAvatarBitmap.getHeight());
            float dx = host.contactAvatarRect.left - (host.contactAvatarBitmap.getWidth() * scale - host.contactAvatarRect.width()) / 2f;
            float dy = host.contactAvatarRect.top - (host.contactAvatarBitmap.getHeight() * scale - host.contactAvatarRect.height()) / 2f;

            if (avatarShader == null || lastAvatarBitmap != host.contactAvatarBitmap
                    || scale != lastAvatarScale || dx != lastAvatarDx || dy != lastAvatarDy) {
                host.contactAvatarShaderMatrix.reset();
                host.contactAvatarShaderMatrix.setScale(scale, scale);
                host.contactAvatarShaderMatrix.postTranslate(dx, dy);
                avatarShader = new android.graphics.BitmapShader(
                        host.contactAvatarBitmap, android.graphics.Shader.TileMode.CLAMP, android.graphics.Shader.TileMode.CLAMP);
                avatarShader.setLocalMatrix(host.contactAvatarShaderMatrix);
                lastAvatarBitmap = host.contactAvatarBitmap;
                lastAvatarScale = scale;
                lastAvatarDx = dx;
                lastAvatarDy = dy;
            }
            host.contactAvatarPaint.setShader(avatarShader);
            canvas.drawOval(host.contactAvatarRect, host.contactAvatarPaint);
        } else {
            canvas.drawOval(host.contactAvatarRect, host.contactAvatarPlaceholderPaint);
            if (host.isInviteCard) {
                canvas.drawText(host.invitePlaceholderGlyph, host.contactAvatarRect.centerX(),
                        host.contactAvatarRect.centerY() + 6.5f * host.density, host.inviteGlyphPaint);
            }
        }

        // ── Name / phone column beside the avatar ──
        float textX = host.contactAvatarRect.right + host.contactTextGapDp() * host.density;
        float textMaxW = host.contactCardRect.right - host.contactPadHDp() * host.density - textX;
        if (host.hasExpiry) {   // keep clear of the corner countdown pill
            textMaxW -= MessageBubbleCanvasView.INVITE_EXPIRY_RESERVE_DP * host.density;
        }
        float safeMaxW = Math.max(1, textMaxW);
        String nameToDraw;
        if (cachedNameDisplay != null && host.contactName.equals(lastNameRaw) && safeMaxW == lastNameMaxW) {
            nameToDraw = cachedNameDisplay;
        } else {
            nameToDraw = MessageBubbleCanvasView.ellipsizeEnd(host.contactName, host.contactNamePaint, (int) safeMaxW);
            lastNameRaw = host.contactName;
            lastNameMaxW = safeMaxW;
            cachedNameDisplay = nameToDraw;
        }
        String phoneToDraw;
        if (cachedPhoneDisplay != null && host.contactPhone.equals(lastPhoneRaw) && safeMaxW == lastPhoneMaxW) {
            phoneToDraw = cachedPhoneDisplay;
        } else {
            phoneToDraw = MessageBubbleCanvasView.ellipsizeEnd(host.contactPhone, host.contactPhonePaint, (int) safeMaxW);
            lastPhoneRaw = host.contactPhone;
            lastPhoneMaxW = safeMaxW;
            cachedPhoneDisplay = phoneToDraw;
        }

        host.contactNamePaint.getFontMetrics(nameFm);
        host.contactPhonePaint.getFontMetrics(phoneFm);
        Paint.FontMetrics nfm = nameFm;
        Paint.FontMetrics phfm = phoneFm;
        float nameH = nfm.descent - nfm.ascent;
        float phoneH = phfm.descent - phfm.ascent;
        boolean hasPhone = !phoneToDraw.isEmpty();
        float phoneGap = hasPhone ? MessageBubbleCanvasView.CONTACT_PHONE_GAP_DP * host.density : 0;
        float blockH = nameH + (hasPhone ? phoneGap + phoneH : 0);
        float blockTop = host.contactAvatarRect.centerY() - blockH / 2f;

        canvas.drawText(nameToDraw, textX, blockTop - nfm.ascent, host.contactNamePaint);
        if (hasPhone) {
            float phoneBaselineY = blockTop + nameH + phoneGap - phfm.ascent;
            canvas.drawText(phoneToDraw, textX, phoneBaselineY, host.contactPhonePaint);
        }

        // ── Divider ──
        float dividerTop = host.contactCardRect.top + host.contactTopHeightDp() * host.density;
        canvas.drawRect(host.contactCardRect.left, dividerTop, host.contactCardRect.right,
                dividerTop + MessageBubbleCanvasView.CONTACT_DIVIDER_HEIGHT_DP * host.density, host.contactDividerPaint);

        // ── "View Contact" row ──
        host.contactButtonTextPaint.getFontMetrics(buttonFm);
        Paint.FontMetrics bfm = buttonFm;
        float btnBaselineY = host.contactButtonRect.centerY() - (bfm.ascent + bfm.descent) / 2f;
        float btnTextX = host.contactButtonRect.left + host.contactPadHDp() * host.density;
        canvas.drawText(host.contactButtonText, btnTextX, btnBaselineY, host.contactButtonTextPaint);

        // ── Disappearing-message countdown — this card has no regular
        // timestamp/tick row (matches item_msg_contact.xml having none), so
        // the expiry pill is a small floating badge in the card's top-end
        // corner instead of sharing a footer row. Drawn after canvas.restore()
        // so it isn't clipped to the card's rounded shape. ──
        // v858: the pill is drawn in the dynamic overlay layer (drawDynamicOverlayLayer), so the
        // once-a-second countdown tick never re-records the cached card.
    }
}
