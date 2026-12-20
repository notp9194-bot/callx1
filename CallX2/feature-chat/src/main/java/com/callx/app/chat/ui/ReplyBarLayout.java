package com.callx.app.chat.ui;

import android.content.Context;
import android.graphics.Rect;
import android.util.AttributeSet;
import android.view.TouchDelegate;
import android.view.View;
import android.view.animation.AccelerateInterpolator;
import android.view.animation.DecelerateInterpolator;
import android.widget.FrameLayout;
import android.widget.ImageButton;
import android.widget.ImageView;
import android.widget.TextView;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import com.callx.app.chat.R;

/**
 * v817: reply-preview row that lives INSIDE the input capsule ({@link ChatInputBarContainer}),
 * exactly like the voice-recording bar does. Showing it makes the capsule itself grow upward
 * (the capsule's own height-reveal animation plays) with the reply card on top and the normal
 * input row below, so reply + input read as ONE expanded rounded container.
 *
 * <p>History: v814 merged a separate sibling bar with the capsule through background swaps;
 * v816 added fade/rise animation and the 48dp close touch target. v817 removed the merge hack
 * (no more mergeCapsule / bg_chat_input_capsule_reply) — the capsule is always the one pill.
 * Call sites keep using plain setVisibility(VISIBLE/GONE).</p>
 *
 * <ul>
 *  <li>Show: fade + small rise (180ms) while the capsule expands.</li>
 *  <li>Hide: fade + small drop (130ms); real GONE (and capsule shrink) happens after it.</li>
 *  <li>The close button keeps its small 26dp look but has a 48dp touch target.</li>
 * </ul>
 */
public class ReplyBarLayout extends FrameLayout {

    private static final long ENTER_MS = 180L;
    private static final long EXIT_MS  = 130L;
    private static final int  MIN_TOUCH_DP = 48;

    // PERF: one shared instance each — show/hide used to allocate a new interpolator on every swipe-reply / cancel.
    private static final AccelerateInterpolator EXIT_INTERP  = new AccelerateInterpolator();
    private static final DecelerateInterpolator ENTER_INTERP = new DecelerateInterpolator();

    // v1483: FIXED-HEIGHT card. Height never depends on text lines / thumb / type, so swipe-replying to a
    // text, photo, audio or file message gives the SAME capsule height (no up/down jump on retarget, no
    // late re-wrap when an async thumb arrives). Scales only with the user's font size (constant per Activity).
    public static final int HEIGHT_DP = 56;
    private static final int ACCENT_DP = 4;
    private static final int TEXT_START_DP = 10;      // gap after accent line
    private static final int TEXT_END_PLAIN_DP = 32;  // room for the close button when there is no thumb
    private static final int TEXT_END_THUMB_DP = 10;
    private static final int NAME_TEXT_GAP_DP = 2;
    private static final int CLOSE_DP = 26;
    private static final int CLOSE_MARGIN_DP = 6;

    /** Card height (== thumb edge) in px for this context. Shared with ReplyPreviewBinder so Glide sizes match. */
    public static int heightPx(@NonNull Context c) {
        final float fs = Math.max(1f, Math.min(1.3f, c.getResources().getConfiguration().fontScale));
        return Math.round(HEIGHT_DP * c.getResources().getDisplayMetrics().density * fs);
    }

    private final float density;
    private final int heightPx, accentPx, textStartPx, textEndPlainPx, textEndThumbPx, gapPx, closePx, closeMarginPx;
    private boolean exiting;

    // v1485 PERF: local layout boundary. The card's size never depends on its content (height fixed, width = parent), so a
    // content change (setText / icon / thumb / Glide drawable) used to requestLayout() up through the capsule to the WHOLE chat
    // window (RecyclerView included) for nothing. While the card is shown and laid out, such requests are swallowed and
    // re-measured/laid out locally on the next animation frame (before that frame's draw -> no stale frame).
    private boolean selfBoundary;
    private boolean localPending;
    private boolean localPass;
    private final Runnable localRelayout = new Runnable() {
        @Override public void run() {
            localPending = false;
            if (!selfBoundary || !isAttachedToWindow() || getVisibility() != VISIBLE) return;
            final int w = getWidth();
            if (w <= 0) return;
            localPass = true;
            try {
                forceLayout();   // measure()/layout() skip when specs + bounds are unchanged unless forced
                measure(exact(w), exact(heightPx));
                layout(getLeft(), getTop(), getRight(), getBottom());
            } finally {
                localPass = false;
            }
        }
    };

