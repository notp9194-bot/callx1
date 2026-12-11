package com.callx.app.chat.ui;

import android.animation.Animator;
import android.animation.AnimatorListenerAdapter;
import android.animation.ValueAnimator;
import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Rect;
import android.util.AttributeSet;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewConfiguration;
import android.view.animation.DecelerateInterpolator;
import android.view.animation.OvershootInterpolator;

import androidx.core.content.ContextCompat;

import com.callx.app.chat.R;

/**
 * PERF (icon-bar merge pass): combines what used to be four separate
 * ImageButtons — btn_attach, btn_camera, btn_mic, btn_send, each with its
 * own background drawable / ripple / property animator — into a SINGLE
 * Canvas-drawn view. Two wins:
 *
 *  1. Four measured+laid-out views collapse to one. Every capsule resize
 *     (keyboard show/hide, line-count change) used to re-measure all four.
 *
 *  2. The old "attach/camera shrink away as you type" animation
 *     (see git history of ChatActivity#animateIconTo) called
 *     icon.setLayoutParams(lp) on EVERY animation frame for two views —
 *     i.e. up to ~40 full ConstraintLayout re-measure/re-layout passes of
 *     ll_input_row per single expand/collapse cycle. Here the shrink/fade
 *     is pure Canvas paint (invalidate-only, like the capsule's own
 *     clipBounds reveal trick), and the view's *measured* width changes
 *     exactly once per cycle — snapped to full width right before an
 *     expand-fade-in (so icons have room to appear) or snapped to
 *     collapsed width right after a collapse-fade-out finishes (so nothing
 *     visibly jumps).
 *
 * Mic press/drag-to-record semantics (see ChatMediaController) are
 * preserved by forwarding raw touch events for the mic/send slot to a
 * {@link MicTouchListener}, and by exposing a standard bean property
 * (get/setMicIconScale) so the existing ObjectAnimator-based scale-bounce
 * code keeps working unchanged, just retargeted at this view.
 */
public class ChatIconBarView extends View {
    // PERF: shared instance — no interpolator allocation per collapse.
    private static final DecelerateInterpolator COLLAPSE_DECELERATE = new DecelerateInterpolator();


    public interface MicTouchListener {
        boolean onMicTouch(View v, MotionEvent event);
    }

    private static final float SLOT_DP = 34f;
    private static final float GAP_DP = 4f;
    private static final float ICON_INSET_DP = 6f;
    private static final OvershootInterpolator EXPAND_OVERSHOOT = new OvershootInterpolator(2.2f);

    private final float density = getResources().getDisplayMetrics().density;
    private final int slotSizePx = Math.round(SLOT_DP * density);
    private final int gapPx = Math.round(GAP_DP * density);
    private final int iconInsetPx = Math.round(ICON_INSET_DP * density);
    private final int touchSlopPx;

    // v1030: the mic/send circle is DETACHED from the capsule (WhatsApp / modern-messenger layout): it hangs off the
    // capsule's right edge, as thick as the capsule's single-row height, and takes the chat's sent-bubble colour.
    // The attach/camera/schedule icons stay inside the capsule. One view still owns all touch + animation logic.
    private static final float OUTSIDE_GAP_DP = 8f;
    private static final float INNER_RIGHT_PAD_DP = 4f;
    private final int outsideGapPx = Math.round(OUTSIDE_GAP_DP * density);
    private final int innerRightPadPx = Math.round(INNER_RIGHT_PAD_DP * density);
    private int micDiameterPx = Math.round(50f * density);   // container overwrites with the real capsule height
    private Paint micIconPaint;

    private final Rect attachRect = new Rect();
    private final Rect cameraRect = new Rect();
    private final Rect scheduleRect = new Rect();
    private final Rect micSendRect = new Rect();

    private Bitmap attachIcon, cameraIcon, scheduleIcon, micIcon, sendIcon;
    private Paint circlePaint;
    private Paint iconPaint;
    private final Rect iconDestRect = new Rect(); // reused every drawIcon() call — no per-frame alloc

