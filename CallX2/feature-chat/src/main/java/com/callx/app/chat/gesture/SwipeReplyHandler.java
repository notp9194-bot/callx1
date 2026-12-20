package com.callx.app.chat.gesture;

import android.content.Context;
import android.content.pm.ApplicationInfo;
import android.graphics.Canvas;
import android.graphics.Rect;
import android.graphics.Paint;
import android.graphics.PorterDuff;
import android.graphics.PorterDuffColorFilter;
import android.graphics.drawable.Drawable;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.util.Log;
import android.view.HapticFeedbackConstants;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewConfiguration;
import android.view.ViewGroup;
import android.view.animation.DecelerateInterpolator;
import android.view.animation.Interpolator;
import android.view.animation.OvershootInterpolator;
import android.widget.FrameLayout;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.core.content.ContextCompat;
import androidx.dynamicanimation.animation.FloatValueHolder;
import androidx.dynamicanimation.animation.SpringAnimation;
import androidx.dynamicanimation.animation.SpringForce;
import androidx.recyclerview.widget.ItemTouchHelper;
import androidx.recyclerview.widget.RecyclerView;

import com.callx.app.chat.performance.SwipeOptimizer;
import com.callx.app.models.Message;

import java.util.List;
import java.util.Locale;

/**
 * SwipeReplyHandler — WhatsApp-style swipe-to-reply (1:1 + group).
 *
 * v815 rewrite — same proven approach as the Reels-comments swipe
 * (ReelCommentFragment#attachSwipeToReply), adapted for the chat list:
 *
 *  1. The target message is captured ONCE when the drag starts (first active frame), not
 *     looked up again on release. The old code re-resolved it via
 *     getBindingAdapterPosition() inside the release frame; on a live Paging list that can be
 *     NO_POSITION / a different row mid-recover, and the early `m == null -> return` silently
 *     dropped the reply.
 *  2. The reply is NOT started from inside onChildDraw (we are in RecyclerView's draw pass:
 *     ViewStub inflate, setVisibility, requestFocus and showSoftInput are all illegal/janky
 *     there). It is posted to the next frame (~16ms).
 *  3. The reveal icon is drawn in the strip the row uncovers (received -> left edge, sent ->
 *     right edge). The old code positioned it on the wrong side / off-screen.
 *  4. Quick flick arms the reply with a short drag; parents can't steal a horizontal drag;
 *     rows still recovering from an earlier swipe are ignored; spring-back is 120ms.
 *
 * The row only ever moves via translationX (no layout pass) and always springs back —
 * ItemTouchHelper's own swipe-dismiss is disabled (threshold/velocity unreachable).
 *
 * v1048 pass: light engine ON by default, no hardware layer (translationX/scale are RenderNode
 * properties), overlay invalidates only the chip rect, spring-back (SpringAnimation), solid surface chip
 * that fills with the accent on arm, 0.98 drag scale, API 34 threshold haptics, one reply-target pulse.
 *
 * v905 perf pass:
 *  - Hardware layer ONLY on heavy rows (image/video/gif/sticker/multi_media/file). Text rows move by
 *    translationX alone (RenderNode property, no re-record), so a layer there was pure cost.
 *  - Reveal chip + icon are painted on a tiny overlay view instead of RecyclerView's canvas.
 *  - The reply (reply-bar show + keyboard) is dispatched AFTER the spring-back finished
 *    (see DEFER_REPLY_UNTIL_RECOVER), not in the release frame.
 *  - Accent colour cached (no per-drag theme lookup); debug-only "SwipePerf" frame log.
 *
 * Reply decision = finger RELEASE: armed (|dX| >= trigger at lift) or a fast flick -> reply.
 * Swipe out, drag back under the trigger, lift = no reply.
 */
public class SwipeReplyHandler extends ItemTouchHelper.Callback {

    // ── Feature flags ──────────────────────────────────────────────────────
    public static boolean ENABLE_SWIPE_REPLY = true;
    public static boolean ENABLE_HAPTICS     = true;
    /** true: reply bar / keyboard start after the row finished springing back (~120ms later).
     *  v1485: default false - the list now rises with the capsule (InputStackListSync), so the bar can appear in the
     *  release frame's next tick, exactly like WhatsApp, with no jank. */
    public static boolean DEFER_REPLY_UNTIL_RECOVER = false;
    /** Debug builds only: logcat tag SwipePerf, one line per swipe. */
    public static boolean ENABLE_SWIPE_PERF_LOG = true;
    /**
     * EXPERIMENTAL (default off): attachTo() uses an own touch engine instead of ItemTouchHelper.
     * ItemTouchHelper invalidates the whole RecyclerView on every ACTION_MOVE; the light engine moves
     * the row + overlay only. Flip to true, compare the SwipePerf log, and re-test long-press, taps,
     * vertical scroll and horizontal-scrolling children before keeping it on.
     */
    public static boolean USE_LIGHT_ENGINE = true;
    /** Row scales to ~0.98 while dragging (RenderNode property, no layer, no layout). */
    public static boolean ENABLE_DRAG_SCALE = false;   // v1446 PERF: no per-drag scale (no text resample / re-raster)
    /** Replied-to row gets one soft accent pulse right after the reply starts. */
    public static boolean ENABLE_REPLY_PULSE = false;  // v1446 PERF: no 520ms redraw pulse on the replied bubble

