package com.callx.app.chat.ui;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Typeface;
import android.graphics.drawable.Drawable;
import android.text.TextPaint;
import android.text.TextUtils;
import android.util.AttributeSet;
import android.util.TypedValue;
import android.view.View;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.core.content.ContextCompat;

import com.callx.app.chat.R;

/**
 * v1062 — the whole text block of the floating chat header in ONE view:
 * <pre>
 *   Name (bold 17sp, ellipsized) [verified badge]
 *   status line (13sp, ellipsized)           ← online / last seen / "N members"
 * </pre>
 * Replaces: name-row LinearLayout + inner horizontal LinearLayout + name TextView + verified ImageView + status
 * TextView (5 views, 2 nested LinearLayout measure passes, 2 TextView StaticLayouts) with a single leaf view that
 * paints with two TextPaints.
 *
 * Why it is cheap:
 *  - FIXED height (name line + status line, always reserved): changing the status text, showing/hiding the status
 *    or the badge only calls invalidate() — never requestLayout(), so presence updates never re-measure the header.
 *  - ellipsizing / width measurement is cached and recomputed only when the text, the badge flag or the width
 *    changes; onDraw() allocates nothing (two drawText + one Drawable.draw).
 *  - no StaticLayout / Layout objects at all (single-line text only).
 *
 * Trade-offs: single line each, no text selection, no RTL mirroring of the badge (text itself is shaped/bidi-handled
 * by Canvas.drawText). Accessibility: exposes "name, status" as the contentDescription.
 */
public final class ChatHeaderTextView extends View {

    private static final float NAME_SP = 17f;
    private static final float STATUS_SP = 13f;
    private static final float BADGE_DP = 14f;
    private static final float BADGE_GAP_DP = 4f;

    private final TextPaint namePaint = new TextPaint(Paint.ANTI_ALIAS_FLAG);
    private final TextPaint statusPaint = new TextPaint(Paint.ANTI_ALIAS_FLAG);
    private final int badgeSizePx, badgeGapPx;
    private final int nameLineH, statusLineH;
    private final float nameAscent, statusAscent;      // negative values (distance above baseline)

    private CharSequence name = "";
    private CharSequence status = "";
    private boolean verified;
    private boolean rtl;
    @Nullable private Drawable badge;

    // cached ellipsized text + widths (valid for lastAvailW)
    private CharSequence nameDrawn = "";
    private float nameDrawnW;
    private CharSequence statusDrawn = "";
    private int lastAvailW = -1;
    private boolean nameDirty = true, statusDirty = true;

    public ChatHeaderTextView(@NonNull Context c) { this(c, null); }