    // Expand/collapse (attach+camera) state
    private boolean iconsExpanded = true;
    private boolean expandedLayout = true; // drives onMeasure width
    private float attachCameraFraction = 1f; // 0..1(+overshoot), paint-only
    private boolean scheduleAvailable;
    private boolean scheduleVisible;
    private float scheduleAlpha = 1f;        // paint-only fade-in when the schedule slot lands after a collapse
    private ValueAnimator scheduleFadeAnimator;
    private ValueAnimator expandAnimator;

    // Mic <-> send crossfade state
    private boolean showingSend = false;
    // v956: showingSend is "text present OR media staged above the capsule"; the schedule slot follows
    // real text only (scheduling a media-only send makes no sense).
    private boolean textPresent = false;
    private boolean pendingMedia = false;
    /** v956: attach + camera stay visible while typing (media can be added mid-message). */
    private static final boolean KEEP_ATTACH_CAMERA_WHILE_TYPING = true;
    private float sendFraction = 0f; // 0 = mic fully shown, 1 = send fully shown
    private ValueAnimator sendAnimator;          // ONE reusable animator (no allocation per mic<->send flip)
    private float sendFrom, sendTo;
    private final Rect sendDirty = new Rect();
    private final Rect micBoundsOut = new Rect();

    private float micIconScale = 1f;
    private boolean micEnabled = true;
    private boolean sendEnabled = true;
    private boolean micSendVisible = true;
    /** Recording held: only the mic circle is drawn (attach/camera/schedule hidden), layout stays identical to idle. */
    private boolean recordingMode = false;

    private Runnable onAttachClick;
    private Runnable onAttachTouchDown;
    private Runnable onCameraTouchDown;
    private Runnable onCameraClick;
    /** Video note: swipe up on the camera slot (>= ~36dp) starts a circular recording. */
    private Runnable onCameraSwipeUp;
    private boolean swipeFired;
    /** True from DOWN on the camera slot until UP/CANCEL/swipe — survives the touch-slop cancelPress(). */
    private boolean swipeArmed;
    private Runnable onScheduleClick;
    private Runnable onSendClick;
    private Runnable onSendLongClick;
    private MicTouchListener micTouchListener;

    private int downSlot = 0; // 1=attach 2=camera 3=send 4=schedule
    private float downX, downY;
    private boolean longPressFired;
    private boolean micPointerActive;
    private final Runnable longPressRunnable = this::handleLongPress;

    public ChatIconBarView(Context context) {
        this(context, null);
    }

    public ChatIconBarView(Context context, AttributeSet attrs) {
        super(context, attrs);
        touchSlopPx = ViewConfiguration.get(context).getScaledTouchSlop();
        initPaints();
        initIcons();
    }

    private void initPaints() {
        circlePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        // Reused from the Follow button's brand color (see
        // FollowButtonStyler.primaryColor / ReelSearchHistoryActivity#
        // styleFollowBtn) instead of the generic brand_primary, so the send
        // button matches the app's actual "primary action" color.
        circlePaint.setColor(accentFor(getContext()));
        micIconPaint = new Paint(Paint.ANTI_ALIAS_FLAG | Paint.FILTER_BITMAP_FLAG);
        applyMicIconTint(circlePaint.getColor());
        iconPaint = new Paint(Paint.ANTI_ALIAS_FLAG | Paint.FILTER_BITMAP_FLAG);
    }

    // ── PERF (v_jank4): icon caching ──────────────────────────────────────
    // Was: initIcons() called ContextCompat.getDrawable() + .mutate() +
    // DrawableCompat.setTint() for all 4 icons on EVERY ChatIconBarView
    // construction — i.e. every single time a chat screen (1:1 or group)
    // opened, on the main thread, right in the critical inflate/onCreate
    // path. The tint color and render size are identical across every
    // instance in this process, so there was nothing instance-specific
    // being computed — pure repeated work.
    // Fix: render each icon to a small ARGB_8888 Bitmap exactly ONCE per
    // process (static cache keyed by resId) and have every instance reuse
    // the same Bitmap. Bitmaps are immutable once drawn, so — unlike
    // sharing a single Drawable instance (which would fight over
    // setBounds()/setAlpha() if two chat screens were ever visible at once,
    // e.g. split-screen) — this is safe to share across any number of
    // simultaneously-visible ChatIconBarView instances with zero risk.
    private Bitmap tintedBitmap(int resId) {
        // Delegates to the process-wide shared cache (IconTintCache) so this
        // view's icons and any other chat screen's static icons (e.g.
        // btn_view_once) draw from the SAME cached bitmaps instead of each
        // view keeping its own private cache.
        int size = Math.max(1, slotSizePx - iconInsetPx * 2);
        return IconTintCache.get(getContext(), resId, R.color.chat_input_text, size);
    }