    @Override
    public void requestLayout() {
        if (selfBoundary && !localPass) {
            if (!localPending) { localPending = true; postOnAnimation(localRelayout); }
            return;
        }
        super.requestLayout();
    }

    /**
     * v1485: show for a (re)targeted reply. Retarget while already shown = nothing to do (no alpha/translation/visibility
     * writes); retarget while the exit animation runs cancels it.
     */
    public void showForReply() {
        if (getVisibility() == VISIBLE && !exiting) return;
        setAlpha(1f);
        setTranslationY(0f);
        setVisibility(VISIBLE);
    }

    // PERF (same idea as the recording bar's cached LayoutRecordingBarBinding): child views are
    // resolved ONCE in onFinishInflate, so bind() and onLayout() never call findViewById again.
    private TextView  tvName;
    private TextView  tvText;
    private ImageView ivThumb;
    private ImageButton btnClose;
    private View      accent;

    // PERF: reused across layout passes (onLayout used to allocate a Rect + TouchDelegate on
    // EVERY pass, including every keyboard / capsule-height relayout while the reply is shown).
    private final Rect hit = new Rect();
    private final Rect lastHit = new Rect();
    private boolean hasDelegate;

    public ReplyBarLayout(@NonNull Context c) { this(c, null, 0); }
    public ReplyBarLayout(@NonNull Context c, @Nullable AttributeSet a) { this(c, a, 0); }
    public ReplyBarLayout(@NonNull Context c, @Nullable AttributeSet a, int s) {
        super(c, a, s);
        density = c.getResources().getDisplayMetrics().density;
        heightPx       = heightPx(c);
        accentPx       = Math.round(ACCENT_DP * density);
        textStartPx    = Math.round(TEXT_START_DP * density);
        textEndPlainPx = Math.round(TEXT_END_PLAIN_DP * density);
        textEndThumbPx = Math.round(TEXT_END_THUMB_DP * density);
        gapPx          = Math.round(NAME_TEXT_GAP_DP * density);
        closePx        = Math.round(CLOSE_DP * density);
        closeMarginPx  = Math.round(CLOSE_MARGIN_DP * density);
    }

    @Override
    protected void onFinishInflate() {
        super.onFinishInflate();
        tvName   = findViewById(R.id.tv_reply_bar_name);
        tvText   = findViewById(R.id.tv_reply_bar_text);
        ivThumb  = findViewById(R.id.iv_reply_bar_thumb);
        btnClose = findViewById(R.id.btn_cancel_reply);
        accent   = findViewById(R.id.view_reply_accent);
    }

    @Nullable public TextView  nameView()   { return tvName; }
    @Nullable public TextView  textView()   { return tvText; }
    @Nullable public ImageView thumbView()  { return ivThumb; }
    @Nullable public ImageButton closeView(){ return btnClose; }
    @Nullable public View      accentView() { return accent; }

    // ── Visibility + animation ─────────────────────────────────────────────

    @Override
    public void setVisibility(int visibility) {
        if (visibility != VISIBLE || getVisibility() != VISIBLE) selfBoundary = false;   // real layout pass needed (GONE <-> VISIBLE)
        if (visibility == GONE && getVisibility() == VISIBLE && !exiting && isLaidOut()) {
            exiting = true;
            animate().cancel();
            animate().alpha(0f).translationY(6f * density)
                    .setDuration(EXIT_MS)
                    .setInterpolator(EXIT_INTERP)
                    .withLayer()   // PERF: GPU texture only while animating, released after
                    .withEndAction(this::finishHide)
                    .start();
            return; // real GONE happens in finishHide()
        }
        if (visibility == VISIBLE && exiting) {          // re-targeted while hiding
            animate().cancel();
            exiting = false;
            setAlpha(1f);
            setTranslationY(0f);
        }
        super.setVisibility(visibility);
    }

    private void finishHide() {
        if (!exiting) return;
        exiting = false;
        selfBoundary = false;
        super.setVisibility(GONE);   // -> container re-measures, capsule shrinks
        setAlpha(1f);
        setTranslationY(0f);
    }

    @Override
    protected void onVisibilityChanged(@NonNull View changedView, int visibility) {
        super.onVisibilityChanged(changedView, visibility);
        if (changedView != this) return;
        selfBoundary = false;
        if (visibility == VISIBLE) {
            animate().cancel();
            setAlpha(0f);
            setTranslationY(8f * density);
            animate().alpha(1f).translationY(0f)
                    .setDuration(ENTER_MS)
                    .setInterpolator(ENTER_INTERP)
                    .withLayer()   // PERF: GPU texture only while animating, released after
                    .start();
        }
    }

