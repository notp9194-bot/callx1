package com.callx.app.chat.ui;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Rect;
import android.os.Bundle;
import android.util.AttributeSet;
import android.view.MotionEvent;
import android.view.SoundEffectConstants;
import android.view.View;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.core.content.ContextCompat;
import androidx.core.view.ViewCompat;
import androidx.core.view.accessibility.AccessibilityNodeInfoCompat;
import androidx.customview.widget.ExploreByTouchHelper;

import com.callx.app.chat.R;

import java.util.List;

/**
 * v1062 — the header's right-hand action circles (voice call, video call, ⋮ menu) in ONE leaf view.
 *
 * Replaces 3 x (ImageButton + circle shape background + ImageView tint filter + borderless RippleDrawable foreground)
 * with a single view that paints 3 filled circles + 3 pre-tinted icons straight onto the canvas:
 *  - 2 fewer views in the header tree, no per-button background/foreground/tint objects;
 *  - pressed feedback = a translucent circle overlay (no RippleDrawable / RenderThread animator);
 *  - onDraw() allocates nothing (3 drawCircle + 3 Drawable.draw, paints/drawables built once);
 *  - the layout never changes after setup (only {@link #setCallsVisible} for groups, called once).
 *
 * Touch: whole stride (44dp circle + half of each 8dp gap) is the hit area of its slot. {@link #setOnActionDownListener}
 * fires on ACTION_DOWN (used to build the ⋮ popup ~100 ms before the click), {@link #setOnActionClickListener} on a
 * completed tap. Accessibility: three virtual nodes (ExploreByTouchHelper) with proper labels + click actions.
 * The ⋮ popup anchors to this view; the ⋮ circle is its right-most slot, so END-aligned drop-down is identical.
 */
public final class ChatHeaderActionsView extends View {

    public static final int ACTION_VOICE = 0;
    public static final int ACTION_VIDEO = 1;
    public static final int ACTION_MORE = 2;

    public interface ActionCallback { void run(int action); }

    private static final float CIRCLE_DP = 44f;
    private static final float GAP_DP = 8f;

    private final float circlePx, gapPx, stridePx;
    private final Paint bgPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint pressPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    // v1063 PERF: icons are process-wide pre-tinted bitmaps (IconTintCache) -> no per-open getDrawable/mutate/setTint,
    // onDraw = drawBitmap. iconX/iconY are per-SLOT top-left positions computed in updateIconBounds().
    private final Bitmap[] icons = new Bitmap[3];
    private final int[] iconSizePx = new int[3];
    private final float[] iconX = new float[3];
    private final float[] iconY = new float[3];
    private final String[] labels = { "Voice call", "Video call", "More options" };

    private boolean callsVisible = true;
    private boolean rtl;
    private int pressedSlot = -1;
    @Nullable private ActionCallback clickCb, downCb;

    public ChatHeaderActionsView(@NonNull Context c) { this(c, null); }