    public ChatHeaderTextView(@NonNull Context c, @Nullable AttributeSet a) {
        super(c, a);
        final float d = c.getResources().getDisplayMetrics().density;

        namePaint.setTextSize(sp(c, NAME_SP));
        namePaint.setTypeface(Typeface.DEFAULT_BOLD);
        namePaint.setColor(ContextCompat.getColor(c, R.color.text_primary));

        statusPaint.setTextSize(sp(c, STATUS_SP));
        statusPaint.setTypeface(Typeface.DEFAULT);
        statusPaint.setColor(ContextCompat.getColor(c, R.color.text_secondary));

        final Paint.FontMetrics nm = namePaint.getFontMetrics();
        final Paint.FontMetrics sm = statusPaint.getFontMetrics();
        nameAscent = nm.ascent;
        statusAscent = sm.ascent;
        nameLineH = (int) Math.ceil(nm.descent - nm.ascent);
        statusLineH = (int) Math.ceil(sm.descent - sm.ascent);

        badgeSizePx = Math.round(BADGE_DP * d);
        badgeGapPx = Math.round(BADGE_GAP_DP * d);
        loadBadge();
        setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_YES);
    }

    private static float sp(Context c, float v) {
        return TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, v, c.getResources().getDisplayMetrics());
    }

    private void loadBadge() {
        badge = ContextCompat.getDrawable(getContext(), com.callx.app.core.R.drawable.ic_verified_pink);
        if (badge != null) badge.setBounds(0, 0, badgeSizePx, badgeSizePx);
    }

    // ─────────────────────────────────────────────────────────────────────
    // API
    // ─────────────────────────────────────────────────────────────────────

    public void setName(@Nullable CharSequence n) {
        final CharSequence v = n == null ? "" : n;
        if (TextUtils.equals(name, v)) return;
        name = v;
        nameDirty = true;
        updateDescription();
        invalidate();
    }

    public void setVerified(boolean v) {
        if (verified == v) return;
        verified = v;
        nameDirty = true;          // badge steals width from the name
        invalidate();
    }

    /** Empty / null hides the status line (the name is then centered vertically). Never triggers a layout pass. */
    public void setStatus(@Nullable CharSequence s) {
        final CharSequence v = s == null ? "" : s;
        if (TextUtils.equals(status, v)) return;
        status = v;
        statusDirty = true;
        updateDescription();
        invalidate();
    }

    /** Re-resolves day/night colours + the badge drawable (called from ChatNightModeRefresher on a uiMode flip). */
    public void refreshColors() {
        final Context c = getContext();
        final int p = ContextCompat.getColor(c, R.color.text_primary);
        final int s = ContextCompat.getColor(c, R.color.text_secondary);
        boolean changed = false;
        if (namePaint.getColor() != p) { namePaint.setColor(p); changed = true; }
        if (statusPaint.getColor() != s) { statusPaint.setColor(s); changed = true; }
        loadBadge();   // vector tint comes from @color/verification_badge (has a night variant)
        if (changed || verified) invalidate();
    }

    private void applyDirection(boolean isRtl) {
        if (rtl == isRtl) return;
        rtl = isRtl;
        final Paint.Align al = isRtl ? Paint.Align.RIGHT : Paint.Align.LEFT;   // text starts at the "start" edge
        namePaint.setTextAlign(al);
        statusPaint.setTextAlign(al);
        invalidate();
    }

    @Override
    public void onRtlPropertiesChanged(int layoutDirection) {
        super.onRtlPropertiesChanged(layoutDirection);
        applyDirection(layoutDirection == LAYOUT_DIRECTION_RTL);
    }

    @Override
    protected void onAttachedToWindow() {
        super.onAttachedToWindow();
        applyDirection(getLayoutDirection() == LAYOUT_DIRECTION_RTL);
    }

    private void updateDescription() {
        setContentDescription(status.length() == 0 ? name : (name + ", " + status));
    }

    // ─────────────────────────────────────────────────────────────────────
    // Measure / draw
    // ─────────────────────────────────────────────────────────────────────

    /** Single-layer content: never needs an offscreen layer when the header's alpha is animated. */
    @Override
    public boolean hasOverlappingRendering() { return false; }

    @Override
    protected void onMeasure(int wSpec, int hSpec) {
        // Height is constant on purpose (both lines reserved) -> status changes never need a layout pass.
        final int desiredH = nameLineH + statusLineH + getPaddingTop() + getPaddingBottom();
        final int desiredW = (int) Math.ceil(namePaint.measureText(name, 0, name.length()))
                + (verified ? badgeGapPx + badgeSizePx : 0) + getPaddingLeft() + getPaddingRight();
        setMeasuredDimension(resolveSize(desiredW, wSpec), resolveSize(desiredH, hSpec));
    }

    @Override
    protected void onSizeChanged(int w, int h, int ow, int oh) {
        super.onSizeChanged(w, h, ow, oh);
        nameDirty = true;
        statusDirty = true;
    }

    private void ensureText(int availW) {
        if (availW != lastAvailW) { lastAvailW = availW; nameDirty = true; statusDirty = true; }
        if (nameDirty) {
            final int nameW = Math.max(0, availW - (verified ? badgeGapPx + badgeSizePx : 0));
            nameDrawn = TextUtils.ellipsize(name, namePaint, nameW, TextUtils.TruncateAt.END);
            nameDrawnW = namePaint.measureText(nameDrawn, 0, nameDrawn.length());
            nameDirty = false;
        }
        if (statusDirty) {
            statusDrawn = TextUtils.ellipsize(status, statusPaint, Math.max(0, availW), TextUtils.TruncateAt.END);
            statusDirty = false;
        }
    }

    @Override
    protected void onDraw(@NonNull Canvas canvas) {
        final int left = getPaddingLeft();
        final int availW = getWidth() - left - getPaddingRight();
        if (availW <= 0) return;
        ensureText(availW);

        final boolean hasStatus = status.length() > 0;
        final int contentH = getHeight() - getPaddingTop() - getPaddingBottom();
        final int blockH = hasStatus ? nameLineH + statusLineH : nameLineH;
        final float top = getPaddingTop() + (contentH - blockH) / 2f;

        // RTL: text is right-aligned at the start edge (Paint.Align.RIGHT) and the badge sits on its LEFT.
        final float startX = rtl ? getWidth() - getPaddingRight() : left;
        final float nameBaseline = top - nameAscent;
        canvas.drawText(nameDrawn, 0, nameDrawn.length(), startX, nameBaseline, namePaint);

        if (verified && badge != null) {
            final int save = canvas.save();
            final float bx = rtl ? startX - nameDrawnW - badgeGapPx - badgeSizePx
                                 : startX + nameDrawnW + badgeGapPx;
            canvas.translate(bx, top + (nameLineH - badgeSizePx) / 2f);
            badge.draw(canvas);
            canvas.restoreToCount(save);
        }
        if (hasStatus) {
            canvas.drawText(statusDrawn, 0, statusDrawn.length(), startX, top + nameLineH - statusAscent, statusPaint);
        }
    }
}
