package com.callx.app.chat.ui;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.RectF;
import android.util.AttributeSet;
import android.view.View;
import android.view.ViewGroup;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.core.content.ContextCompat;

import com.callx.app.chat.R;

/**
 * v1064 — the whole floating chat header as ONE flat, single-pass ViewGroup.
 *
 * Replaces: toolbar LinearLayout -> [back, pill LinearLayout(0dp+weight) -> [avatar, text], actions]
 * (2 nested LinearLayouts, 2 weight children that LinearLayout measures twice, pill GradientDrawable background)
 * with: this bar -> [back, avatar, text, actions]  (depth 2, every child measured exactly ONCE, pill painted here).
 *
 * Children are matched by order (see activity_chat.xml): 0 = back, 1 = avatar, 2 = name/status text, 3 = actions.
 * Geometry is identical to v1062/v1063:
 *   paddings 10dp / 8dp (top padding also carries the status-bar inset), back 44dp, 8dp gap, pill 52dp high
 *   (paddingStart 6dp, paddingEnd 12dp, avatar 42dp, 10dp gap to text), 8dp gap, actions 44dp high.
 * RTL: the row is mirrored.
 */
public final class ChatHeaderBar extends ViewGroup {

    private final int backPx, gapPx, pillHPx, pillPadStartPx, pillPadEndPx, avatarPx, textGapPx, actionsHPx, pillRadiusPx;
    private final int staticRowPx, basePadPx, dividerPx;   // v1477: static bar row = 56dp (no pill -> no 52dp+16dp)
    // v1478 PERF: allocated lazily - a chat open creates ONLY the set its mode needs (pill+rect for the floating
    // capsule, bar+divider paints for the static bar), never both.
    private Paint pillPaint;
    private RectF pillRect;
    /** Owned by ChatHeaderMode (list clip listener) - lives and dies with the header, so no static map is needed. */
    ChatHeaderMode.ClipList listClip;
    private boolean pillValid;

    public ChatHeaderBar(@NonNull Context c) { this(c, null); }

    public ChatHeaderBar(@NonNull Context c, @Nullable AttributeSet a) {
        super(c, a);
        final float d = c.getResources().getDisplayMetrics().density;
        backPx = Math.round(44f * d);
        gapPx = Math.round(8f * d);
        pillHPx = Math.round(52f * d);
        pillPadStartPx = Math.round(6f * d);
        pillPadEndPx = Math.round(12f * d);
        avatarPx = Math.round(42f * d);
        textGapPx = Math.round(10f * d);
        actionsHPx = Math.round(44f * d);
        pillRadiusPx = Math.round(28f * d);
        staticRowPx = Math.round(56f * d);
        basePadPx = Math.round(8f * d);
        dividerPx = 1;   // hairline, always exactly 1px
        // v1065 (advanced): ViewGroup keeps WILL_NOT_DRAW (default) -> no onDraw/background step; dispatchDraw() is
        // still invoked on the skip-draw path and paints the pill. Paddings are only for layout and every child
        // lies inside the bar, so the per-draw clipRect(padding) / per-child clip are pure overhead -> off.
        setClipToPadding(false);
        setClipChildren(false);
        setMotionEventSplittingEnabled(false);   // single-pointer widget: skip the split-touch bookkeeping
    }

    // children resolved ONCE (was getChildAt() x4 in every measure + layout pass)
    private View vBack, vAvatar, vText, vActions;

    @Override
    protected void onFinishInflate() {
        super.onFinishInflate();
        vBack = getChildCount() > 0 ? getChildAt(0) : null;
        vAvatar = getChildCount() > 1 ? getChildAt(1) : null;
        vText = getChildCount() > 2 ? getChildAt(2) : null;
        vActions = getChildCount() > 3 ? getChildAt(3) : null;
        applyStaticChildren();   // v1475: children inflate after setStaticBar() may already have been called
    }