    public ChatHeaderActionsView(@NonNull Context c, @Nullable AttributeSet a) {
        super(c, a);
        final float d = c.getResources().getDisplayMetrics().density;
        circlePx = CIRCLE_DP * d;
        gapPx = GAP_DP * d;
        stridePx = circlePx + gapPx;

        // same icon boxes as the old ImageButtons: 44dp circle - padding (11dp / 10dp / 10dp)
        iconSizePx[ACTION_VOICE] = Math.round(22f * d);
        iconSizePx[ACTION_VIDEO] = Math.round(24f * d);
        iconSizePx[ACTION_MORE] = Math.round(24f * d);

        pressPaint.setColor(0x26808080);   // neutral translucent overlay: reads on both light and dark surfaces
        applyColors();

        // v1064 PERF: no ExploreByTouchHelper (AccessibilityManager lookup + delegate) unless an a11y service is on;
        // it is created lazily in onAttachedToWindow (service already enabled) or getAccessibilityNodeProvider().
        setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_YES);
    }

    private void applyColors() {
        final Context c = getContext();
        bgPaint.setColor(ChatHeaderColors.fill(c));
        // IconTintCache keys on day/night, so after a uiMode flip this returns the matching bitmap (drawn once).
        icons[ACTION_VOICE] = IconTintCache.get(c, R.drawable.ic_phone, R.color.text_primary, iconSizePx[ACTION_VOICE]);
        icons[ACTION_VIDEO] = IconTintCache.get(c, R.drawable.ic_video_call, R.color.text_primary, iconSizePx[ACTION_VIDEO]);
        icons[ACTION_MORE] = IconTintCache.get(c, R.drawable.ic_more_vert, R.color.text_primary, iconSizePx[ACTION_MORE]);
    }

    // ─────────────────────────────────────────────────────────────────────
    // API
    // ─────────────────────────────────────────────────────────────────────

    public void setOnActionClickListener(@Nullable ActionCallback cb) { clickCb = cb; }

    public void setOnActionDownListener(@Nullable ActionCallback cb) { downCb = cb; }

    /** Group chats hide voice/video (they live in the ⋮ menu). Call once during setup; relayouts only if it changed. */
    public void setCallsVisible(boolean visible) {
        if (callsVisible == visible) return;
        callsVisible = visible;
        pressedSlot = -1;
        requestLayout();
        invalidate();
        if (a11y != null) a11y.invalidateRoot();
    }

    /** v1475: false in Normal display mode (static header bar) -> icons sit directly on the bar, no grey circles. */
    private boolean circleBg = true;

    public void setCircleBackground(boolean on) {
        if (circleBg == on) return;
        circleBg = on;
        invalidate();
    }

    /** Re-resolves day/night colours after a uiMode flip (ChatNightModeRefresher). */
    public void refreshColors() {
        applyColors();
        invalidate();
    }

    private int slotCount() { return callsVisible ? 3 : 1; }

    /** Left edge of a slot's circle. RTL mirrors the row (slot 0 = voice sits at the RIGHT edge, ⋮ at the left). */
    private float slotLeft(int slot) {
        return rtl ? getWidth() - getPaddingRight() - circlePx - slot * stridePx
                   : getPaddingLeft() + slot * stridePx;
    }

    /** v1062 PERF: icon bounds are computed here (layout / direction change), NOT in onDraw (was 3 setBounds per frame). */
    private void updateIconBounds() {
        final float r = circlePx / 2f;
        final int cy = Math.round(getPaddingTop() + r);
        for (int i = 0; i < slotCount(); i++) {
            final int action = actionAt(i);
            final int cx = Math.round(slotLeft(i) + r);
            final int half = iconSizePx[action] / 2;
            iconX[i] = cx - half;
            iconY[i] = cy - half;
        }
    }

    private void applyDirection(boolean isRtl) {
        if (rtl == isRtl) return;
        rtl = isRtl;
        updateIconBounds();
        invalidate();
        if (a11y != null) a11y.invalidateRoot();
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
        final android.view.accessibility.AccessibilityManager am = (android.view.accessibility.AccessibilityManager)
                getContext().getSystemService(Context.ACCESSIBILITY_SERVICE);
        if (am != null && am.isEnabled()) ensureA11y();
    }

    @Override
    protected void onLayout(boolean changed, int l, int t, int r, int b) {
        super.onLayout(changed, l, t, r, b);
        updateIconBounds();
    }

    /** Action id shown in a slot: [voice, video, more] or just [more]. */
    private int actionAt(int slot) { return callsVisible ? slot : ACTION_MORE; }

    // ─────────────────────────────────────────────────────────────────────
    // Measure / draw
    // ─────────────────────────────────────────────────────────────────────

    @Override
    protected void onMeasure(int wSpec, int hSpec) {
        final int n = slotCount();
        final int w = Math.round(n * circlePx + (n - 1) * gapPx);
        setMeasuredDimension(resolveSize(w + getPaddingLeft() + getPaddingRight(), wSpec),
                resolveSize(Math.round(circlePx) + getPaddingTop() + getPaddingBottom(), hSpec));
    }

    @Override
    public boolean hasOverlappingRendering() { return false; }

    @Override
    protected void onDraw(@NonNull Canvas canvas) {
        final float r = circlePx / 2f;
        final float cy = getPaddingTop() + r;
        final int n = slotCount();
        for (int i = 0; i < n; i++) {
            final float cx = slotLeft(i) + r;
            if (circleBg) canvas.drawCircle(cx, cy, r, bgPaint);
            if (i == pressedSlot) canvas.drawCircle(cx, cy, r, pressPaint);
            final Bitmap ic = icons[actionAt(i)];
            if (ic != null) canvas.drawBitmap(ic, iconX[i], iconY[i], null);   // position set in updateIconBounds()
        }
    }

    // ─────────────────────────────────────────────────────────────────────
    // Touch
    // ─────────────────────────────────────────────────────────────────────

    private int slotAt(float x, float y) {
        if (y < 0 || y > getHeight()) return -1;
        final float rel = rtl ? (getWidth() - getPaddingRight() - x) : (x - getPaddingLeft());
        if (rel < 0) return -1;
        final int slot = (int) (rel / stridePx);   // circle + its trailing gap = one hit zone
        return slot < slotCount() ? slot : -1;
    }

    @Override
    public boolean onTouchEvent(MotionEvent ev) {
        switch (ev.getActionMasked()) {
            case MotionEvent.ACTION_DOWN: {
                final int slot = slotAt(ev.getX(), ev.getY());
                if (slot < 0) return false;
                pressedSlot = slot;
                if (getParent() != null) getParent().requestDisallowInterceptTouchEvent(true);
                invalidate();
                if (downCb != null) downCb.run(actionAt(slot));
                return true;
            }
            case MotionEvent.ACTION_MOVE: {
                if (pressedSlot >= 0 && slotAt(ev.getX(), ev.getY()) != pressedSlot) {
                    pressedSlot = -1;
                    invalidate();
                }
                return true;
            }
            case MotionEvent.ACTION_UP: {
                final int slot = pressedSlot;
                if (slot >= 0) {
                    pressedSlot = -1;
                    invalidate();
                    performAction(actionAt(slot));
                }
                return true;
            }
            case MotionEvent.ACTION_CANCEL:
                if (pressedSlot >= 0) { pressedSlot = -1; invalidate(); }
                return true;
            default:
                return super.onTouchEvent(ev);
        }
    }

    private void performAction(int action) {
        playSoundEffect(SoundEffectConstants.CLICK);
        if (clickCb != null) clickCb.run(action);
    }

    // ─────────────────────────────────────────────────────────────────────
    // Accessibility: one virtual node per visible circle
    // ─────────────────────────────────────────────────────────────────────

    @Override
    public boolean dispatchHoverEvent(@NonNull MotionEvent event) {
        return (a11y != null && a11y.dispatchHoverEvent(event)) || super.dispatchHoverEvent(event);
    }

    /** An a11y service asking for the node tree = the moment the virtual nodes are needed. */
    @Override
    public android.view.accessibility.AccessibilityNodeProvider getAccessibilityNodeProvider() {
        final androidx.core.view.accessibility.AccessibilityNodeProviderCompat p =
                ensureA11y().getAccessibilityNodeProvider(this);
        return p != null ? (android.view.accessibility.AccessibilityNodeProvider) p.getProvider()
                         : super.getAccessibilityNodeProvider();
    }

    private ExploreByTouchHelper ensureA11y() {
        if (a11y == null) {
            a11y = new ExploreByTouchHelper(this) {
                @Override protected int getVirtualViewAt(float x, float y) {
                    final int s = slotAt(x, y);
                    return s >= 0 ? s : INVALID_ID;
                }

                @Override protected void getVisibleVirtualViews(List<Integer> ids) {
                    for (int i = 0; i < slotCount(); i++) ids.add(i);
                }

                @Override protected void onPopulateNodeForVirtualView(int id, @NonNull AccessibilityNodeInfoCompat node) {
                    final int left = Math.round(slotLeft(id));
                    node.setContentDescription(labels[actionAt(id)]);
                    node.setClassName(android.widget.Button.class.getName());
                    node.addAction(AccessibilityNodeInfoCompat.ACTION_CLICK);
                    node.setBoundsInParent(new Rect(left, getPaddingTop(), left + Math.round(circlePx),
                            getPaddingTop() + Math.round(circlePx)));
                }

                @Override protected boolean onPerformActionForVirtualView(int id, int action, @Nullable Bundle args) {
                    if (action == AccessibilityNodeInfoCompat.ACTION_CLICK && id >= 0 && id < slotCount()) {
                        performAction(actionAt(id));
                        return true;
                    }
                    return false;
                }
            };
            ViewCompat.setAccessibilityDelegate(this, a11y);
        }
        return a11y;
    }

    @Nullable private ExploreByTouchHelper a11y;
}