    // ── Geometry (dp) ──────────────────────────────────────────────────────
    private static final float TRIGGER_DP     = 60f;   // finger travel that arms the reply
    private static final float MAX_VISUAL_DP  = 84f;   // row never visually goes past this
    private static final float FLING_MIN_DP   = 28f;   // flick arms from this travel...
    private static final float FLING_VEL_DP_S = 600f;  // ...if at least this fast (dp/s)
    private static final float LOCK_DP        = 8f;    // lock parents once clearly horizontal
    private static final float ICON_MAX_CX_DP = 28f;   // icon centre distance from row edge
    private static final float CHIP_BASE_DP   = 14f;
    private static final float CHIP_GROW_DP   = 5f;
    private static final float ICON_SMALL_DP  = 17f;
    private static final float ICON_BIG_DP    = 21f;
    private static final long  RECOVER_MS     = 120L;
    private static final float DRAG_SCALE_MIN = 0.98f;
    private static final float SPRING_DAMPING  = 0.7f;
    private static final float SPRING_STIFFNESS = 1200f;
    private static final float ICON_START_SCALE = 0.6f;
    private static final long  DEBOUNCE_MS    = 350L;
    private static final long  POP_MS         = 180L;  // icon/chip "pop" when the reply arms
    private static final float POP_CHIP_DP    = 3f;    // extra chip radius at full pop
    private static final Interpolator POP_IN  = new OvershootInterpolator(2.2f);
    private static final Interpolator POP_OUT = new DecelerateInterpolator();

    private static final int COLOR_FALLBACK = 0xFF4CAF50; // brand_primary
    private static final long FIRE_SAFETY_MS = RECOVER_MS + 200L;   // fallback if clearView never comes
    private static final long SLOW_FRAME_NS  = 20_000_000L;        // > ~1 dropped frame at 60Hz
    private static final long IDLE_GAP_NS    = 100_000_000L;       // finger still: not a real frame gap
    private static final String PERF_TAG     = "SwipePerf";

    // ── Collaborators ──────────────────────────────────────────────────────
    private final List<Message>        messages;
    private final String               currentUid;
    private final Context              ctx;
    private final OnSwipeReplyListener listener;

    // ── Cached px values ───────────────────────────────────────────────────
    private final float triggerPx, maxVisualPx, flingMinPx, flingVelPxS, lockPx;
    private final float iconMaxCxPx, chipBasePx, chipGrowPx, iconSmallPx, iconBigPx;

    // ── Draw objects (built once) ──────────────────────────────────────────
    private final Paint chipPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private Drawable    replyIcon;
    // PERF: Drawable.setColorFilter(int, Mode) allocates a new PorterDuffColorFilter on EVERY
    // call — i.e. on every drag frame. Build it once per accent colour instead.
    private PorterDuffColorFilter iconFilter;
    private int                   iconFilterColor;

    // "Pop" animation state (0 = resting size, 1 = armed size, overshoots a little on arm).
    private float   popFrom, popTo;
    private long    popT0;
    private boolean popTarget;
    private final float popChipPx;

    // Optional gate: returns false -> swipe is disabled entirely (no movement, no haptic).
    private SwipeGate gate;

    // ── Gesture state ──────────────────────────────────────────────────────
    private boolean               dragging, armed, fired, parentLocked, dragIsSent;
    private RecyclerView.ViewHolder dragVh;      // the row being dragged (others = still recovering)
    private Message               dragMsg;       // captured at drag start
    private int                   dragPos = RecyclerView.NO_POSITION;
    private float                 lastAbsDx, velocity;   // velocity in px/s
    private long                  lastT;
    private long                  lastTriggerTime = 0L;
    private int                   accent = COLOR_FALLBACK;   // chat theme colour (cached; refreshTheme())
    private boolean               dragHeavy;                 // heavy row -> arm-time thumb prefetch

    // Reveal overlay (chip + icon painted outside RecyclerView's canvas)
    private RevealOverlay overlay;
    private RecyclerView  overlayRv;
    private View          revealItem;
    private float         revealProgress, revealSigned;
    private boolean       revealIsSent;
    private final int[]   locA = new int[2], locB = new int[2];
    private float         ovOffX, ovOffY;                 // rv -> overlay offset, cached per drag
    private final Rect    dirty = new Rect(), prevDirty = new Rect();
    private boolean       hasPrevDirty;
    private int           surfaceColor = 0xFFFFFFFF;
    private PorterDuffColorFilter iconFilterWhite;

    // Deferred reply dispatch
    private FireTask pendingFire;

    // v1485: one reusable runnable (reads the live drag state when it runs).
    private static final long PREFETCH_DELAY_MS = 80L;
    private final Runnable prefetchRun = new Runnable() {
        @Override public void run() {
            final com.callx.app.models.Message m = dragMsg;
            if (!armed || !dragHeavy || m == null) return;
            try { com.callx.app.chat.ui.ReplyPreviewBinder.prefetchThumb(ctx, m); }
            catch (Throwable ignored) { }
        }
    };

    // Debug perf counters
    private final boolean debuggable;
    private long  perfLastNs, perfWorstNs;
    private int   perfFrames, perfSlow;

    public interface OnSwipeReplyListener {
        void onSwipeReply(Message message, int adapterPosition);
    }

    /** Lets the host veto swiping (blocked chat, admins-only group, recording, multi-select...). */
    public interface SwipeGate {
        boolean canSwipe();
    }

    /** Replyable = a real, non-deleted message that has a sender (not a system / date row). */
    public static boolean isReplyable(@Nullable Message m) {
        return m != null
                && !Boolean.TRUE.equals(m.deleted)
                && m.senderId != null && !m.senderId.isEmpty();
    }

    public SwipeReplyHandler setGate(@Nullable SwipeGate gate) {
        this.gate = gate;
        return this;
    }