    private void initIcons() {
        attachIcon = tintedBitmap(R.drawable.ic_attach);
        cameraIcon = tintedBitmap(R.drawable.ic_camera);
        scheduleIcon = tintedBitmap(R.drawable.ic_schedule_message);
        micIcon = tintedBitmap(R.drawable.ic_mic);
        sendIcon = tintedBitmap(R.drawable.ic_send);
    }

    // ── Measure / layout ─────────────────────────────────────────────────

    /** Capsule-side width: attach/camera (when expanded) + schedule (while composing) + the right inner padding. */
    private int insideWidthPx() {
        int n = (expandedLayout ? 2 : 0) + (scheduleVisible ? 1 : 0);
        if (n == 0) return 0;
        return n * slotSizePx + (n - 1) * gapPx + innerRightPadPx;
    }

    /** Width this view sticks OUT of the capsule: gap + the detached circle. 0 while mic/send is hidden. */
    public int getDetachedExtraPx() {
        return micSendVisible ? outsideGapPx + micDiameterPx : 0;
    }

    /** Container hands in the capsule's single-row height so the circle is exactly as thick as the capsule. */
    public void setMicDiameterPx(int d) {
        if (d <= 0 || d == micDiameterPx) return;
        micDiameterPx = d;
        invalidate();      // the container measures this view right after setting it — no requestLayout here
    }

    @Override
    protected void onMeasure(int widthMeasureSpec, int heightMeasureSpec) {
        final int desiredWidth = insideWidthPx() + getDetachedExtraPx();
        final int desiredHeight = micSendVisible ? micDiameterPx : slotSizePx;
        setMeasuredDimension(
                resolveSizeAndState(desiredWidth, widthMeasureSpec, 0),
                resolveSizeAndState(desiredHeight, heightMeasureSpec, 0));
    }

    @Override
    protected void onSizeChanged(int w, int h, int oldw, int oldh) {
        super.onSizeChanged(w, h, oldw, oldh);
        layoutRects(w, h);
    }

    @Override
    protected void onLayout(boolean changed, int l, int t, int r, int b) {
        super.onLayout(changed, l, t, r, b);
        layoutRects(r - l, b - t);   // mic diameter / schedule / mic visibility can change without a size change
    }

    private void layoutRects(int w, int h) {
        final int d = micDiameterPx;
        final int micTop = (h - d) / 2;
        micSendRect.set(w - d, micTop, w, micTop + d);
        // Capsule's right edge sits `outsideGap` left of the circle; icons keep the old 4dp inner padding.
        final int capsuleRight = micSendVisible ? micSendRect.left - outsideGapPx : w;
        final int top = (h - slotSizePx) / 2;
        int edge = capsuleRight - innerRightPadPx;
        if (scheduleVisible) {
            scheduleRect.set(edge - slotSizePx, top, edge, top + slotSizePx);
            edge = scheduleRect.left - gapPx;
        } else {
            scheduleRect.setEmpty();
        }
        cameraRect.set(edge - slotSizePx, top, edge, top + slotSizePx);
        attachRect.set(cameraRect.left - gapPx - slotSizePx, top,
                cameraRect.left - gapPx, top + slotSizePx);
    }

    // ── Drawing ───────────────────────────────────────────────────────────