    // ── STATIC header bar (chat "Normal" display mode) ─────────────────────────────────────────────────────
    // Normal mode = the classic full-width solid header glued to the top (back arrow, avatar, name + status,
    // call / video / ⋮ icons directly on the bar, hairline divider). Immersive (full-screen) mode = the floating
    // capsule header (pill + grey circles), unchanged. Same children / ids in both.
    // v1477 PERF (static only): row is 56dp (was 52dp pill + 16dp padding = 68dp) -> less overdraw, more chat room;
    // no pill maths in onLayout, no pill colour work on day/night flip; bar colour comes from the 2-slot
    // ChatHeaderColors cache (no getColor per open / flip); two NON-overlapping rects (bar + hairline), zero allocation.
    private boolean staticBar;
    private Paint barPaint, dividerPaint;   // lazy (static mode only)

    public boolean isStaticBar() { return staticBar; }

    /** Height of the static bar in px (below the status bar; Normal mode has no extra top inset). */
    public int staticHeightPx() { return staticRowPx; }

    /** true = Normal mode (solid full-width bar), false = Immersive mode (floating capsule). No-op when unchanged. */
    public void setStaticBar(boolean on) {
        if (staticBar == on) return;
        staticBar = on;
        applyStaticChildren();
        if (on) {
            if (barPaint == null) { barPaint = new Paint(); dividerPaint = new Paint(); dividerPaint.setColor(0x33808080); }
            barPaint.setColor(ChatHeaderColors.bar(getContext()));
        } else if (pillPaint != null) {
            pillPaint.setColor(ChatHeaderColors.fill(getContext()));   // flips were skipped while static
        }
        if (isLaidOut()) {   // before the first layout the pending first measure already picks the new height up
            requestLayout();   // height 68dp <-> 56dp
            invalidate();
        }
    }

    private void applyStaticChildren() {
        if (vBack instanceof ChatHeaderBackView) ((ChatHeaderBackView) vBack).setCircleBackground(!staticBar);
        if (vActions instanceof ChatHeaderActionsView) ((ChatHeaderActionsView) vActions).setCircleBackground(!staticBar);
    }

    /** Day/night flip: recolour the bar (static) or the pill (floating) in place. */
    public void refreshColors() {
        final Context ctx = getContext();
        if (staticBar) {
            final int b = ChatHeaderColors.bar(ctx);
            if (barPaint.getColor() == b) return;
            barPaint.setColor(b);
            invalidate();
            return;
        }
        if (pillPaint == null) return;   // not drawn yet: created with the current colour on first draw
        final int c = ChatHeaderColors.fill(ctx);
        if (pillPaint.getColor() == c) return;   // v1097: same colour -> no repaint
        pillPaint.setColor(c);
        invalidate();
    }

    @Override
    public boolean hasOverlappingRendering() { return false; }

    // ── measure ─────────────────────────────────────────────────────────────

    private View child(int i) {
        switch (i) {
            case 0: return vBack;
            case 1: return vAvatar;
            case 2: return vText;
            default: return vActions;
        }
    }

    private static boolean shown(@Nullable View v) { return v != null && v.getVisibility() != GONE; }

    @Override
    protected void onMeasure(int wSpec, int hSpec) {
        final int w = MeasureSpec.getSize(wSpec);
        final int padL = getPaddingLeft(), padR = getPaddingRight();
        final View back = child(0), avatar = child(1), text = child(2), actions = child(3);

        if (shown(back)) back.measure(MeasureSpec.makeMeasureSpec(backPx, MeasureSpec.EXACTLY),
                MeasureSpec.makeMeasureSpec(backPx, MeasureSpec.EXACTLY));
        int actionsW = 0;
        if (shown(actions)) {
            actions.measure(MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED),
                    MeasureSpec.makeMeasureSpec(actionsHPx, MeasureSpec.EXACTLY));
            actionsW = actions.getMeasuredWidth();
        }
        if (shown(avatar)) avatar.measure(MeasureSpec.makeMeasureSpec(avatarPx, MeasureSpec.EXACTLY),
                MeasureSpec.makeMeasureSpec(avatarPx, MeasureSpec.EXACTLY));

