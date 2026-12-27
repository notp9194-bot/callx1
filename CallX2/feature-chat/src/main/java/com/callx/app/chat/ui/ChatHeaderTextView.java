package com.callx.app.chat.ui;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Typeface;
import android.graphics.drawable.Drawable;
import android.text.TextPaint;
import android.text.TextUtils;
import android.util.AttributeSet;
import android.util.TypedValue;
import android.view.View;
import android.view.accessibility.AccessibilityEvent;
import android.view.accessibility.AccessibilityNodeInfo;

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
    // v1063: verified badge is a process-wide pre-rendered bitmap (lazy: only touched once a verified name is shown)
    private static final class Metrics {
        final float nameSize, statusSize, nameAscent, statusAscent;
        final int nameLineH, statusLineH;
        Metrics(float ns, float ss, float na, float sa, int nh, int sh) {
            nameSize = ns; statusSize = ss; nameAscent = na; statusAscent = sa; nameLineH = nh; statusLineH = sh;
        }
    }
    private static volatile Metrics sMetrics;

    private static final Bitmap[] sBadge = new Bitmap[2];   // [0] day, [1] night
    private static int sBadgeSize = -1;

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
        statusPaint.setColor(ContextCompat.getColor(c, R.color.chat_header_status));

        // v1064 PERF: font metrics are native calls; identical for every header of the process while the text sizes
        // (density x font scale) are unchanged, so compute once and share (immutable holder -> safe publication).
        Metrics m = sMetrics;
        if (m == null || m.nameSize != namePaint.getTextSize() || m.statusSize != statusPaint.getTextSize()) {
            final Paint.FontMetrics nm = namePaint.getFontMetrics();
            final Paint.FontMetrics sm = statusPaint.getFontMetrics();
            m = new Metrics(namePaint.getTextSize(), statusPaint.getTextSize(), nm.ascent, sm.ascent,
                    (int) Math.ceil(nm.descent - nm.ascent), (int) Math.ceil(sm.descent - sm.ascent));
            sMetrics = m;
        }
        nameAscent = m.nameAscent;
        statusAscent = m.statusAscent;
        nameLineH = m.nameLineH;
        statusLineH = m.statusLineH;

        badgeSizePx = Math.round(BADGE_DP * d);
        badgeGapPx = Math.round(BADGE_GAP_DP * d);
        setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_YES);
    }

    private static float sp(Context c, float v) {
        return TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, v, c.getResources().getDisplayMetrics());
    }

    /** v1063 PERF: vector is rasterised ONCE per (size, day/night) per process; onDraw is a plain drawBitmap. */
    @Nullable
    private Bitmap badgeBitmap() { return badgeBitmap(getContext(), badgeSizePx); }

    /** Pre-rasterise for the context's day/night (used for the opposite theme from ChatNightModeRefresher). */
    public static void prewarmBadge(@NonNull Context c) {
        badgeBitmap(c, Math.round(BADGE_DP * c.getResources().getDisplayMetrics().density));
    }

    @Nullable
    private static Bitmap badgeBitmap(Context c, int sizePx) {
        final int night = (c.getResources().getConfiguration().uiMode
                & android.content.res.Configuration.UI_MODE_NIGHT_MASK)
                == android.content.res.Configuration.UI_MODE_NIGHT_YES ? 1 : 0;
        synchronized (ChatHeaderTextView.class) {
            if (sBadgeSize != sizePx) { sBadge[0] = sBadge[1] = null; sBadgeSize = sizePx; }
            final Bitmap hit = sBadge[night];
            if (hit != null && !hit.isRecycled()) return hit;
            final Drawable d = ContextCompat.getDrawable(c, com.callx.app.core.R.drawable.ic_verified_pink);
            if (d == null) return null;
            final Bitmap b = Bitmap.createBitmap(sizePx, sizePx, Bitmap.Config.ARGB_8888);
            d.setBounds(0, 0, sizePx, sizePx);
            d.draw(new Canvas(b));
            sBadge[night] = b;
            return b;
        }
    }

    // ─────────────────────────────────────────────────────────────────────
    // API
    // ─────────────────────────────────────────────────────────────────────

    public void setName(@Nullable CharSequence n) {
        rawName = n == null ? "" : n;
        final CharSequence v = TextUtils.concat(rawName, nameSuffix);
        if (TextUtils.equals(name, v)) return;
        name = v;
        nameDirty = true;
        prepare();
        invalidate();
    }

    public void setVerified(boolean v) {
        if (verified == v) return;
        verified = v;
        nameDirty = true;          // badge steals width from the name
        prepare();
        invalidate();
    }

    /** Empty / null hides the status line (the name is then centered vertically). Never triggers a layout pass. */
    private CharSequence rawName = "";
    private CharSequence nameSuffix = "";

    /** Text kept after the name (streak), even when the name is set again. */
    public void setNameSuffix(@Nullable CharSequence s) {
        nameSuffix = s == null ? "" : s;
        setName(rawName);
    }

    public void setStatus(@Nullable CharSequence s) {
        final CharSequence v = s == null ? "" : s;
        if (TextUtils.equals(status, v)) return;
        status = v;
        statusDirty = true;
        prepare();
        invalidate();
    }

    /** Re-resolves day/night colours + the badge drawable (called from ChatNightModeRefresher on a uiMode flip). */
    public void refreshColors() {
        final Context c = getContext();
        final int p = ContextCompat.getColor(c, R.color.text_primary);
        final int s = ContextCompat.getColor(c, R.color.chat_header_status);
        boolean changed = false;
        if (namePaint.getColor() != p) { namePaint.setColor(p); changed = true; }
        if (statusPaint.getColor() != s) { statusPaint.setColor(s); changed = true; }
        // badge bitmap is keyed on day/night, so it re-rasterises itself lazily on the next draw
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

    /** v1063 PERF: a11y text is built only when an accessibility service asks (was a concat + event per presence tick). */
    private CharSequence description() {
        return status.length() == 0 ? name : (name + ", " + status);
    }

    @Override
    public void onInitializeAccessibilityNodeInfo(@NonNull AccessibilityNodeInfo info) {
        super.onInitializeAccessibilityNodeInfo(info);
        info.setContentDescription(description());
    }

    @Override
    public void onPopulateAccessibilityEvent(@NonNull AccessibilityEvent event) {
        super.onPopulateAccessibilityEvent(event);
        event.getText().add(description());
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
        // v1063 PERF: width is only needed when it is not dictated (0dp+weight child => EXACTLY => no text measuring)
        final int desiredW = MeasureSpec.getMode(wSpec) == MeasureSpec.EXACTLY ? 0
                : (int) Math.ceil(namePaint.measureText(name, 0, name.length()))
                + (verified ? badgeGapPx + badgeSizePx : 0) + getPaddingLeft() + getPaddingRight();
        setMeasuredDimension(resolveSize(desiredW, wSpec), resolveSize(desiredH, hSpec));
    }

    @Override
    protected void onSizeChanged(int w, int h, int ow, int oh) {
        super.onSizeChanged(w, h, ow, oh);
        nameDirty = true;
        statusDirty = true;
        prepare();
    }

    /** Ellipsize/measure outside onDraw: draw frame stays pure drawText/drawBitmap. */
    private void prepare() {
        final int w = getWidth() - getPaddingLeft() - getPaddingRight();
        if (w > 0) ensureText(w);
    }

    private void ensureText(int availW) {
        if (availW != lastAvailW) { lastAvailW = availW; nameDirty = true; statusDirty = true; }
        if (nameDirty) {
            final int nameW = Math.max(0, availW - (verified ? badgeGapPx + badgeSizePx : 0));
            // Shorten the name, never the streak after it.
            final float suffixW = namePaint.measureText(nameSuffix, 0, nameSuffix.length());
            nameDrawn = TextUtils.concat(TextUtils.ellipsize(rawName, namePaint,
                    Math.max(0, nameW - suffixW), TextUtils.TruncateAt.END), nameSuffix);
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

        if (verified) {
            final Bitmap bb = badgeBitmap();
            if (bb != null) {
                final float bx = rtl ? startX - nameDrawnW - badgeGapPx - badgeSizePx
                                     : startX + nameDrawnW + badgeGapPx;
                canvas.drawBitmap(bb, bx, top + (nameLineH - badgeSizePx) / 2f, null);
            }
        }
        if (hasStatus) {
            canvas.drawText(statusDrawn, 0, statusDrawn.length(), startX, top + nameLineH - statusAscent, statusPaint);
        }
    }
}