    @Override
    protected void onDraw(Canvas canvas) {
        super.onDraw(canvas);

        float f = recordingMode ? 0f : Math.max(0f, Math.min(1.3f, attachCameraFraction));
        if (f > 0.01f) {
            drawIcon(canvas, attachIcon, attachRect, Math.min(1f, f), 0.6f + 0.4f * f);
            drawIcon(canvas, cameraIcon, cameraRect, Math.min(1f, f), 0.6f + 0.4f * f);
        }

        if (scheduleVisible && micSendVisible && !recordingMode) {
            drawIcon(canvas, scheduleIcon, scheduleRect,
                    Math.max(0f, Math.min(1f, Math.min(sendFraction, scheduleAlpha))), 1f);
        }

        // Mic/send shared slot: same accent circle (follow-button color, via
        // circlePaint) now sits behind BOTH icons — mic and send reuse one
        // background rather than send-only. Drawn once at full alpha since
        // exactly one of mic/send is ever the "active" icon in this slot.
        if (!micSendVisible) return;
        int cx = micSendRect.centerX();
        int cy = micSendRect.centerY();
        circlePaint.setAlpha(255);
        canvas.drawCircle(cx, cy, micSendRect.width() / 2f, circlePaint);

        if (sendFraction < 0.995f) {
            int alpha = Math.round((1f - sendFraction) * 255);
            canvas.save();
            canvas.scale(micIconScale, micIconScale, cx, cy);
            drawMicSendIcon(canvas, micIcon, cx, cy, alpha / 255f, micEnabled ? 255 : 100);
            canvas.restore();
        }
        if (sendFraction > 0.005f) {
            drawMicSendIcon(canvas, sendIcon, cx, cy, sendFraction, sendEnabled ? 255 : 100);
        }
    }

    /** Mic/send glyph, centred in the (bigger) detached circle at its native bitmap size, tinted for contrast on the accent. */
    private void drawMicSendIcon(Canvas canvas, Bitmap icon, int cx, int cy, float alpha, int baseAlpha) {
        if (icon == null || alpha <= 0f) return;
        final int half = Math.max(1, slotSizePx - iconInsetPx * 2) / 2;
        iconDestRect.set(cx - half, cy - half, cx + half, cy + half);
        micIconPaint.setAlpha(Math.round(alpha * baseAlpha));
        canvas.drawBitmap(icon, null, iconDestRect, micIconPaint);
    }

    private void drawIcon(Canvas canvas, Bitmap icon, Rect slot, float alpha, float scale) {
        drawIcon(canvas, icon, slot, alpha, scale, 255);
    }

    private void drawIcon(Canvas canvas, Bitmap icon, Rect slot, float alpha, float scale, int baseAlpha) {
        if (icon == null || alpha <= 0f) return;
        int cx = slot.centerX();
        int cy = slot.centerY();
        canvas.save();
        canvas.scale(scale, scale, cx, cy);
        iconDestRect.set(slot.left + iconInsetPx, slot.top + iconInsetPx,
                slot.right - iconInsetPx, slot.bottom - iconInsetPx);
        iconPaint.setAlpha(Math.round(alpha * baseAlpha));
        canvas.drawBitmap(icon, null, iconDestRect, iconPaint);
        canvas.restore();
    }

    // ── Touch handling ───────────────────────────────────────────────────

    @Override
    public boolean onTouchEvent(MotionEvent event) {
        float x = event.getX();
        float y = event.getY();
        int action = event.getActionMasked();

        boolean inMicSlot = micSendVisible && !showingSend && micSendRect.contains((int) x, (int) y);

        if (micPointerActive || (action == MotionEvent.ACTION_DOWN && inMicSlot)) {
            if (!micEnabled) return false;
            if (action == MotionEvent.ACTION_DOWN) micPointerActive = true;
            boolean handled = micTouchListener != null && micTouchListener.onMicTouch(this, event);
            if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) {
                micPointerActive = false;
            }
            return handled;
        }

