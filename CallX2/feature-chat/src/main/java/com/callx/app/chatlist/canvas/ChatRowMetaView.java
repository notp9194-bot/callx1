package com.callx.app.chatlist.canvas;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.RectF;
import android.graphics.Typeface;
import android.graphics.drawable.Drawable;
import android.text.TextPaint;
import android.util.AttributeSet;
import android.view.MotionEvent;
import android.view.View;

import androidx.annotation.Nullable;
import androidx.core.content.ContextCompat;
import androidx.core.graphics.drawable.DrawableCompat;

import com.callx.app.chat.R;

/**
 * ChatRowMetaView — v947. Replaces, per chat-list row, the right-hand meta column:
 *   LinearLayout(ll_meta_normal) + ChatListUnreadBadgeView + ChatListCallButtonsView   (3 views -> 1).
 *
 * Geometry is byte-for-byte what the old vertical LinearLayout produced (so ChatListTextPrecompute stays valid):
 *   • width  = max(badgeW, callsW)            badgeW = max(20dp, textW + 12dp) when count > 0 else 0
 *                                             callsW = 34*2+6 = 74dp when calls are visible else 0
 *   • height = badgeH + [6dp margin + 34dp]   (the 6dp top margin of the call row was counted even when the badge
 *                                             had 0 height — kept, so rows don't shift by a pixel)
 *   • badge is right-aligned (gravity=end) at the top; the call icons fill the bottom 34dp.
 *
 * Draw: one roundRect + one text for the badge, two vector icons for the calls — zero allocation, pre-baked coords.
 * Touch: only the call-button strip is interactive (video = left half, voice = right half). Everything else
 * returns false on ACTION_DOWN so the row's own click / long-click still fires.
 *
 * Every setter is a no-op (no invalidate / requestLayout) when its value did not change; requestLayout is only
 * issued when the measured size actually changes (badge 0<->n, digit count change, calls shown/hidden).
 */
public class ChatRowMetaView extends View {

    private static final float TEXT_SIZE_SP = 11f;
    private static final float BADGE_MIN_DP = 20f;
    private static final float BADGE_RADIUS_DP = 10f;
    private static final float BADGE_PAD_H_DP = 6f;
    private static final float BADGE_PAD_V_DP = 2f;

    private static final float BTN_W_DP = com.callx.app.ui.NeonTheme.ON ? 36f : 34f;
    private static final float BTN_GAP_DP = com.callx.app.ui.NeonTheme.ON ? 8f : 6f;
    private static final float BTN_H_DP = com.callx.app.ui.NeonTheme.ON ? 36f : 34f;
    private static final float CALLS_TOP_MARGIN_DP = 6f;
    private static final float ICON_DP = com.callx.app.ui.NeonTheme.ON ? 20f : 16f;

    private static final int COLOR_VIDEO = com.callx.app.ui.NeonTheme.ON ? 0xFF6478FF : 0xFF5B5BF6;
    private static final int COLOR_VOICE = com.callx.app.ui.NeonTheme.ON ? 0xFF00B84A : 0xFF22C55E;
    private static final int COLOR_BADGE = com.callx.app.ui.NeonTheme.ON ? com.callx.app.ui.NeonTheme.BADGE_COLOR : 0xFF4CAF50;
    private static final int COLOR_BADGE_MUTED = 0xFF9AA5B1;

    // Constant states shared by every row's icon copies (loaded once per process, not once per inflated row).

    private final float density;
    private final float badgeMinPx, badgeRadiusPx, badgePadHPx, badgePadVPx;
    private final float callsWPx, callsHPx, callsMarginPx;

    private final Paint badgePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final TextPaint textPaint = new TextPaint(Paint.ANTI_ALIAS_FLAG);
    private final RectF pill = new RectF();
    private final float textHalfH;          // (descent - ascent) / 2, cached — never getFontMetrics() in draw/measure
    private final float textAscentDescentMid;

    // v948: shared pre-rasterized icons (ChatRowIconCache) — drawBitmap, no per-VH VectorDrawable.
    private final Bitmap videoBmp, phoneBmp;
    private final int iconPx;
    private float videoX, phoneX, iconY;
    /** v948: constant height = avatar box, so a badge / call-strip change never needs requestLayout (row height is fixed). */
    private final int fixedH;
    private float badgeHMax;
    private int curW = 0;