    public SwipeReplyHandler(
            Context ctx,
            List<Message> messages,
            String currentUid,
            OnSwipeReplyListener listener) {
        this.ctx        = ctx;
        this.messages   = messages;
        this.currentUid = currentUid;
        this.listener   = listener;

        final float d = ctx.getResources().getDisplayMetrics().density;
        triggerPx   = TRIGGER_DP * d;
        maxVisualPx = MAX_VISUAL_DP * d;
        flingMinPx  = FLING_MIN_DP * d;
        flingVelPxS = FLING_VEL_DP_S * d;
        lockPx      = LOCK_DP * d;
        iconMaxCxPx = ICON_MAX_CX_DP * d;
        chipBasePx  = CHIP_BASE_DP * d;
        chipGrowPx  = CHIP_GROW_DP * d;
        iconSmallPx = ICON_SMALL_DP * d;
        iconBigPx   = ICON_BIG_DP * d;
        popChipPx   = POP_CHIP_DP * d;

        try {
            Drawable dr = ContextCompat.getDrawable(ctx, com.callx.app.chat.R.drawable.ic_reply);
            if (dr != null) replyIcon = dr.mutate();
        } catch (Exception ignored) {}

        chipPaint.setStyle(Paint.Style.FILL);
        debuggable = (ctx.getApplicationInfo().flags & ApplicationInfo.FLAG_DEBUGGABLE) != 0;
        accent = readAccent();
        surfaceColor = readSurface();
    }

    private int readSurface() {
        final int night = ctx.getResources().getConfiguration().uiMode
                & android.content.res.Configuration.UI_MODE_NIGHT_MASK;
        return night == android.content.res.Configuration.UI_MODE_NIGHT_YES ? 0xFF2A3942 : 0xFFFFFFFF;
    }

    private int readAccent() {
        try { return com.callx.app.utils.ChatThemeManager.get(ctx).getPrimaryColor(); }
        catch (Exception e) { return COLOR_FALLBACK; }
    }

    /** Call when the chat theme colour changes (e.g. onResume); drags never look it up themselves. */
    public void refreshTheme() { accent = readAccent(); surfaceColor = readSurface(); }

    /** Rows whose bubble is expensive to re-rasterise: a hardware layer pays off only for these. */
    private static boolean isHeavy(@Nullable Message m) {
        if (m == null || m.type == null) return false;
        switch (m.type) {
            case "image": case "video": case "gif": case "sticker":
            case "multi_media": case "file":
                return true;
            default:
                return false;
        }
    }

    // ── ItemTouchHelper.Callback ───────────────────────────────────────────

    /** ItemTouchHelper.LEFT / RIGHT for this row, or 0 when it must not swipe (shared by both engines). */
    private int swipeFlagsFor(@NonNull RecyclerView.ViewHolder vh) {
        if (!ENABLE_SWIPE_REPLY) return 0;
        if (gate != null && !gate.canSwipe()) return 0;
        Message m = getMessageAt(vh.getBindingAdapterPosition());
        if (!isReplyable(m)) return 0; // deleted / system rows

        boolean isSent = currentUid != null && currentUid.equals(m.senderId);
        boolean isRtl  = vh.itemView.getLayoutDirection() == View.LAYOUT_DIRECTION_RTL;

        // Sent -> swipe left; Received -> swipe right (RTL flips)
        if (!isRtl) {
            return isSent ? ItemTouchHelper.LEFT : ItemTouchHelper.RIGHT;
        } else {
            return isSent ? ItemTouchHelper.RIGHT : ItemTouchHelper.LEFT;
        }
    }

    @Override
    public int getMovementFlags(@NonNull RecyclerView rv, @NonNull RecyclerView.ViewHolder vh) {
        final int swipeFlags = swipeFlagsFor(vh);
        if (swipeFlags == 0) return makeMovementFlags(0, 0);
        ensureOverlay(rv);   // touch-down path (not a draw pass) — safe place to add the view
        return makeMovementFlags(0, swipeFlags);
    }

    @Override
    public boolean onMove(@NonNull RecyclerView rv,
                          @NonNull RecyclerView.ViewHolder src,
                          @NonNull RecyclerView.ViewHolder dst) {
        return false; // drag-and-drop disabled
    }

    @Override
    public void onSwiped(@NonNull RecyclerView.ViewHolder vh, int direction) {
        // Unreachable (threshold/velocity disabled below) — never dismiss a row.
        vh.itemView.setTranslationX(0f);
    }

    /** >1 => ItemTouchHelper can never complete a swipe by distance; we only use dX as a signal. */
    @Override
    public float getSwipeThreshold(@NonNull RecyclerView.ViewHolder vh) { return 2.0f; }

    /** Disable the velocity path too: a fast fling would otherwise "dismiss" the row. */
    @Override
    public float getSwipeEscapeVelocity(float defaultValue) { return Float.MAX_VALUE; }

    @Override
    public float getSwipeVelocityThreshold(float defaultValue) { return 0f; }

    /** Fast spring-back (default ~250ms, scaled by distance). */
    @Override
    public long getAnimationDuration(@NonNull RecyclerView rv, int animationType,
                                     float animateDx, float animateDy) {
        return RECOVER_MS;
    }

    /** Row translation for a raw finger distance: 1:1 to the trigger, then heavy resistance. */
    private float visualAbs(float absDx) {
        if (absDx <= triggerPx) return absDx;
        return Math.min(maxVisualPx, triggerPx + (absDx - triggerPx) * 0.25f);
    }

    @Override
    public void onChildDraw(
            @NonNull Canvas c,
            @NonNull RecyclerView rv,
            @NonNull RecyclerView.ViewHolder vh,
            float dX, float dY,
            int actionState,
            boolean isCurrentlyActive) {

        if (actionState != ItemTouchHelper.ACTION_STATE_SWIPE) {
            super.onChildDraw(c, rv, vh, dX, dY, actionState, isCurrentlyActive);
            return;
        }
        processFrame(c, rv, vh, dX, isCurrentlyActive);
    }