        final int pillL = padL + (shown(back) ? backPx + gapPx : 0);
        final int pillR = w - padR - (shown(actions) ? actionsW + gapPx : 0);
        if (shown(text)) {
            final int textW = Math.max(0, pillR - pillPadEndPx - (pillL + pillPadStartPx
                    + (shown(avatar) ? avatarPx + textGapPx : 0)));
            text.measure(MeasureSpec.makeMeasureSpec(textW, MeasureSpec.EXACTLY),
                    MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED));
        }
        final int h = staticBar
                ? Math.max(0, getPaddingTop() - basePadPx) + staticRowPx   // keeps any status-bar inset, drops the 8dp pill padding
                : getPaddingTop() + getPaddingBottom() + pillHPx;
        setMeasuredDimension(resolveSize(w, wSpec), resolveSize(h, hSpec));
    }

    // ── layout ──────────────────────────────────────────────────────────────

    @Override
    protected void onLayout(boolean changed, int l, int t, int r, int b) {
        final int w = r - l;
        final boolean rtl = getLayoutDirection() == LAYOUT_DIRECTION_RTL;
        final int padL = getPaddingLeft(), padR = getPaddingRight();
        final int rowH = staticBar ? staticRowPx : pillHPx;
        final int rowTop = staticBar ? Math.max(0, getPaddingTop() - basePadPx) : getPaddingTop();   // row is rowH tall
        final View back = child(0), avatar = child(1), text = child(2), actions = child(3);
        final int actionsW = shown(actions) ? actions.getMeasuredWidth() : 0;

        // LTR coordinates, mirrored by place() when rtl
        if (shown(back)) place(back, padL, rowTop + (rowH - backPx) / 2, w, rtl);
        final int pillL = padL + (shown(back) ? backPx + gapPx : 0);
        final int pillR = w - padR - (shown(actions) ? actionsW + gapPx : 0);
        if (shown(actions)) place(actions, w - padR - actionsW, rowTop + (rowH - actionsHPx) / 2, w, rtl);

        int x = pillL + pillPadStartPx;
        if (shown(avatar)) {
            place(avatar, x, rowTop + (rowH - avatarPx) / 2, w, rtl);
            x += avatarPx + textGapPx;
        }
        if (shown(text)) {
            place(text, x, rowTop + (rowH - text.getMeasuredHeight()) / 2, w, rtl);
        }
        if (staticBar) return;   // v1477: no pill rect / radius maths in the static bar
        // pill rect (mirrored for RTL)
        final float left = rtl ? w - pillR : pillL;
        final float right = rtl ? w - pillL : pillR;
        if (pillRect == null) pillRect = new RectF();
        pillRect.set(left, rowTop, right, rowTop + pillHPx);
        pillValid = right > left;
        pillRadius = Math.min(pillRadiusPx, pillRect.height() / 2f);   // GradientDrawable clamps the same way
    }
    private float pillRadius;

    private static void place(View v, int xLtr, int y, int parentW, boolean rtl) {
        final int vw = v.getMeasuredWidth(), vh = v.getMeasuredHeight();
        final int x = rtl ? parentW - xLtr - vw : xLtr;
        v.layout(x, y, x + vw, y + vh);
    }

    // ── draw ────────────────────────────────────────────────────────────────

    @Override
    protected void dispatchDraw(@NonNull Canvas canvas) {
        if (staticBar) {
            // v1475: solid bar over the full header area (incl. status-bar padding) + 1px bottom divider; no pill.
            final int w = getWidth(), h = getHeight();
            canvas.drawRect(0, 0, w, h - dividerPx, barPaint);
            canvas.drawRect(0, h - dividerPx, w, h, dividerPaint);
        } else if (pillValid) {
            if (pillPaint == null) {
                pillPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
                pillPaint.setColor(ChatHeaderColors.fill(getContext()));
            }
            canvas.drawRoundRect(pillRect, pillRadius, pillRadius, pillPaint);
        }
        super.dispatchDraw(canvas);
    }

    // ── layout params (XML children only need width/height + id) ────────────

    @Override
    protected boolean checkLayoutParams(ViewGroup.LayoutParams p) { return p instanceof MarginLayoutParams; }

    @Override
    protected LayoutParams generateDefaultLayoutParams() {
        return new MarginLayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT);
    }

    @Override
    public LayoutParams generateLayoutParams(AttributeSet attrs) { return new MarginLayoutParams(getContext(), attrs); }

    @Override
    protected LayoutParams generateLayoutParams(LayoutParams p) { return new MarginLayoutParams(p); }
}