    // ── state ───────────────────────────────────────────────────────────────
    private long count = 0;
    private String label = "";
    private float badgeW, badgeH;           // 0 when hidden
    private boolean muted = false;
    private boolean callsVisible = false;
    private boolean chevronVisible = false;
    private final int neonCircle, neonCircleCall, neonLine;
    private final Paint circlePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint chevronPaint = new Paint(Paint.ANTI_ALIAS_FLAG);

    // laid-out coords (recomputed in onSizeChanged / when state changes after layout)
    private float badgeTextX, badgeTextY;
    private float callsTop, midX;

    private Runnable onVoice, onVideo;
    private boolean touchDown;
    private boolean touchOnCalls;

    public ChatRowMetaView(Context ctx) { this(ctx, null); }

    public ChatRowMetaView(Context ctx, AttributeSet attrs) {
        super(ctx, attrs);
        density = ctx.getResources().getDisplayMetrics().density;
        final float sp = ctx.getResources().getDisplayMetrics().scaledDensity;

        badgeMinPx = BADGE_MIN_DP * density;
        badgeRadiusPx = BADGE_RADIUS_DP * density;
        badgePadHPx = BADGE_PAD_H_DP * density;
        badgePadVPx = BADGE_PAD_V_DP * density;
        callsWPx = (BTN_W_DP * 2 + BTN_GAP_DP) * density;
        callsHPx = BTN_H_DP * density;
        callsMarginPx = CALLS_TOP_MARGIN_DP * density;

        badgePaint.setStyle(Paint.Style.FILL);
        badgePaint.setColor(COLOR_BADGE);

        textPaint.setTextSize(TEXT_SIZE_SP * sp);
        textPaint.setTypeface(Typeface.create(Typeface.DEFAULT, Typeface.BOLD));
        textPaint.setColor(0xFFFFFFFF);
        textPaint.setTextAlign(Paint.Align.CENTER);
        final Paint.FontMetrics fm = textPaint.getFontMetrics();
        textHalfH = (fm.descent - fm.ascent) / 2f;
        textAscentDescentMid = (fm.ascent + fm.descent) / 2f;

        iconPx = Math.round(ICON_DP * density);
        videoBmp = ChatRowIconCache.get(ctx, R.drawable.ic_video_call, iconPx, COLOR_VIDEO);
        phoneBmp = ChatRowIconCache.get(ctx, R.drawable.ic_phone, iconPx, COLOR_VOICE);
        fixedH = Math.round(58f * density);
        badgeHMax = Math.max(badgeMinPx, textHalfH * 2f + badgePadVPx * 2f);
        neonCircle = ctx.getColor(com.callx.app.core.R.color.neon_circle);
        neonCircleCall = ctx.getColor(com.callx.app.core.R.color.neon_circle_call);
        neonLine = ctx.getColor(com.callx.app.core.R.color.neon_line);
        chevronPaint.setStyle(Paint.Style.STROKE);
        chevronPaint.setStrokeWidth(2f * density);
        chevronPaint.setStrokeCap(Paint.Cap.ROUND);
        chevronPaint.setStrokeJoin(Paint.Join.ROUND);
        chevronPaint.setColor(ctx.getColor(com.callx.app.core.R.color.neon_text2));
    }

    // ═════════════════════════════════════════════════════════════════════════
    // API
    // ═════════════════════════════════════════════════════════════════════════

    /** Unread count; 0 hides the pill. No-op when unchanged. */
    public void setBadgeCount(long c) {
        if (c == count) return;
        count = c;
        final String next = com.callx.app.ui.BadgeLabels.of(c);
        if (next == label) return;   // same visible label (e.g. 100 -> 101 = "99+"): nothing to relayout or redraw
        label = next;
        if (c <= 0) {
            badgeW = badgeH = 0f;
        } else {
            badgeW = Math.max(badgeMinPx, com.callx.app.ui.BadgeLabels.width(textPaint, c) + badgePadHPx * 2f);
            badgeH = badgeHMax;
        }
        // v948: height is constant (fixedH) — only a WIDTH change (group rows: pill width / appears) needs a layout.
        updateWidth();
        relayoutCoords();
        invalidate();
    }