    /** One gesture frame (from ItemTouchHelper's draw pass OR the light engine). c may be null. */
    private void processFrame(@Nullable Canvas c, @NonNull RecyclerView rv,
                              @NonNull RecyclerView.ViewHolder vh, float dX,
                              boolean isCurrentlyActive) {
        final View  item   = vh.itemView;
        final float absDx  = Math.abs(dX);
        perfTick();
        final float signed = (dX >= 0f ? 1f : -1f) * visualAbs(absDx);

        if (isCurrentlyActive) {
            if (!dragging || vh != dragVh) beginDrag(vh, dX);

            // finger velocity (px/s), lightly smoothed — used for flick-to-arm
            long now = SystemClock.uptimeMillis();
            if (lastT != 0L && now > lastT) {
                float v = (absDx - lastAbsDx) * 1000f / (now - lastT);
                velocity = 0.5f * velocity + 0.5f * v;
            }
            lastAbsDx = absDx;
            lastT     = now;

            // Clearly horizontal -> stop parents from stealing the gesture.
            if (!parentLocked && absDx > lockPx && rv.getParent() != null) {
                rv.getParent().requestDisallowInterceptTouchEvent(true);
                parentLocked = true;
            }

            boolean nowArmed = absDx >= triggerPx;
            if (nowArmed != armed) fireThresholdHaptic(item, nowArmed);   // tick once per crossing
            if (nowArmed && !armed) {
                // Arm-time prefetch (v1485: ~80ms after arming, cancelled when the finger drags back under the
                // trigger) - a brief cross-over no longer pays a Glide decode that competes with the drag frames.
                if (dragHeavy && dragMsg != null) {
                    rv.removeCallbacks(prefetchRun);
                    rv.postDelayed(prefetchRun, PREFETCH_DELAY_MS);
                }
            } else if (!nowArmed && armed) {
                rv.removeCallbacks(prefetchRun);
            }
            armed = nowArmed;                                // dragging back under = disarmed
        } else if (dragging && vh == dragVh) {
            // First non-active frame after the finger lifted = exact release position.
            onRelease(rv, item);
        }

        // Row moves by translationX only — zero layout passes. (Layer: see beginDrag, heavy rows only.)
        if (item.getTranslationX() != signed) SwipeOptimizer.setTranslationXSafe(item, signed);
        if (ENABLE_DRAG_SCALE && vh == dragVh) {
            final float sc = 1f - (1f - DRAG_SCALE_MIN) * Math.min(1f, absDx / triggerPx);
            if (item.getScaleX() != sc) { item.setScaleX(sc); item.setScaleY(sc); }
        }

        // Reveal chip + icon in the strip the row uncovers.
        final long now = SystemClock.uptimeMillis();
        float progress = Math.min(1f, absDx / triggerPx);
        final boolean isDragRow = (vh == dragVh);
        final boolean triggered = isDragRow && (isCurrentlyActive ? armed : fired);
        if (isDragRow) setPopTarget(triggered, now);      // arm -> pop up, disarm -> settle back
        final boolean show = progress > 0.05f;
        if (isDragRow && overlay != null && overlayRv == rv) {
            // Drag row: chip lives on the overlay view, RecyclerView's canvas stays untouched.
            revealItem = item; revealProgress = progress; revealSigned = signed; revealIsSent = dragIsSent;
            updateOverlay(show);
            if (popRunning(now) && show) {
                computeChipRect(dirty);
                overlay.postInvalidateOnAnimation(dirty.left, dirty.top, dirty.right, dirty.bottom);
            }
        } else {
            // Older row still recovering (or no overlay available): classic in-canvas draw.
            if (show && c != null) {
                boolean isSent = isDragRow ? dragIsSent : isSentRow(vh);
                drawReveal(c, item, progress, signed, isSent, isDragRow ? popAt(now) : 0f);
            }
            if (isDragRow && popRunning(now)) rv.postInvalidateOnAnimation();
        }
    }

    private void beginDrag(RecyclerView.ViewHolder vh, float dX) {
        dragging     = true;
        armed        = false;
        fired        = false;
        parentLocked = false;
        dragVh       = vh;
        dragPos      = vh.getBindingAdapterPosition();
        dragMsg      = getMessageAt(dragPos);   // captured once, used at release
        dragIsSent   = dragMsg != null && currentUid != null && currentUid.equals(dragMsg.senderId);
        // No hardware layer: translationX/scale are RenderNode properties, a layer only adds an
        // offscreen buffer per swipe. dragHeavy now only gates the arm-time thumbnail prefetch.
        dragHeavy = isHeavy(dragMsg);
        if (ENABLE_DRAG_SCALE) {
            final View iv = vh.itemView;
            final boolean rtl = iv.getLayoutDirection() == View.LAYOUT_DIRECTION_RTL;
            final boolean anchorRight = dragIsSent != rtl;      // sent bubble hugs the right edge
            iv.setPivotX(anchorRight ? iv.getWidth() : 0f);
            iv.setPivotY(iv.getHeight() / 2f);
        }
        cacheOverlayOffset();
        hasPrevDirty = false;
        perfLastNs = 0L; perfWorstNs = 0L; perfFrames = 0; perfSlow = 0;
        velocity     = 0f;
        lastAbsDx    = 0f;
        lastT        = 0L;
        resetPop();
    }

