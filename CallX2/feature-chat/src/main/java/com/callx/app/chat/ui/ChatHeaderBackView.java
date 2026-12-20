package com.callx.app.chat.ui;

import android.content.Context;
import android.content.res.Configuration;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.drawable.Drawable;
import android.util.AttributeSet;
import android.view.View;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.core.content.ContextCompat;

import com.callx.app.chat.R;

/**
 * v1063 — the header's back circle as ONE leaf view (was ImageButton + circle GradientDrawable background +
 * tint ColorStateList + borderless RippleDrawable foreground).
 *
 *  - fixed 44dp circle painted with one Paint, arrow = process-wide pre-tinted bitmap (rasterised once per
 *    day/night per process) -> onDraw = drawCircle + drawBitmap, zero allocation;
 *  - click / pressed / sound / accessibility click action come from the stock View machinery
 *    (clickable + performClick); pressed feedback = translucent circle overlay (no RippleDrawable animator);
 *  - a11y: contentDescription "Back", class Button.
 */
public final class ChatHeaderBackView extends View {

    private static final float CIRCLE_DP = 44f;

    // [0] = day, [1] = night; sArrowDensity invalidates both (density never changes in-process, kept for safety)
    private static final Bitmap[] sArrow = new Bitmap[2];
    private static int sArrowDensity = -1;

    private final int circlePx;
    private final Paint bgPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint pressPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    @Nullable private Bitmap arrow;
    // geometry precomputed on size / arrow change (onDraw = 1-2 drawCircle + 1 drawBitmap, no arithmetic)
    private float cx, cy, radius, arrowX, arrowY;

    public ChatHeaderBackView(@NonNull Context c) { this(c, null); }

    public ChatHeaderBackView(@NonNull Context c, @Nullable AttributeSet a) {
        super(c, a);
        circlePx = Math.round(CIRCLE_DP * c.getResources().getDisplayMetrics().density);
        pressPaint.setColor(0x26808080);   // same neutral overlay as ChatHeaderActionsView
        setClickable(true);
        setFocusable(true);
        setContentDescription("Back");
        applyColors();
    }

    /** v1475: false in Normal display mode (static header bar) -> no grey circle behind the arrow. */
    private boolean circleBg = true;

    public void setCircleBackground(boolean on) {
        if (circleBg == on) return;
        circleBg = on;
        invalidate();
    }

    /** Re-resolves day/night colours (ChatNightModeRefresher). */
    public void refreshColors() {
        applyColors();
        invalidate();
    }

    private void applyColors() {
        final Context c = getContext();
        bgPaint.setColor(ChatHeaderColors.fill(c));
        arrow = arrowBitmap(c);
        updateGeometry();
    }

    private void updateGeometry() {
        cx = getWidth() / 2f;
        cy = getHeight() / 2f;
        radius = Math.min(getWidth(), getHeight()) / 2f;
        final Bitmap a = arrow;
        if (a != null) { arrowX = cx - a.getWidth() / 2f; arrowY = cy - a.getHeight() / 2f; }
    }

    @Override
    protected void onSizeChanged(int w, int h, int ow, int oh) {
        super.onSizeChanged(w, h, ow, oh);
        updateGeometry();
    }

    /** Pre-draw on a background thread (called from IconTintCache.prewarmChatInput). */
    static void prewarm(Context c) {
        ChatHeaderColors.prewarm(c);
        arrowBitmap(c);
    }

    @Nullable
    private static Bitmap arrowBitmap(Context c) {
        final int night = (c.getResources().getConfiguration().uiMode
                & Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES ? 1 : 0;
        final int dens = Math.round(c.getResources().getDisplayMetrics().density * 100f);
        synchronized (ChatHeaderBackView.class) {
            if (sArrowDensity != dens) { sArrow[0] = sArrow[1] = null; sArrowDensity = dens; }
            final Bitmap hit = sArrow[night];
            if (hit != null && !hit.isRecycled()) return hit;
            final Drawable src = ContextCompat.getDrawable(c, R.drawable.ic_chat_back_arrow);
            if (src == null) return null;
            final Drawable d = src.mutate();
            d.setTint(ContextCompat.getColor(c, R.color.text_primary));
            final int w = Math.max(1, d.getIntrinsicWidth());
            final int h = Math.max(1, d.getIntrinsicHeight());
            final Bitmap b = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888);
            d.setBounds(0, 0, w, h);
            d.draw(new Canvas(b));
            sArrow[night] = b;
            return b;
        }
    }

    @Override
    protected void onMeasure(int wSpec, int hSpec) {
        setMeasuredDimension(resolveSize(circlePx + getPaddingLeft() + getPaddingRight(), wSpec),
                resolveSize(circlePx + getPaddingTop() + getPaddingBottom(), hSpec));
    }

    @Override
    public boolean hasOverlappingRendering() { return false; }

    @Override
    protected void drawableStateChanged() {
        super.drawableStateChanged();
        invalidate();   // pressed overlay
    }

    @Override
    protected void onDraw(@NonNull Canvas canvas) {
        if (circleBg) canvas.drawCircle(cx, cy, radius, bgPaint);
        if (isPressed()) canvas.drawCircle(cx, cy, radius, pressPaint);
        final Bitmap a = arrow;
        if (a != null) canvas.drawBitmap(a, arrowX, arrowY, null);
    }

    @Override
    public CharSequence getAccessibilityClassName() { return android.widget.Button.class.getName(); }
}