        switch (action) {
            case MotionEvent.ACTION_DOWN:
                downX = x;
                downY = y;
                longPressFired = false;
                downSlot = slotAt(x, y);
                swipeFired = false;
                swipeArmed = downSlot == 2 && onCameraSwipeUp != null;
                if (downSlot == 2 && onCameraTouchDown != null) onCameraTouchDown.run();   // v1400: early intent for the video-note overlay
                if (downSlot == 1 && onAttachTouchDown != null) onAttachTouchDown.run();   // early intent: warm the attach sheet before the tap completes
                if (swipeArmed && getParent() != null) {
                    getParent().requestDisallowInterceptTouchEvent(true);
                }
                // v1380: the long-press handler only acts on the send slot while it shows "send" -> don't schedule it for
                // attach/camera/schedule taps. No invalidate(): onDraw has no pressed visual (pressPaint was never drawn).
                if (downSlot == 3 && showingSend) {
                    postDelayed(longPressRunnable, ViewConfiguration.getLongPressTimeout());
                }
                return downSlot != 0;
            case MotionEvent.ACTION_MOVE:
                // NOTE: must use swipeArmed (not downSlot): the touch-slop branch below calls
                // cancelPress() which zeroes downSlot long before the finger travels 36dp.
                if (swipeArmed && !swipeFired && onCameraSwipeUp != null
                        && (downY - y) > 36f * density && Math.abs(x - downX) < (downY - y)) {
                    swipeFired = true;
                    swipeArmed = false;
                    performHapticFeedback(android.view.HapticFeedbackConstants.CONTEXT_CLICK);
                    cancelPress();
                    onCameraSwipeUp.run();
                    return true;
                }
                if (downSlot != 0 && (Math.abs(x - downX) > touchSlopPx || Math.abs(y - downY) > touchSlopPx)) {
                    cancelPress();
                }
                return true;
            case MotionEvent.ACTION_UP:
                swipeArmed = false;
                if (downSlot != 0 && !longPressFired) {
                    fireClick(downSlot);
                }
                cancelPress();
                return true;
            case MotionEvent.ACTION_CANCEL:
                swipeArmed = false;
                cancelPress();
                return true;
            default:
                return false;
        }
    }

    private int slotAt(float x, float y) {
        if (scheduleVisible && scheduleRect.contains((int) x, (int) y)) return 4;
        if (attachCameraFraction > 0.3f && attachRect.contains((int) x, (int) y)) return 1;
        if (attachCameraFraction > 0.3f && cameraRect.contains((int) x, (int) y)) return 2;
        if (micSendVisible && micSendRect.contains((int) x, (int) y)) return 3;
        return 0;
    }

    private void handleLongPress() {
        if (downSlot == 3 && showingSend) {
            longPressFired = true;
            performHapticFeedback(android.view.HapticFeedbackConstants.LONG_PRESS);
            if (onSendLongClick != null) onSendLongClick.run();
        }
    }

    private void fireClick(int slot) {
        performClick();
        switch (slot) {
            case 1:
                if (onAttachClick != null) onAttachClick.run();
                break;
            case 2:
                if (onCameraClick != null) onCameraClick.run();
                break;
            case 3:
                if (showingSend && sendEnabled && onSendClick != null) onSendClick.run();
                break;
            case 4:
                if (showingSend && scheduleVisible && onScheduleClick != null) {
                    onScheduleClick.run();
                }
                break;
        }
    }

    @Override
    public boolean performClick() {
        return super.performClick();
    }

    private void cancelPress() {
        removeCallbacks(longPressRunnable);
        downSlot = 0;   // v1380: no invalidate() - nothing is drawn differently while pressed
    }

    // ── Public API ───────────────────────────────────────────────────────

    public void setOnAttachClickListener(Runnable r) { this.onAttachClick = r; }
    /** Fired on finger-down over the attach icon (before the click completes); must be cheap and idempotent. */
    public void setOnAttachTouchDownListener(Runnable r) { this.onAttachTouchDown = r; }
    public void setOnCameraTouchDownListener(Runnable r) { this.onCameraTouchDown = r; }
    public void setOnCameraClickListener(Runnable r) { this.onCameraClick = r; }

    public void setOnCameraSwipeUpListener(Runnable r) { this.onCameraSwipeUp = r; }
    public void setOnScheduleClickListener(Runnable r) { this.onScheduleClick = r; }
    public void setOnSendClickListener(Runnable r) { this.onSendClick = r; }

    /** v955: fires the registered send action (used by the full-screen editor's send button). */
    public void triggerSend() { if (onSendClick != null) onSendClick.run(); }

    /** v955: current accent (mic/send circle) colour, so the full-screen editor's send button matches. */
    public int getAccentColor() { return circlePaint.getColor(); }
    public void setOnSendLongClickListener(Runnable r) { this.onSendLongClick = r; }
    public void setMicTouchListener(MicTouchListener l) { this.micTouchListener = l; }

    public void setMicEnabled(boolean enabled) {
        this.micEnabled = enabled;
        invalidate();
    }

    public void setSendEnabled(boolean enabled) {
        this.sendEnabled = enabled;
        invalidate();
    }

    /** Re-tints the mic/send circle background (see ChatThemeController /
     *  ChatThemeManager — theme apply used to swap a GradientDrawable
     *  background on btnSend/btnMic directly; now it just recolors this
     *  view's Paint). */
    public void setAccentColor(int color) {
        if (circlePaint.getColor() == color) return;
        circlePaint.setColor(color);
        applyMicIconTint(color);
        invalidate();
    }

    /** Mic/send glyph colour that stays readable on whatever accent the user picked (light bubble colours too). */
    private void applyMicIconTint(int accent) {
        if (micIconPaint == null) return;
        micIconPaint.setColorFilter(new android.graphics.PorterDuffColorFilter(
                com.callx.app.utils.BubbleColorStore.readableOn(accent), android.graphics.PorterDuff.Mode.SRC_IN));
    }

    /**
     * v1030: the mic/send circle follows the SENT-bubble colour: a user-picked bubble colour when there is one, else the
     * existing accent ({@code FollowButtonStyler.primaryColor}). Use everywhere this view's accent is (re)applied.
     */
    public static int accentFor(android.content.Context ctx) {
        final int primary = com.callx.app.utils.FollowButtonStyler.primaryColor(ctx);
        com.callx.app.utils.BubbleColorStore.ensureLoaded(ctx);
        return com.callx.app.utils.BubbleColorStore.bubbleColor(true, primary);
    }

    /**
     * v833: re-resolve the themed icon bitmaps after an in-place day/night flip. The icons are held in
     * fields loaded once at construction; the Activity handles uiMode itself (no recreation), so
     * without this they keep the previous theme's tint. IconTintCache is keyed on night-mode, so this
     * is 5 cache lookups (one tint+draw per icon on the first flip only).
     */
    public void refreshTheme() {
        initIcons();
        invalidate();
    }

    /**
     * v1388: same icons, same size formula as the live instance (slot - 2*inset, Math.round of the dp values), drawn
     * into the shared IconTintCache from a background thread at app start - so the first chat open of the process
     * is 5 cache hits instead of 5 drawable-tint-draw passes on the main thread. Must stay in sync with
     * slotSizePx / iconInsetPx above (the cache key ignores size).
     */
    public static void prewarmIconsStatic(android.content.Context app) {
        final float d = app.getResources().getDisplayMetrics().density;
        final int size = Math.max(1, Math.round(SLOT_DP * d) - Math.round(ICON_INSET_DP * d) * 2);
        IconTintCache.get(app, R.drawable.ic_attach, R.color.chat_input_text, size);
        IconTintCache.get(app, R.drawable.ic_camera, R.color.chat_input_text, size);
        IconTintCache.get(app, R.drawable.ic_schedule_message, R.color.chat_input_text, size);
        IconTintCache.get(app, R.drawable.ic_mic, R.color.chat_input_text, size);
        IconTintCache.get(app, R.drawable.ic_send, R.color.chat_input_text, size);
    }

    /**
     * v834: draw this bar's icons for ANOTHER configuration (the opposite day/night mode) into the shared
     * IconTintCache, off the critical path (called from an idle/background task after the chat opened), so
     * the first live theme flip is 5 cache hits instead of 5 drawable-tint-draw passes. Same size as the
     * live path (the cache key ignores size, so a different size here would poison it).
     */
    public void prewarmIconsFor(android.content.Context themedCtx) {
        final int size = Math.max(1, slotSizePx - iconInsetPx * 2);
        IconTintCache.get(themedCtx, R.drawable.ic_attach, R.color.chat_input_text, size);
        IconTintCache.get(themedCtx, R.drawable.ic_camera, R.color.chat_input_text, size);
        IconTintCache.get(themedCtx, R.drawable.ic_schedule_message, R.color.chat_input_text, size);
        IconTintCache.get(themedCtx, R.drawable.ic_mic, R.color.chat_input_text, size);
        IconTintCache.get(themedCtx, R.drawable.ic_send, R.color.chat_input_text, size);
    }

    /** Hides/shows the mic+send slot entirely (blocked-chat states, which
     *  used to set VISIBLE/GONE on the separate btnSend/btnMic). Attach
     *  and camera are unaffected — matches the original controller, which
     *  never touched them for block state either. */
    public void setMicSendVisible(boolean visible) {
        if (this.micSendVisible != visible) {
            this.micSendVisible = visible;
            requestLayout();      // capsule width / circle presence change with it
        }
        refreshScheduleVisibility();
        invalidate();
    }

    /** Shows a dedicated schedule-message action beside Send while composing. */
    public void setScheduleAvailable(boolean available) {
        if (scheduleAvailable == available) return;
        scheduleAvailable = available;
        refreshScheduleVisibility();
    }

    private void refreshScheduleVisibility() {
        boolean shouldShow = scheduleAvailable && textPresent && micSendVisible;
        if (scheduleVisible == shouldShow) return;
        if (shouldShow && !iconsExpanded && expandedLayout) {
            // Typing just started and attach/camera are mid-collapse: adding the schedule slot's
            // width NOW would cost a measure pass of its own, and the collapse costs another ~200ms
            // later. The collapse's end listener lands both width changes in ONE requestLayout.
            return;
        }
        scheduleVisible = shouldShow;
        scheduleAlpha = 1f;
        if (scheduleFadeAnimator != null) scheduleFadeAnimator.cancel();
        requestLayout();
        invalidate();
    }

    /** Collapse finished: apply the (possibly deferred) schedule slot together with the width collapse. */
    private void commitCollapse() {
        boolean changed = false;
        if (expandedLayout) { expandedLayout = false; changed = true; }
        boolean show = scheduleAvailable && textPresent && micSendVisible;
        if (show != scheduleVisible) {
            scheduleVisible = show;
            changed = true;
            if (show) {
                scheduleAlpha = 0f;
                // v1369: one reusable animator (was a new ValueAnimator + lambda every time typing started).
                if (scheduleFadeAnimator == null) {
                    scheduleFadeAnimator = ValueAnimator.ofFloat(0f, 1f);
                    scheduleFadeAnimator.setDuration(140);
                    scheduleFadeAnimator.addUpdateListener(a -> {
                        scheduleAlpha = (float) a.getAnimatedValue();
                        invalidate();
                    });
                } else {
                    scheduleFadeAnimator.cancel();
                }
                scheduleFadeAnimator.start();
            }
        }
        if (changed) requestLayout();
        invalidate();
    }

    /** Bean property so ChatMediaController can keep driving the mic
     *  press/lock/cancel scale-bounce via ObjectAnimator, unchanged. */
    public float getMicIconScale() { return micIconScale; }
    public void setRecordingMode(boolean on) {
        if (recordingMode == on) return;
        recordingMode = on;
        invalidate();
    }

    public void setMicIconScale(float scale) {
        this.micIconScale = scale;
        invalidate();
    }

    /** Mic icon's bounds in this view's local coordinate space — combine
     *  with getLocationInWindow() to replicate the old
     *  excludeDragZoneFromSystemGestures() math that used to read
     *  btnMic.getLocationInWindow() directly. */
    public Rect getMicBoundsInView() {
        micBoundsOut.set(micSendRect);   // reused instance: callers only read left/top, no per-call allocation
        return micBoundsOut;
    }

    /** Crossfades mic -> send (or back), replacing animateSendMicSwap(). */
    public void setHasText(boolean hasText) {
        textPresent = hasText;
        refreshScheduleVisibility();
        applySendState(hasText || pendingMedia);
    }

    /** v956: media is staged above the capsule -> keep the send icon even with an empty text field. */
    public void setPendingMedia(boolean pending) {
        if (pendingMedia == pending) return;
        pendingMedia = pending;
        applySendState(textPresent || pending);
    }

    private static final String CD_SEND = "Attach, camera, schedule message, and send";
    private static final String CD_MIC = "Attach, camera, voice message, and send";
    private String lastCd;

    /** v1400: constant strings + skip when unchanged (no a11y-tree churn on open / draft snap). */
    private void applyContentDescription(boolean show) {
        final String cd = show ? CD_SEND : CD_MIC;
        if (cd == lastCd) return;
        lastCd = cd;
        setContentDescription(cd);
    }

    private void applySendState(boolean show) {
        if (showingSend == show) return;
        showingSend = show;
        applyContentDescription(show);
        if (sendAnimator == null) {
            sendAnimator = ValueAnimator.ofFloat(0f, 1f);
            sendAnimator.setDuration(150);
            sendAnimator.addUpdateListener(a -> {
                sendFraction = sendFrom + (sendTo - sendFrom) * a.getAnimatedFraction();
                invalidateSendRegion();
            });
        } else {
            sendAnimator.cancel();
        }
        sendFrom = sendFraction;
        sendTo = show ? 1f : 0f;
        sendAnimator.start();
    }

    /**
     * PERF: the mic<->send crossfade only changes the circle + the schedule icon. Invalidate just that
     * region instead of the whole icon bar (attach/camera are untouched while it runs).
     */
    private void invalidateSendRegion() {
        if (!micSendVisible || micSendRect.isEmpty()) { invalidate(); return; }
        sendDirty.set(micSendRect);
        if (scheduleVisible && !scheduleRect.isEmpty()) sendDirty.union(scheduleRect);
        invalidate(sendDirty.left, sendDirty.top, sendDirty.right, sendDirty.bottom);
    }

    /**
     * Jumps straight to the has-text / empty visual state with NO animation
     * (cancels any running ones). Used when text is restored on screen open
     * (saved draft) so reopening a chat doesn't replay the collapse + mic->send
     * swap every single time. One requestLayout, zero animators.
     */
    public void snapTextState(boolean hasText) {
        final boolean prevSend = showingSend, prevExpanded = expandedLayout;
        final boolean prevSched = scheduleVisible;
        if (sendAnimator != null) sendAnimator.cancel();
        if (expandAnimator != null) expandAnimator.cancel();
        if (scheduleFadeAnimator != null) scheduleFadeAnimator.cancel();
        textPresent = hasText;
        final boolean show = hasText || pendingMedia;
        showingSend = show;
        sendFraction = show ? 1f : 0f;
        final boolean collapse = hasText && !KEEP_ATTACH_CAMERA_WHILE_TYPING;
        iconsExpanded = !collapse;
        attachCameraFraction = collapse ? 0f : 1f;
        expandedLayout = !collapse;
        scheduleVisible = scheduleAvailable && hasText && micSendVisible;
        scheduleAlpha = 1f;
        applyContentDescription(show);
        // v1400: before first attach there is nothing to relayout/redraw yet; afterwards only when state moved.
        if (isAttachedToWindow() || prevSend != showingSend || prevExpanded != expandedLayout
                || prevSched != scheduleVisible) {
            requestLayout();
            invalidate();
        }
    }

    /** Telegram/Instagram-style attach+camera collapse, replacing
     *  animateAttachCameraIcons(). See class doc for the single-layout-pass
     *  perf rationale. */
    public void setIconsExpanded(boolean expand) {
        if (KEEP_ATTACH_CAMERA_WHILE_TYPING && !expand) return;   // v956: never collapse while typing
        if (iconsExpanded == expand) return;
        iconsExpanded = expand;

        if (expandAnimator != null) expandAnimator.cancel();

        if (expand) {
            // Snap measured width to full BEFORE the fade-in starts, so the
            // icons have somewhere to appear -- one requestLayout, not one
            // per frame.
            if (!expandedLayout) {
                expandedLayout = true;
                requestLayout();
            }
            expandAnimator = ValueAnimator.ofFloat(attachCameraFraction, 1f);
            expandAnimator.setDuration(320);
            expandAnimator.setInterpolator(EXPAND_OVERSHOOT);
            expandAnimator.addUpdateListener(a -> {
                attachCameraFraction = (float) a.getAnimatedValue();
                invalidate();
            });
            expandAnimator.start();
        } else {
            expandAnimator = ValueAnimator.ofFloat(attachCameraFraction, 0f);
            expandAnimator.setDuration(200);
            expandAnimator.setInterpolator(COLLAPSE_DECELERATE);
            expandAnimator.addUpdateListener(a -> {
                attachCameraFraction = (float) a.getAnimatedValue();
                invalidate();
            });
            expandAnimator.addListener(new AnimatorListenerAdapter() {
                @Override public void onAnimationEnd(Animator animation) {
                    // Now that attach/camera are fully invisible, collapse
                    // the measured width -- exactly one requestLayout for
                    // the whole cycle, not one per frame.
                    commitCollapse();
                }
            });
            expandAnimator.start();
        }
    }
}