    /** Finger lifted: decide now. Reply is posted to the next frame (we are inside a draw pass). */
    private void onRelease(@NonNull RecyclerView rv, @NonNull View item) {
        dragging = false;
        unlockParent(rv);

        boolean flick = !armed && lastAbsDx >= flingMinPx && velocity >= flingVelPxS;
        if ((armed || flick) && !fired && dragMsg != null) {
            long now = SystemClock.uptimeMillis();
            if (now - lastTriggerTime >= DEBOUNCE_MS) {
                fired           = true;
                lastTriggerTime = now;
                fireHaptic(item, true);
                final FireTask task = new FireTask(rv, dragVh, dragMsg, dragPos);
                pendingFire = task;
                // Reply bar + keyboard change layout: let the spring-back finish first
                // (clearView posts the task); the delayed post is only a safety net.
                if (DEFER_REPLY_UNTIL_RECOVER) rv.postDelayed(task, FIRE_SAFETY_MS);
                else rv.post(task);
            }
        }
    }

    @Override
    public void clearView(@NonNull RecyclerView rv, @NonNull RecyclerView.ViewHolder vh) {
        super.clearView(rv, vh);
        if (vh.itemView.getScaleX() != 1f) { vh.itemView.setScaleX(1f); vh.itemView.setScaleY(1f); }
        SwipeOptimizer.springBack(vh.itemView);

        // Fallback: view cleared before any non-active frame was drawn.
        if (dragging && vh == dragVh) onRelease(rv, vh.itemView);

        // Another (older) row finished recovering — keep the current drag's state.
        if (dragVh != null && vh != dragVh) return;

        // Row is back at rest: now (next frame) start the reply bar / keyboard.
        final FireTask task = pendingFire;
        if (task != null) rv.post(task);
        updateOverlay(false);
        revealItem = null;
        perfFlush();

        unlockParent(rv);
        dragVh = null;
        dragMsg = null;
        dragPos = RecyclerView.NO_POSITION;
        dragging = armed = fired = false;
        velocity = lastAbsDx = 0f;
        lastT = 0L;
        resetPop();
    }

    private void unlockParent(RecyclerView rv) {
        if (parentLocked && rv.getParent() != null) {
            rv.getParent().requestDisallowInterceptTouchEvent(false);
        }
        parentLocked = false;
    }

    // ── Drawing ────────────────────────────────────────────────────────────

    /**
     * signedVisual > 0: row moved right (received) -> strip is at the LEFT edge.
     * signedVisual < 0: row moved left  (sent)     -> strip is at the RIGHT edge.
     */
    private void drawReveal(Canvas c, View item, float progress, float signedVisual,
                            boolean isSent, float pop) {
        final float strip = Math.abs(signedVisual);
        final float off   = Math.min(strip * 0.5f, iconMaxCxPx);
        final float cx    = signedVisual >= 0f ? item.getLeft() + off : item.getRight() - off;
        final float cy    = item.getTop() + item.getHeight() / 2f;
        final int   color = accent;

        // pop is 0..1 (+ a little overshoot on arm). Look: surface-colour disc with accent icon that
        // fills with the accent colour (white icon) once the reply is armed.
        final float popC = Math.max(0f, Math.min(1f, pop));
        final float chipProgress = Math.min(1f, progress * 1.3f);
        final float chipScale = ICON_START_SCALE + (1f - ICON_START_SCALE) * chipProgress;
        final int fill = lerpColor(surfaceColor, color, popC);
        final int alpha = (int) (255 * chipProgress);
        chipPaint.setColor((fill & 0x00FFFFFF) | (alpha << 24));
        final float radius = (chipBasePx + chipGrowPx * chipProgress + popChipPx * pop) * chipScale;
        c.drawCircle(cx, cy, radius, chipPaint);

        if (replyIcon != null) {
            // icon: 0.6 -> 1 with the drag, then the arm "pop" overshoots it
            final float iconScale = ICON_START_SCALE + (1f - ICON_START_SCALE) * Math.min(1f, progress);
            float sz = (iconSmallPx + (iconBigPx - iconSmallPx) * pop) * iconScale;
            int   h  = (int) (sz / 2f);
            replyIcon.setBounds((int) cx - h, (int) cy - h, (int) cx + h, (int) cy + h);
            replyIcon.setAlpha((int) (255 * Math.min(1f, progress * 1.6f)));
            if (popC > 0.5f) {                                       // armed: white icon on accent disc
                if (iconFilterWhite == null) iconFilterWhite = new PorterDuffColorFilter(0xFFFFFFFF, PorterDuff.Mode.SRC_IN);
                replyIcon.setColorFilter(iconFilterWhite);
            } else {
                if (iconFilter == null || iconFilterColor != color) {   // PERF: no per-frame alloc
                    iconFilter = new PorterDuffColorFilter(color, PorterDuff.Mode.SRC_IN);
                    iconFilterColor = color;
                }
                replyIcon.setColorFilter(iconFilter);
            }
            replyIcon.draw(c);
        }
    }

    private static int lerpColor(int a, int b, float t) {
        if (t <= 0f) return a;
        if (t >= 1f) return b;
        final int ar = (a >> 16) & 0xFF, ag = (a >> 8) & 0xFF, ab = a & 0xFF;
        final int br = (b >> 16) & 0xFF, bg = (b >> 8) & 0xFF, bb = b & 0xFF;
        return 0xFF000000 | ((int) (ar + (br - ar) * t) << 16)
                | ((int) (ag + (bg - ag) * t) << 8) | (int) (ab + (bb - ab) * t);
    }

    // ── Pop animation (own clock, driven from onChildDraw) ─────────────────

    private float popAt(long now) {
        if (popT0 == 0L) return popTo;
        float t = Math.min(1f, (now - popT0) / (float) POP_MS);
        Interpolator ip = popTo > popFrom ? POP_IN : POP_OUT;
        return popFrom + (popTo - popFrom) * ip.getInterpolation(t);
    }