    @Override
    protected void onDetachedFromWindow() {
        selfBoundary = false;
        removeCallbacks(localRelayout);
        localPending = false;
        animate().cancel();
        if (exiting) {
            exiting = false;
            super.setVisibility(GONE);
        }
        setAlpha(1f);
        setTranslationY(0f);
        super.onDetachedFromWindow();
    }

    // ── Single-pass fixed-height measure / layout (no nested LinearLayouts, no double measure) ─────

    private static int exact(int px) { return MeasureSpec.makeMeasureSpec(px, MeasureSpec.EXACTLY); }

    private static boolean shown(@Nullable View v) { return v != null && v.getVisibility() != GONE; }

    @Override
    protected void onMeasure(int widthMeasureSpec, int heightMeasureSpec) {
        final int w = MeasureSpec.getMode(widthMeasureSpec) == MeasureSpec.UNSPECIFIED
                ? 0 : MeasureSpec.getSize(widthMeasureSpec);
        final int h = heightPx;                       // height spec from the parent is deliberately ignored
        setMeasuredDimension(w, h);

        final int exactH = exact(h);
        if (shown(accent)) accent.measure(exact(accentPx), exactH);
        final boolean hasThumb = shown(ivThumb);
        if (hasThumb) ivThumb.measure(exact(h), exactH);   // square tile = card height
        if (shown(btnClose)) btnClose.measure(exact(closePx), exact(closePx));

        final int avail = Math.max(0, w - accentPx - textStartPx
                - (hasThumb ? h + textEndThumbPx : textEndPlainPx));
        final int at = MeasureSpec.makeMeasureSpec(avail, MeasureSpec.AT_MOST);
        final int un = MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED);
        if (shown(tvName)) tvName.measure(at, un);
        if (shown(tvText)) tvText.measure(at, un);
    }

    @Override
    protected void onLayout(boolean changed, int l, int t, int r, int b) {
        final int w = r - l;
        final int h = b - t;
        final boolean rtl = getLayoutDirection() == LAYOUT_DIRECTION_RTL;

        if (shown(accent)) place(accent, 0, 0, accentPx, h, w, rtl);
        if (shown(ivThumb)) place(ivThumb, w - ivThumb.getMeasuredWidth(), 0, w, h, w, rtl);

        final int textLeft = accentPx + textStartPx;
        final int nameH = shown(tvName) ? tvName.getMeasuredHeight() : 0;
        final int textH = shown(tvText) ? tvText.getMeasuredHeight() : 0;
        final int pairH = nameH + (nameH > 0 && textH > 0 ? gapPx : 0) + textH;
        final int top = Math.max(0, (h - pairH) / 2);   // name + text centred as one block
        if (nameH > 0) place(tvName, textLeft, top, textLeft + tvName.getMeasuredWidth(), top + nameH, w, rtl);
        if (textH > 0) {
            final int tTop = top + nameH + (nameH > 0 ? gapPx : 0);
            place(tvText, textLeft, tTop, textLeft + tvText.getMeasuredWidth(), tTop + textH, w, rtl);
        }
        if (shown(btnClose)) {
            place(btnClose, w - closeMarginPx - closePx, closeMarginPx, w - closeMarginPx,
                    closeMarginPx + closePx, w, rtl);
        }
        updateCloseTouchDelegate();
        selfBoundary = getVisibility() == VISIBLE;   // from now on content changes re-layout locally
    }

    /** Lays a child out in start-based coordinates (mirrors for RTL). */
    private static void place(@NonNull View v, int l, int t, int r, int b, int w, boolean rtl) {
        if (rtl) v.layout(w - r, t, w - l, b); else v.layout(l, t, r, b);
    }

    // ── 48dp touch target for the (visually small) close button ─────────────

    private void updateCloseTouchDelegate() {
        final View close = btnClose;
        if (close == null || close.getVisibility() != VISIBLE) return;
        close.getHitRect(hit);
        int min = (int) (MIN_TOUCH_DP * density);
        int padX = Math.max(0, (min - hit.width()) / 2);
        int padY = Math.max(0, (min - hit.height()) / 2);
        hit.inset(-padX, -padY);
        hit.intersect(0, 0, getWidth(), getHeight());
        // PERF: only rebuild the delegate when the touch rect really moved.
        if (hasDelegate && hit.equals(lastHit)) return;
        lastHit.set(hit);
        hasDelegate = true;
        setTouchDelegate(new TouchDelegate(new Rect(hit), close));
    }
}