    /** requestLayout only when the measured width really changes. */
    private void updateWidth() {
        final int w = (int) Math.ceil(contentW());
        if (w != curW) {
            curW = w;
            requestLayout();
        }
    }

    public void setMutedStyle(boolean m) {
        if (m == muted) return;
        muted = m;
        badgePaint.setColor(m ? COLOR_BADGE_MUTED : COLOR_BADGE);
        if (count > 0) invalidate();
    }

    /** Shows/hides the voice+video strip (hidden for group rows and in selection mode). */
    public void setCallsVisible(boolean v) {
        if (v == callsVisible) return;
        callsVisible = v;
        updateWidth();      // v948: was an unconditional requestLayout
        relayoutCoords();
        invalidate();
    }

    private static Bitmap sCircles;   // UI thread only; shared by every row
    private static long sCirclesKey;

    /** v1205: per-instance reference — colors/size are final per view, so the key is computed once, not per draw. */
    private Bitmap circlesRef;

    private Bitmap circles() {
        final Bitmap r = circlesRef;
        if (r != null) return r;
        return circlesRef = buildCircles();
    }

    private Bitmap buildCircles() {
        final int w = (int) Math.ceil(callsWPx);
        final int h = (int) Math.ceil(BTN_W_DP * density);
        final long key = ((long) neonCircle << 32) ^ (neonLine & 0xFFFFFFFFL) ^ ((long) w << 16) ^ h;
        if (sCircles != null && sCirclesKey == key) return sCircles;
        final Bitmap bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888);
        final Canvas c = new Canvas(bmp);
        final float rad = BTN_W_DP * density / 2f;
        final float[] xs = {rad, callsWPx - rad};
        for (int i = 0; i < 2; i++) {
            circlePaint.setStyle(Paint.Style.FILL);
            circlePaint.setColor(i == 0 ? neonCircle : neonCircleCall);
            c.drawCircle(xs[i], rad, rad, circlePaint);
            circlePaint.setStyle(Paint.Style.STROKE);
            circlePaint.setStrokeWidth(density);
            circlePaint.setColor(neonLine);
            c.drawCircle(xs[i], rad, rad - density / 2f, circlePaint);
        }
        sCircles = bmp;
        sCirclesKey = key;
        return bmp;
    }

    /** Calls + chevron in one step: at most one width update and one invalidate. */
    public void setMode(boolean calls, boolean chevron) {
        if (calls == callsVisible && chevron == chevronVisible) return;
        callsVisible = calls;
        chevronVisible = chevron;
        updateWidth();
        relayoutCoords();
        invalidate();
    }

    /** Chevron for rows without call buttons. */
    public void setChevronVisible(boolean v) {
        if (v == chevronVisible) return;
        chevronVisible = v;
        updateWidth();
        relayoutCoords();
        invalidate();
    }

    public void setCallListeners(@Nullable Runnable voice, @Nullable Runnable video) {
        onVoice = voice;
        onVideo = video;
    }

    public boolean hasBadge() { return count > 0; }

    // ═════════════════════════════════════════════════════════════════════════
    // Measure / layout / draw
    // ═════════════════════════════════════════════════════════════════════════

    private float contentW() {
        // Neon reserves the call-strip width for chevron rows too, so a late "verified" never re-measures the row.
        final boolean reserve = callsVisible || chevronVisible;
        return Math.max(badgeW, reserve ? callsWPx : 0f);
    }

    @Override
    protected void onMeasure(int widthMeasureSpec, int heightMeasureSpec) {
        curW = (int) Math.ceil(contentW());
        setMeasuredDimension(resolveSize(curW, widthMeasureSpec), resolveSize(fixedH, heightMeasureSpec));
    }

    @Override
    protected void onSizeChanged(int w, int h, int oldw, int oldh) {
        super.onSizeChanged(w, h, oldw, oldh);
        relayoutCoords();
    }

    private float contentH() { return badgeH + (callsVisible ? callsMarginPx + callsHPx : 0f); }

    private void relayoutCoords() {
        final int w = getWidth();
        final int h = getHeight();
        if (w <= 0 || h <= 0) return;

        if (!com.callx.app.ui.NeonTheme.ON) {
            final float y0 = (h - contentH()) / 2f;
            if (badgeW > 0f) {
                pill.set(w - badgeW, y0, w, y0 + badgeH);
                badgeTextX = pill.centerX();
                badgeTextY = y0 + badgeH / 2f - textAscentDescentMid;
            }
            callsTop = y0 + badgeH + callsMarginPx;
            final float l = w - callsWPx;
            videoX = Math.round(l + BTN_W_DP * density / 2f - iconPx / 2f);
            phoneX = Math.round(l + BTN_W_DP * density * 1.5f + BTN_GAP_DP * density - iconPx / 2f);
            iconY  = Math.round(callsTop + callsHPx / 2f - iconPx / 2f);
            midX = l + BTN_W_DP * density + BTN_GAP_DP * density / 2f;
            return;
        }

        // badge: bottom-right corner, overlapping the phone button / under the chevron
        if (badgeW > 0f) {
            pill.set(w - badgeW, h - badgeH, w, h);
            badgeTextX = pill.centerX();
            badgeTextY = h - badgeH / 2f - textAscentDescentMid;
        }

        final float btnW = BTN_W_DP * density;
        final float gap = BTN_GAP_DP * density;
        final float left = w - callsWPx;
        callsTop = (h - callsHPx) / 2f;
        videoX = Math.round(left + btnW / 2f - iconPx / 2f);
        phoneX = Math.round(left + btnW + gap + btnW / 2f - iconPx / 2f);
        iconY  = Math.round(h / 2f - iconPx / 2f);
        midX = left + btnW + gap / 2f;
    }

    @Override
    protected void onDraw(Canvas canvas) {
        final float cy = getHeight() / 2f;
        final float w = getWidth();
        if (callsVisible && !com.callx.app.ui.NeonTheme.ON) {
            if (videoBmp != null) canvas.drawBitmap(videoBmp, videoX, iconY, null);
            if (phoneBmp != null) canvas.drawBitmap(phoneBmp, phoneX, iconY, null);
        } else if (callsVisible) {
            final float rad = BTN_W_DP * density / 2f;
            canvas.drawBitmap(circles(), w - callsWPx, cy - rad, null);
            if (videoBmp != null) canvas.drawBitmap(videoBmp, videoX, iconY, null);
            if (phoneBmp != null) canvas.drawBitmap(phoneBmp, phoneX, iconY, null);
        } else if (chevronVisible) {
            final float x = w - 12f * density;
            final float a = 6f * density;
            canvas.drawLine(x, cy - a, x + a, cy, chevronPaint);
            canvas.drawLine(x + a, cy, x, cy + a, chevronPaint);
        }
        if (badgeW > 0f && !label.isEmpty()) {
            canvas.drawRoundRect(pill, badgeRadiusPx, badgeRadiusPx, badgePaint);
            canvas.drawText(label, badgeTextX, badgeTextY, textPaint);
        }
    }

    // ═════════════════════════════════════════════════════════════════════════
    // Touch — only the call strip is interactive
    // ═════════════════════════════════════════════════════════════════════════

    @Override
    public boolean onTouchEvent(MotionEvent e) {
        switch (e.getActionMasked()) {
            case MotionEvent.ACTION_DOWN: {
                final float y = e.getY();
                touchOnCalls = callsVisible && y >= callsTop && y <= callsTop + callsHPx;
                if (!touchOnCalls) return false;          // let the row handle click / long-click
                touchDown = true;
                return true;
            }
            case MotionEvent.ACTION_CANCEL:
                touchDown = false;
                touchOnCalls = false;
                return true;
            case MotionEvent.ACTION_UP:
                if (touchDown) {
                    touchDown = false;
                    touchOnCalls = false;
                    performClick();
                    final boolean video = e.getX() < midX;
                    if (video) { if (onVideo != null) onVideo.run(); }
                    else if (onVoice != null) onVoice.run();
                }
                return true;
            default:
                return touchOnCalls;
        }
    }

    @Override
    public boolean performClick() {
        super.performClick();
        return true;
    }

    @Override
    public boolean hasOverlappingRendering() {
        return false;
    }
}