    private boolean popRunning(long now) {
        return popT0 != 0L && now - popT0 < POP_MS;
    }

    private void setPopTarget(boolean on, long now) {
        if (on == popTarget) return;
        popFrom   = popAt(now);
        popTo     = on ? 1f : 0f;
        popT0     = now;
        popTarget = on;
    }

    private void resetPop() {
        popFrom = popTo = 0f;
        popT0 = 0L;
        popTarget = false;
    }

    // ── Haptic ─────────────────────────────────────────────────────────────

    /** Arm / disarm tick: API 34 gesture-threshold constants, old KEYBOARD_PRESS below that. */
    private void fireThresholdHaptic(View v, boolean activate) {
        if (!ENABLE_HAPTICS) return;
        if (Build.VERSION.SDK_INT >= 34) {
            v.performHapticFeedback(activate
                    ? HapticFeedbackConstants.GESTURE_THRESHOLD_ACTIVATE
                    : HapticFeedbackConstants.GESTURE_THRESHOLD_DEACTIVATE);
        } else if (activate) {
            v.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_PRESS);
        }
    }

    private void fireHaptic(View v, boolean heavy) {
        if (!ENABLE_HAPTICS) return;
        v.performHapticFeedback(heavy
                ? HapticFeedbackConstants.LONG_PRESS
                : HapticFeedbackConstants.KEYBOARD_PRESS);
    }

    // ── Attach (classic ItemTouchHelper or light engine) ───────────────────

    /** Hooks this handler to the list. Replaces `new ItemTouchHelper(handler).attachToRecyclerView(rv)`. */
    public void attachTo(@NonNull RecyclerView rv) {
        if (USE_LIGHT_ENGINE) {
            rv.addOnItemTouchListener(new LightEngine(rv));
        } else {
            new ItemTouchHelper(this).attachToRecyclerView(rv);
        }
    }

    /**
     * Own touch tracking: decides horizontal-vs-vertical by slop, owns the gesture once horizontal,
     * moves the row (translationX) and the overlay chip, and springs back with a SpringAnimation (damping 0.7).
     * Nothing here invalidates the RecyclerView. All reply logic (arm / release / defer / perf)
     * is the same {@link #processFrame} the ItemTouchHelper path uses.
     */
    private final class LightEngine implements RecyclerView.OnItemTouchListener {
        private final RecyclerView rv;
        private final int slop;
        private RecyclerView.ViewHolder cand;
        private int   candFlags;
        private float downX, downY, rawDx;
        private int   pointerId = -1;
        private boolean engaged;
        private SpringAnimation recover;

        LightEngine(RecyclerView rv) {
            this.rv = rv;
            this.slop = ViewConfiguration.get(rv.getContext()).getScaledTouchSlop();
        }

        @Override
        public boolean onInterceptTouchEvent(@NonNull RecyclerView r, @NonNull MotionEvent e) {
            switch (e.getActionMasked()) {
                case MotionEvent.ACTION_DOWN: {
                    if (recover != null) recover.skipToEnd();   // previous row snaps home (reply still fires)
                    cand = null;
                    engaged = false;
                    final View child = r.findChildViewUnder(e.getX(), e.getY());
                    if (child != null) {
                        final RecyclerView.ViewHolder vh = r.getChildViewHolder(child);
                        final int f = swipeFlagsFor(vh);
                        if (f != 0) {
                            cand = vh;
                            candFlags = f;
                            downX = e.getX();
                            downY = e.getY();
                            pointerId = e.getPointerId(0);
                            rawDx = 0f;
                            ensureOverlay(r);
                        }
                    }
                    return false;
                }
                case MotionEvent.ACTION_MOVE: {
                    if (engaged) return true;
                    if (cand == null) return false;
                    final int idx = e.findPointerIndex(pointerId);
                    if (idx < 0) { cand = null; return false; }
                    final float dx = e.getX(idx) - downX, dy = e.getY(idx) - downY;
                    final float adx = Math.abs(dx), ady = Math.abs(dy);
                    if (ady > slop && ady >= adx) { cand = null; return false; }   // vertical: RV scrolls
                    if (adx > slop && adx > ady * 1.2f) {
                        final boolean right = dx > 0f;
                        final int need = right ? ItemTouchHelper.RIGHT : ItemTouchHelper.LEFT;
                        if ((candFlags & need) == 0) { cand = null; return false; }  // wrong direction
                        engaged = true;
                        dragMove(e);          // this event is consumed here, so apply it now
                        return true;
                    }
                    return false;
                }
                case MotionEvent.ACTION_UP:
                case MotionEvent.ACTION_CANCEL:
                    cand = null;
                    engaged = false;
                    return false;
                default:
                    return false;
            }
        }

        @Override
        public void onTouchEvent(@NonNull RecyclerView r, @NonNull MotionEvent e) {
            if (!engaged || cand == null) return;
            switch (e.getActionMasked()) {
                case MotionEvent.ACTION_MOVE:   dragMove(e); break;
                case MotionEvent.ACTION_UP:     finishGesture(false); break;
                case MotionEvent.ACTION_CANCEL: finishGesture(true);  break;
                default: break;
            }
        }

        @Override
        public void onRequestDisallowInterceptTouchEvent(boolean disallow) {
            if (disallow && !engaged) cand = null;           // a child (seekbar, carousel) wants the gesture
        }

        private void dragMove(@NonNull MotionEvent e) {
            final int idx = e.findPointerIndex(pointerId);
            if (idx < 0 || cand == null) return;
            final float dx = e.getX(idx) - downX;
            final boolean right = (candFlags & ItemTouchHelper.RIGHT) != 0;
            rawDx = right ? Math.max(0f, dx) : Math.min(0f, dx);   // one-sided, like ItemTouchHelper
            processFrame(null, rv, cand, rawDx, true);
        }

        private void finishGesture(boolean cancelled) {
            final RecyclerView.ViewHolder vh = cand;
            cand = null;
            engaged = false;
            if (vh == null) return;
            if (cancelled) { armed = false; velocity = 0f; }  // a cancelled gesture never replies
            processFrame(null, rv, vh, rawDx, false);        // release decision happens here
            startRecover(vh, rawDx);
        }

        /** Inverse of visualAbs(): raw finger distance that produces a given visual translation. */
        private float rawFromVisual(float visAbs) {
            if (visAbs <= triggerPx) return visAbs;
            return triggerPx + (visAbs - triggerPx) / 0.25f;
        }

        // v1485: ONE spring + holder reused for every swipe (was SpringAnimation + FloatValueHolder + SpringForce per swipe).
        private SpringAnimation recoverAnim;
        private final FloatValueHolder recoverHolder = new FloatValueHolder();
        private RecyclerView.ViewHolder recoverVh;
        private float recoverDir;

        private SpringAnimation recoverSpring() {
            if (recoverAnim != null) return recoverAnim;
            final SpringAnimation a = new SpringAnimation(recoverHolder);
            a.setSpring(new SpringForce(0f)
                    .setDampingRatio(SPRING_DAMPING)
                    .setStiffness(SPRING_STIFFNESS));
            a.setMinimumVisibleChange(0.5f);   // px
            a.addUpdateListener((anim, value, velocity) -> {
                final RecyclerView.ViewHolder vh = recoverVh;
                if (vh == null) return;
                final float dir = recoverDir;
                if (value * dir > 0f) {
                    processFrame(null, rv, vh, dir * rawFromVisual(Math.abs(value)), false);
                } else {
                    // small bounce past rest: just the row, the chip is already gone
                    SwipeOptimizer.setTranslationXSafe(vh.itemView, value);
                }
            });
            a.addEndListener((anim, canceled, value, velocity) -> {
                if (recover == anim) recover = null;
                final RecyclerView.ViewHolder vh = recoverVh;
                recoverVh = null;
                if (vh == null) return;
                vh.itemView.setTranslationX(0f);
                clearView(rv, vh);                           // scale off, fire reply, hide chip
            });
            recoverAnim = a;
            return a;
        }

        private void startRecover(@NonNull final RecyclerView.ViewHolder vh, final float fromRaw) {
            final float dir = fromRaw >= 0f ? 1f : -1f;
            final float fromVis = dir * visualAbs(Math.abs(fromRaw));
            if (Math.abs(fromVis) < 0.5f) { clearView(rv, vh); return; }
            final SpringAnimation a = recoverSpring();
            if (a.isRunning()) a.skipToEnd();                // previous row snaps home first (its end listener runs now)
            recoverVh = vh;
            recoverDir = dir;
            recoverHolder.setValue(fromVis);
            a.setStartValue(fromVis);
            recover = a;
            a.start();
        }
    }

    // ── Reveal overlay ─────────────────────────────────────────────────────

    /** Transparent, touch-transparent view in the activity's content frame; paints chip + icon only. */
    private static final class RevealOverlay extends View {
        interface Painter { void paint(Canvas c, RevealOverlay self); }
        Painter painter;
        boolean active;

        RevealOverlay(Context c) {
            super(c);
            setWillNotDraw(false);
            setClickable(false);
            setFocusable(false);
            setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_NO);
        }

        @Override protected void onDraw(Canvas c) {
            if (active && painter != null) painter.paint(c, this);
        }
    }

    /** v1409: build the overlay at idle time instead of on the first ACTION_DOWN. */
    public void prewarm(@NonNull RecyclerView rv) {
        ensureOverlay(rv);
    }

    /** Adds the overlay once per RecyclerView. Never called from a draw pass. */
    private void ensureOverlay(@NonNull RecyclerView rv) {
        if (overlay != null && overlayRv == rv && overlay.getParent() != null) return;
        try {
            View root = rv.getRootView();
            View content = root != null ? root.findViewById(android.R.id.content) : null;
            if (!(content instanceof FrameLayout)) { overlay = null; return; }
            if (overlay != null && overlay.getParent() instanceof ViewGroup) {
                ((ViewGroup) overlay.getParent()).removeView(overlay);
            }
            final RevealOverlay ov = new RevealOverlay(ctx);
            ov.painter = this::paintOverlay;
            ((FrameLayout) content).addView(ov, new FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
            overlay = ov;
            overlayRv = rv;
            rv.addOnAttachStateChangeListener(new View.OnAttachStateChangeListener() {
                @Override public void onViewAttachedToWindow(@NonNull View v) {}
                @Override public void onViewDetachedFromWindow(@NonNull View v) {
                    v.removeOnAttachStateChangeListener(this);
                    // CRASH FIX (NPE in ViewGroup.dispatchDetachedFromWindow, seen on activity destroy):
                    // this callback runs INSIDE the parent's detach loop (the RecyclerView is a
                    // descendant of android.R.id.content, which is also the overlay's parent).
                    // ViewGroup.dispatchDetachedFromWindow() iterates mChildren with a cached
                    // child COUNT; removing the overlay from `content` right here shrinks
                    // mChildren mid-iteration, so a later index reads null ->
                    // "Attempt to invoke dispatchDetachedFromWindow() on a null object reference".
                    // Rule: never add/remove views of an ancestor from a detach callback.
                    //
                    // So: (1) neutralise the overlay immediately — no hierarchy change, so it is
                    // safe mid-detach: inactive + no painter means onDraw paints nothing and the
                    // activity reference is dropped; (2) remove it from its parent only AFTER the
                    // current detach pass is finished, via a main-looper post (a plain
                    // ov.post() is NOT usable: a detached view only runs posts on re-attach).
                    ov.active = false;
                    ov.painter = null;                      // drop the handler -> activity reference
                    if (overlay == ov) { overlay = null; overlayRv = null; revealItem = null; }
                    new Handler(Looper.getMainLooper()).post(() -> {
                        if (ov.getParent() instanceof ViewGroup) ((ViewGroup) ov.getParent()).removeView(ov);
                    });
                }
            });
        } catch (Throwable t) {
            overlay = null;                                  // fall back to in-canvas drawing
            overlayRv = null;
        }
    }

    /** rv -> overlay offset; read once per drag (the list does not move while the finger is swiping). */
    private void cacheOverlayOffset() {
        final RecyclerView rv = overlayRv;
        final RevealOverlay ov = overlay;
        if (rv == null || ov == null) return;
        rv.getLocationInWindow(locA);
        ov.getLocationInWindow(locB);
        ovOffX = locA[0] - locB[0];
        ovOffY = locA[1] - locB[1];
    }

    /** Chip bounds (+ margin) in overlay coordinates, for dirty-rect invalidation. */
    private void computeChipRect(@NonNull Rect out) {
        final View item = revealItem;
        if (item == null) { out.setEmpty(); return; }
        final float strip = Math.abs(revealSigned);
        final float off   = Math.min(strip * 0.5f, iconMaxCxPx);
        final float cx    = (revealSigned >= 0f ? item.getLeft() + off : item.getRight() - off) + ovOffX;
        final float cy    = item.getTop() + item.getHeight() / 2f + ovOffY;
        final float r     = chipBasePx + chipGrowPx + popChipPx * 1.4f + 3f * chipBasePx / CHIP_BASE_DP;
        out.set((int) (cx - r), (int) (cy - r), (int) Math.ceil(cx + r), (int) Math.ceil(cy + r));
    }

    private void updateOverlay(boolean show) {
        final RevealOverlay ov = overlay;
        if (ov == null) return;
        final boolean was = ov.active;
        ov.active = show;
        if (!show && !was) return;
        // Invalidate only where the chip was + where it is now, never the whole screen overlay.
        computeChipRect(dirty);
        if (hasPrevDirty) dirty.union(prevDirty);
        if (dirty.isEmpty()) { ov.invalidate(); return; }
        ov.invalidate(dirty.left, dirty.top, dirty.right, dirty.bottom);
        computeChipRect(prevDirty);
        hasPrevDirty = show;
    }

    private void paintOverlay(Canvas c, RevealOverlay ov) {
        final RecyclerView rv = overlayRv;
        final View item = revealItem;
        if (rv == null || item == null) return;
        c.save();
        c.translate(ovOffX, ovOffY);
        c.clipRect(0, 0, rv.getWidth(), rv.getHeight());
        drawReveal(c, item, revealProgress, revealSigned, revealIsSent,
                popAt(SystemClock.uptimeMillis()));
        c.restore();
    }

    // ── Deferred reply dispatch ────────────────────────────────────────────

    private final class FireTask implements Runnable {
        private final RecyclerView rv;
        private final RecyclerView.ViewHolder vh;
        private final Message msg;
        private final int pos;
        private boolean done;

        FireTask(RecyclerView rv, RecyclerView.ViewHolder vh, Message msg, int pos) {
            this.rv = rv; this.vh = vh; this.msg = msg; this.pos = pos;
        }

        @Override public void run() {
            if (done) return;
            done = true;
            rv.removeCallbacks(this);
            if (pendingFire == this) pendingFire = null;
            if (!rv.isAttachedToWindow()) return;           // screen gone while the row was recovering
            if (listener != null) listener.onSwipeReply(msg, pos);
            // One soft pulse on the replied-to bubble (only if the holder still shows that row).
            if (ENABLE_REPLY_PULSE && vh != null && vh.getBindingAdapterPosition() == pos) {
                try { com.callx.app.chat.ui.MessageHighlightAnimator.pulseReplyTarget(vh.itemView, accent); }
                catch (Throwable ignored) {}
            }
        }
    }

    // ── Debug perf log (debuggable builds only) ────────────────────────────

    private void perfTick() {
        if (!debuggable || !ENABLE_SWIPE_PERF_LOG) return;
        final long n = System.nanoTime();
        if (perfLastNs != 0L) {
            final long d = n - perfLastNs;
            if (d < IDLE_GAP_NS) {                           // longer gaps = finger resting, not a frame
                perfFrames++;
                if (d > SLOW_FRAME_NS) perfSlow++;
                if (d > perfWorstNs) perfWorstNs = d;
            }
        }
        perfLastNs = n;
    }

    private void perfFlush() {
        if (!debuggable || !ENABLE_SWIPE_PERF_LOG || perfFrames == 0) return;
        Log.d(PERF_TAG, String.format(Locale.US,
                "swipe: frames=%d slow(>20ms)=%d worstGap=%.1fms heavyRow=%b overlay=%b",
                perfFrames, perfSlow, perfWorstNs / 1_000_000f, dragHeavy, overlay != null));
        perfFrames = 0; perfSlow = 0; perfWorstNs = 0L; perfLastNs = 0L;
    }

    // ── Utils ──────────────────────────────────────────────────────────────

    private boolean isSentRow(RecyclerView.ViewHolder vh) {
        Message m = getMessageAt(vh.getBindingAdapterPosition());
        return m != null && currentUid != null && currentUid.equals(m.senderId);
    }

    private Message getMessageAt(int pos) {
        if (messages == null || pos < 0 || pos >= messages.size()) return null;
        return messages.get(pos);
    }
}
