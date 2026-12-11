package com.callx.app.chat.ui;

import android.content.Context;
import android.util.AttributeSet;
import android.view.View;
import android.view.ViewGroup;
import android.widget.EditText;
import android.widget.TextView;

import com.callx.app.chat.R;

/**
 * Lightweight input-bar container.
 *
 * <p>The old input bar paid for this hierarchy on every keyboard, line-count,
 * and icon-state relayout:</p>
 *
 * <pre>
 * floating stack -> horizontal row -> MaterialCardView -> ConstraintLayout
 * </pre>
 *
 * <p>This view owns the capsule's small, fixed layout directly. It keeps the
 * input controls and the lazy recording bar as direct children, so one custom
 * measure/layout pass replaces three generic ViewGroup passes. The recording
 * bar remains lazy and can replace the normal controls without hiding the
 * capsule itself.</p>
 *
 * <p>v817: the reply preview ({@code ll_reply_bar}, lazy ViewStub) is also a direct child.
 * When shown it is laid out as a card on TOP of the capsule's content (input row or recording
 * bar), so the one pill simply grows taller — same "expanding input bar" feel as recording.</p>
 */
public final class ChatInputBarContainer extends ViewGroup {

    private static final int INPUT_ROW_HORIZONTAL_INSET_DP = 4;
    private static final int INPUT_ROW_VERTICAL_INSET_DP = 6;
    private static final int FIXED_ICON_SLOT_DP = 34;

    /** v955: the capsule grows up to this many text lines; past it the expand button appears. */
    static final int MAX_CAPSULE_LINES = 10;

    private final int horizontalInsetPx;
    private final int verticalInsetPx;
    private final int fixedIconSlotPx;

    private boolean inputContentVisible = true;
    /** True while a recording is held (unlocked) and the mic circle stays visible beside the capsule. */
    private boolean recordingMicKept = false;
    /** Idle single-row capsule diameter (= mic circle diameter), cached for the recording branch. */
    private int circleDiameterPx = 0;

    // v955: SINGLE = [view-once][text][icons] in one row (as before); MULTI = text on top (full width),
    // controls in a bottom row. Decided inside onMeasure from the message's own Layout (no TextWatcher).
    private boolean multiMode = false;
    private ChatFullEditorDialog fullEditor;

    /**
     * v962: lets the host tell the FIRST measure that a restored draft is very likely multi-line, so onMeasure
     * goes straight to the full-width measure (1 text-layout pass) instead of narrow -> wide (2 passes).
     * Safe if the guess is wrong: the existing hysteresis (fitsSingleRow) flips back to single-row mode.
     */
    public void presetMultiMode(boolean multi) {
        multiMode = multi;
    }

    /** A restored draft waits for the first real measure (then single/multi is decided from its width). */
    private boolean presetPending;

    /**
     * Better than a length guess: the first measure with a real width decides single vs multi row from the
     * draft's actual pixel width (Paint.measureText — no StaticLayout), so the common case is ONE text-layout
     * pass on any screen size / font scale. A wrong guess (spans, emoji) is still corrected by the normal path.
     */
    public void presetMultiModeFor(CharSequence draft) {
        presetPending = draft != null && draft.length() > 0;
        if (!presetPending) multiMode = false;
    }

    private static boolean guessMulti(TextView tv, CharSequence t, int narrow) {
        final int len = t.length();
        if (len > 160) return true;   // can never fit one narrow row; skip scanning / measuring
        for (int i = 0; i < len; i++) if (t.charAt(i) == '\n') return true;
        final float avail = narrow - tv.getPaddingLeft() - tv.getPaddingRight();
        if (avail <= 0) return true;
        return tv.getPaint().measureText(t, 0, len) > avail;
    }

    public ChatInputBarContainer(Context context) {
        this(context, null);
    }

    public ChatInputBarContainer(Context context, AttributeSet attrs) {
        super(context, attrs);
        float density = getResources().getDisplayMetrics().density;
        horizontalInsetPx = Math.round(INPUT_ROW_HORIZONTAL_INSET_DP * density);
        verticalInsetPx = Math.round(INPUT_ROW_VERTICAL_INSET_DP * density);
        fixedIconSlotPx = Math.round(FIXED_ICON_SLOT_DP * density);
        setClipChildren(false);
        setClipToPadding(false);
        // v1030: the capsule is drawn here (not as the view background) so it can stop short of the detached
        // mic/send circle that hangs off its right edge. Same drawable the layout used to set as background.
        setWillNotDraw(false);
        final android.graphics.drawable.Drawable d =
                androidx.core.content.ContextCompat.getDrawable(context, R.drawable.bg_chat_input_capsule);
        capsuleBg = d != null ? d.mutate() : null;
    }

    private final android.graphics.drawable.Drawable capsuleBg;
    private int capsuleRightPx = -1;   // right edge of the capsule; < width while the mic circle hangs outside

    /** Night-mode / theme recolour (ChatNightModeRefresher): capsule fill + hairline stroke. */
    public void recolorCapsule(int fill, int stroke, int strokePx) {
        if (capsuleBg instanceof android.graphics.drawable.GradientDrawable) {
            final android.graphics.drawable.GradientDrawable g = (android.graphics.drawable.GradientDrawable) capsuleBg;
            g.setColor(fill);
            g.setStroke(strokePx, stroke);
            invalidate();
        }
    }

    /** PERF: bounds are set once per layout pass (and only when they changed), never in the draw path. */
    private void syncCapsuleBounds(int width, int height) {
        if (capsuleBg == null) return;
        final int right = capsuleRightPx > 0 ? Math.min(capsuleRightPx, width) : width;
        final android.graphics.Rect b = capsuleBg.getBounds();
        if (b.left == 0 && b.top == 0 && b.right == right && b.bottom == height) return;
        capsuleBg.setBounds(0, 0, right, height);
        invalidate();
    }

    @Override
    protected void onDraw(android.graphics.Canvas canvas) {
        super.onDraw(canvas);
        if (capsuleBg != null && !capsuleBg.getBounds().isEmpty()) capsuleBg.draw(canvas);
    }

    /**
     * Shows/hides only the normal input controls. The container itself stays
     * visible so the lazily inflated recording bar can occupy the same slot.
     */
    public void setInputContentVisible(boolean visible) {
        if (inputContentVisible == visible) return;
        inputContentVisible = visible;
        // Recording: the mic circle stays on screen (capsule keeps its idle width/diameter; only attach/camera hide).
        final View bar = directChild(R.id.chat_icon_bar);
        final boolean keepMic = !visible && bar instanceof ChatIconBarView
                && ((ChatIconBarView) bar).getDetachedExtraPx() > 0;
        recordingMicKept = keepMic;
        for (int i = 0; i < getChildCount(); i++) {
            View child = getChildAt(i);
            if (isRecordingChild(child)) continue;
            if (child == bar && bar instanceof ChatIconBarView) {
                ((ChatIconBarView) bar).setRecordingMode(keepMic);
                child.setVisibility(visible || keepMic ? VISIBLE : GONE);
                continue;
            }
            if (child.getId() == R.id.btn_expand_editor) {   // v955: shown/hidden by onMeasure
                if (!visible) child.setVisibility(GONE);
                continue;
            }
            child.setVisibility(visible ? VISIBLE : GONE);
        }
        requestLayout();
        invalidate();
    }

    /** Locked recording: the mic circle is no longer needed (Send lives in the actions row) -> capsule goes full width. */
    public void releaseRecordingMic() {
        if (!recordingMicKept) return;
        recordingMicKept = false;
        final View bar = directChild(R.id.chat_icon_bar);
        if (bar != null) bar.setVisibility(GONE);
        requestLayout();
        invalidate();
    }

    public boolean isInputContentVisible() {
        return inputContentVisible;
    }

    /** Children that are NOT part of the normal input controls (recording bar + reply row). */
    private boolean isRecordingChild(View child) {
        int id = child.getId();
        return id == R.id.stub_recording_bar || id == R.id.ll_recording_bar
                || id == R.id.stub_reply_bar || id == R.id.ll_reply_bar;
    }

    // v957: the four static input children are looked up once (they never change after inflate) instead of
    // a child scan on every measure/layout pass (~8 scans per keystroke-driven pass).
    private View cViewOnce, cMessage, cIconBar, cExpand;
    /** Total height of the last single-row idle measure (0 while multi-line) — see the recording branch of onMeasure. */
    private int idleRowHeightPx = 0;

    private View directChild(int id) {
        if (id == R.id.et_message) return cMessage != null ? cMessage : (cMessage = scanChild(id));
        if (id == R.id.chat_icon_bar) return cIconBar != null ? cIconBar : (cIconBar = scanChild(id));
        if (id == R.id.btn_view_once) return cViewOnce != null ? cViewOnce : (cViewOnce = scanChild(id));
        if (id == R.id.btn_expand_editor) return cExpand;   // v960: created lazily by ensureExpandButton()
        return scanChild(id);
    }

    private View scanChild(int id) {
        for (int i = 0; i < getChildCount(); i++) {
            View child = getChildAt(i);
            if (child.getId() == id) return child;
        }
        return null;
    }

    // v958: the lazily inflated rows are captured when ViewStub.inflate() adds them (onViewAdded), so the
    // per-pass lookup is a field read instead of a child scan.
    private View cRecording, cReply;

    @Override
    public void onViewAdded(View child) {
        super.onViewAdded(child);
        final int id = child.getId();
        if (id == R.id.ll_recording_bar) cRecording = child;
        else if (id == R.id.ll_reply_bar) cReply = child;
    }

    @Override
    public void onViewRemoved(View child) {
        super.onViewRemoved(child);
        if (child == cRecording) cRecording = null;
        else if (child == cReply) cReply = null;
    }

    private View recordingChild() { return cRecording; }

    /** The inflated reply row, or null while its ViewStub has not been inflated. */
    private View replyChild() { return cReply; }

    /** Height the reply row takes (incl. its margins); 0 when hidden / not inflated. */
    /** Width of the capsule itself: container width minus the mic circle (+ gap) hanging outside it. */
    private int capsuleWidth(int width) {
        final View bar = directChild(R.id.chat_icon_bar);
        if (bar instanceof ChatIconBarView && bar.getVisibility() != GONE) {
            return Math.max(0, width - ((ChatIconBarView) bar).getDetachedExtraPx());
        }
        return width;
    }

    private int measureReply(int width) {
        View reply = replyChild();
        if (reply == null || reply.getVisibility() == GONE) return 0;
        MarginLayoutParams lp = (MarginLayoutParams) reply.getLayoutParams();
        // The reply card lives INSIDE the capsule, whose right edge stops short of the detached mic circle —
        // measure against the capsule width, not the full container width (else it pokes out past the capsule).
        int w = Math.max(0, capsuleWidth(width) - lp.leftMargin - lp.rightMargin);
        reply.measure(
                MeasureSpec.makeMeasureSpec(w, MeasureSpec.EXACTLY),
                MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED));
        return lp.topMargin + reply.getMeasuredHeight() + lp.bottomMargin;
    }

    /** Lays the reply row at the top of the capsule; returns its total height (0 if hidden). */
    private int layoutReply(int width) {
        View reply = replyChild();
        if (reply == null || reply.getVisibility() == GONE) return 0;
        MarginLayoutParams lp = (MarginLayoutParams) reply.getLayoutParams();
        int left = lp.leftMargin;
        int top = lp.topMargin;
        reply.layout(left, top, left + reply.getMeasuredWidth(), top + reply.getMeasuredHeight());
        return lp.topMargin + reply.getMeasuredHeight() + lp.bottomMargin;
    }

    /**
     * v960: the expand button exists only once a message first passes MAX_CAPSULE_LINES lines — it used to be
     * inflated (vector icon + ripple background) on EVERY chat open while permanently GONE for most chats.
     */
    private View ensureExpandButton() {
        if (cExpand != null) return cExpand;
        final android.content.Context ctx = getContext();
        final float d = ctx.getResources().getDisplayMetrics().density;
        android.widget.ImageButton b = new android.widget.ImageButton(ctx);
        b.setId(R.id.btn_expand_editor);
        b.setImageResource(R.drawable.ic_input_expand);
        android.util.TypedValue tv = new android.util.TypedValue();
        if (ctx.getTheme().resolveAttribute(android.R.attr.selectableItemBackgroundBorderless, tv, true)) {
            b.setBackgroundResource(tv.resourceId);
        } else {
            b.setBackground(null);
        }
        int pad = Math.round(7 * d);
        b.setPadding(pad, pad, pad, pad);
        b.setContentDescription("Expand editor");
        b.setVisibility(GONE);
        b.setOnClickListener(v -> openFullEditor());
        addView(b, new MarginLayoutParams(fixedIconSlotPx, fixedIconSlotPx));
        cExpand = b;
        return b;
    }

    @Override
    protected void onDetachedFromWindow() {
        if (fullEditor != null) fullEditor.dismissQuietly();
        super.onDetachedFromWindow();
    }

    private void openFullEditor() {
        View m = directChild(R.id.et_message);
        View bar = directChild(R.id.chat_icon_bar);
        if (!(m instanceof EditText) || !(bar instanceof ChatIconBarView)) return;
        final ChatIconBarView iconBar = (ChatIconBarView) bar;
        if (fullEditor == null) fullEditor = new ChatFullEditorDialog(getContext());
        fullEditor.show((EditText) m, iconBar.getAccentColor(), iconBar::triggerSend);
    }

    private static void measureMessage(View message, int width) {
        message.measure(
                MeasureSpec.makeMeasureSpec(width, MeasureSpec.EXACTLY),
                MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED));
    }

    /** Text no longer fits the single-row width (wrapped, or contains a line break). */
    private static boolean exceedsOneLine(TextView tv) {
        android.text.Layout l = tv.getLayout();
        return tv.length() > 0 && l != null && l.getLineCount() > 1;
    }

    /** MULTI -> SINGLE only when empty or one line that fits the narrow row with margin (hysteresis,
     *  so a line sitting right on the boundary can't flip modes back and forth while typing). */
    private static boolean fitsSingleRow(TextView tv, int narrowWidth) {
        if (tv.length() == 0) return true;
        android.text.Layout l = tv.getLayout();
        if (l == null || l.getLineCount() != 1) return false;
        float avail = narrowWidth - tv.getPaddingLeft() - tv.getPaddingRight();
        return l.getLineWidth(0) <= avail * 0.9f;
    }

    @Override
    protected void onMeasure(int widthMeasureSpec, int heightMeasureSpec) {
        int width = MeasureSpec.getSize(widthMeasureSpec);
        if (MeasureSpec.getMode(widthMeasureSpec) == MeasureSpec.UNSPECIFIED) {
            width = 0;
        }

        final int replyHeight = measureReply(width);

        View recording = recordingChild();
        if (recording != null && recording.getVisibility() != GONE) {
            // Same capsule as idle: while the mic is held its circle keeps hanging outside, so the capsule keeps
            // the exact idle width + diameter (no resize/jump when recording starts). Once locked the circle goes.
            final View bar = directChild(R.id.chat_icon_bar);
            final boolean keepMic = recordingMicKept && bar instanceof ChatIconBarView
                    && bar.getVisibility() != GONE;
            int detachedExtra = 0;
            if (keepMic) {
                final int circle = circleDiameterPx > 0 ? circleDiameterPx : idleRowHeightPx;
                if (circle > 0) ((ChatIconBarView) bar).setMicDiameterPx(circle);
                detachedExtra = ((ChatIconBarView) bar).getDetachedExtraPx();
                bar.measure(
                        MeasureSpec.makeMeasureSpec(Math.max(0, width - horizontalInsetPx * 2), MeasureSpec.AT_MOST),
                        MeasureSpec.makeMeasureSpec(circle > 0 ? circle : fixedIconSlotPx, MeasureSpec.EXACTLY));
            }
            capsuleRightPx = width - detachedExtra;
            int childWidth = Math.max(0, capsuleRightPx);
            // Held (mic circle visible): the row is EXACTLY the idle capsule diameter, no extra padding, so the
            // capsule is pixel-identical to the input bar. Locked: natural height (actions row needs the room).
            final int fixedRow = keepMic && circleDiameterPx > 0 ? circleDiameterPx : 0;
            final int padV = fixedRow > 0 ? 0 : Math.round(6 * getResources().getDisplayMetrics().density);
            if (recording.getPaddingTop() != padV || recording.getPaddingBottom() != padV) {
                recording.setPadding(recording.getPaddingLeft(), padV, recording.getPaddingRight(), padV);
            }
            if (fixedRow > 0) {
                recording.measure(
                        MeasureSpec.makeMeasureSpec(childWidth, MeasureSpec.EXACTLY),
                        MeasureSpec.makeMeasureSpec(fixedRow, MeasureSpec.EXACTLY));
            } else {
                recording.measure(
                        MeasureSpec.makeMeasureSpec(childWidth, MeasureSpec.EXACTLY),
                        MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED));
                final int minRow = idleRowHeightPx;   // v1033b: never shorter than the idle row (no list relayout)
                if (minRow > 0 && recording.getMeasuredHeight() < minRow) {
                    recording.measure(
                            MeasureSpec.makeMeasureSpec(childWidth, MeasureSpec.EXACTLY),
                            MeasureSpec.makeMeasureSpec(minRow, MeasureSpec.EXACTLY));
                }
            }
            int desiredWidth = width;
            int desiredHeight = replyHeight + recording.getMeasuredHeight();
            setMeasuredDimension(
                    resolveSize(desiredWidth, widthMeasureSpec),
                    resolveSize(desiredHeight, heightMeasureSpec));
            return;
        }

        View viewOnce = directChild(R.id.btn_view_once);
        View message = directChild(R.id.et_message);
        View iconBar = directChild(R.id.chat_icon_bar);

        int contentWidth = Math.max(0, width - horizontalInsetPx * 2);
        int onceWidth = fixedIconSlotPx;
        int iconWidth = 0;
        int detachedExtra = 0;       // part of the icon bar (the mic circle + gap) that sits OUTSIDE the capsule
        boolean detached = false;

        if (viewOnce != null && viewOnce.getVisibility() != GONE) {
            viewOnce.measure(
                    MeasureSpec.makeMeasureSpec(fixedIconSlotPx, MeasureSpec.EXACTLY),
                    MeasureSpec.makeMeasureSpec(fixedIconSlotPx, MeasureSpec.EXACTLY));
        }

        // Capsule single-row height = the circle's diameter. Derived from the text line height (no layout pass needed).
        int rowContent = fixedIconSlotPx;
        if (message != null && message.getVisibility() != GONE && message instanceof TextView) {
            final TextView mt = (TextView) message;
            rowContent = Math.max(rowContent, mt.getLineHeight() + mt.getPaddingTop() + mt.getPaddingBottom());
        }
        final int circleDiameter = verticalInsetPx * 2 + rowContent;
        circleDiameterPx = circleDiameter;

        if (iconBar != null && iconBar.getVisibility() != GONE) {
            if (iconBar instanceof ChatIconBarView) ((ChatIconBarView) iconBar).setMicDiameterPx(circleDiameter);
            detachedExtra = iconBar instanceof ChatIconBarView ? ((ChatIconBarView) iconBar).getDetachedExtraPx() : 0;
            detached = detachedExtra > 0;
            iconBar.measure(
                    MeasureSpec.makeMeasureSpec(contentWidth, MeasureSpec.AT_MOST),
                    MeasureSpec.makeMeasureSpec(detached ? circleDiameter : fixedIconSlotPx, MeasureSpec.EXACTLY));
            iconWidth = iconBar.getMeasuredWidth() - detachedExtra;     // capsule-side part only
            contentWidth = Math.max(0, width - detachedExtra - horizontalInsetPx * 2);
        }
        capsuleRightPx = width - detachedExtra;

        final int narrow = Math.max(0,
                contentWidth - onceWidth - iconWidth - horizontalInsetPx * 2);
        final int wide = Math.max(0, contentWidth - horizontalInsetPx * 2);

        boolean multi = false;
        boolean showExpand = false;
        final boolean hasMessage = message != null && message.getVisibility() != GONE;
        if (hasMessage) {
            final TextView tv = (TextView) message;
            if (presetPending && narrow > 0) {
                multiMode = guessMulti(tv, tv.getText(), narrow);   // current text, never a stale copy
                presetPending = false;
            }
            multi = multiMode;
            if (!multi) {
                measureMessage(message, narrow);
                if (exceedsOneLine(tv)) multi = true;
            }
            if (multi) {
                measureMessage(message, wide);
                if (fitsSingleRow(tv, narrow)) {
                    multi = false;
                    measureMessage(message, narrow);
                }
            }
            showExpand = multi && tv.getLineCount() > MAX_CAPSULE_LINES;
        }
        multiMode = multi;

        final boolean wantExpand = showExpand && inputContentVisible;
        View expand = wantExpand ? ensureExpandButton() : cExpand;   // never created until first needed
        if (expand != null) {
            int want = wantExpand ? VISIBLE : GONE;
            if (expand.getVisibility() != want) expand.setVisibility(want);
            if (want == VISIBLE) {
                expand.measure(
                        MeasureSpec.makeMeasureSpec(fixedIconSlotPx, MeasureSpec.EXACTLY),
                        MeasureSpec.makeMeasureSpec(fixedIconSlotPx, MeasureSpec.EXACTLY));
            }
        }

        int contentHeight = fixedIconSlotPx;
        if (multi) {
            // text block + one bottom row of controls
            contentHeight = message.getMeasuredHeight() + fixedIconSlotPx;
        } else {
            if (hasMessage) {
                contentHeight = Math.max(contentHeight, message.getMeasuredHeight());
            }
            if (viewOnce != null && viewOnce.getVisibility() != GONE) {
                contentHeight = Math.max(contentHeight, viewOnce.getMeasuredHeight());
            }
            if (iconBar != null && iconBar.getVisibility() != GONE && !detached) {
                contentHeight = Math.max(contentHeight, iconBar.getMeasuredHeight());
            }
        }

        int desiredWidth = Math.max(0, width);
        int desiredHeight = replyHeight + verticalInsetPx * 2 + contentHeight;
        idleRowHeightPx = multi ? 0 : desiredHeight - replyHeight;   // v1033b: reference height for the recording bar
        setMeasuredDimension(
                resolveSize(desiredWidth, widthMeasureSpec),
                resolveSize(desiredHeight, heightMeasureSpec));
    }

    @Override
    protected void onLayout(boolean changed, int left, int top, int right, int bottom) {
        int width = right - left;
        int height = bottom - top;

        final int replyHeight = layoutReply(width);

        View recording = recordingChild();
        if (recording != null && recording.getVisibility() != GONE) {
            final View bar = directChild(R.id.chat_icon_bar);
            final boolean keepMic = recordingMicKept && bar instanceof ChatIconBarView
                    && bar.getVisibility() != GONE;
            final int detachedExtra = keepMic ? ((ChatIconBarView) bar).getDetachedExtraPx() : 0;
            capsuleRightPx = width - detachedExtra;
            syncCapsuleBounds(width, height);
            recording.layout(0, replyHeight, capsuleRightPx, height);
            if (keepMic) {
                final int cw = bar.getMeasuredWidth();
                final int ch = bar.getMeasuredHeight();
                bar.layout(width - cw, height - ch, width, height);   // same slot as idle: flush right, bottom-aligned
            }
            return;
        }

        View viewOnce = directChild(R.id.btn_view_once);
        View message = directChild(R.id.et_message);
        View iconBar = directChild(R.id.chat_icon_bar);

        final boolean detached = iconBar != null && iconBar.getVisibility() != GONE
                && iconBar instanceof ChatIconBarView && ((ChatIconBarView) iconBar).getDetachedExtraPx() > 0;
        final int detachedExtra = detached ? ((ChatIconBarView) iconBar).getDetachedExtraPx() : 0;
        capsuleRightPx = width - detachedExtra;
        syncCapsuleBounds(width, height);

        int contentLeft = horizontalInsetPx;
        int contentRight = Math.max(contentLeft, capsuleRightPx - horizontalInsetPx);
        // Input row sits below the reply row (if any), centred in the remaining space.
        int centerY = replyHeight + (height - replyHeight) / 2;

        if (multiMode && message != null && message.getVisibility() != GONE) {
            // v955 MULTI: text on top (full width), controls in a bottom row.
            int msgTop = replyHeight + verticalInsetPx;
            int msgH = message.getMeasuredHeight();
            message.layout(contentLeft + horizontalInsetPx, msgTop,
                    contentRight - horizontalInsetPx, msgTop + msgH);
            int rowCenter = msgTop + msgH + fixedIconSlotPx / 2;
            if (viewOnce != null && viewOnce.getVisibility() != GONE) {
                int cw = viewOnce.getMeasuredWidth();
                int ch = viewOnce.getMeasuredHeight();
                int ct = rowCenter - ch / 2;
                viewOnce.layout(contentLeft, ct, contentLeft + cw, ct + ch);
            }
            int rightEdge = contentRight;
            if (iconBar != null && iconBar.getVisibility() != GONE) {
                int cw = iconBar.getMeasuredWidth();
                int ch = iconBar.getMeasuredHeight();
                if (detached) {
                    // circle stays bottom-right, flush with the capsule's bottom edge
                    iconBar.layout(width - cw, height - ch, width, height);
                    rightEdge = iconBar.getLeft() + 0;
                } else {
                    int ct = rowCenter - ch / 2;
                    iconBar.layout(rightEdge - cw, ct, rightEdge, ct + ch);
                    rightEdge -= cw;
                }
            }
            View expand = directChild(R.id.btn_expand_editor);
            if (expand != null && expand.getVisibility() != GONE) {
                int cw = expand.getMeasuredWidth();
                int ch = expand.getMeasuredHeight();
                int ct = rowCenter - ch / 2;
                expand.layout(rightEdge - cw, ct, rightEdge, ct + ch);
            }
            return;
        }

        if (viewOnce != null && viewOnce.getVisibility() != GONE) {
            int childWidth = viewOnce.getMeasuredWidth();
            int childHeight = viewOnce.getMeasuredHeight();
            int childTop = centerY - childHeight / 2;
            viewOnce.layout(contentLeft, childTop,
                    contentLeft + childWidth, childTop + childHeight);
            contentLeft += childWidth;
        }

        if (iconBar != null && iconBar.getVisibility() != GONE) {
            int childWidth = iconBar.getMeasuredWidth();
            int childHeight = iconBar.getMeasuredHeight();
            int childLeft;
            int childTop;
            if (detached) {
                childLeft = width - childWidth;                 // flush right: circle hangs off the capsule
                childTop = height - childHeight;                // bottom-aligned (grows upward with reply/multi-line)
            } else {
                childLeft = contentRight - childWidth;
                childTop = centerY - childHeight / 2;
            }
            iconBar.layout(childLeft, childTop,
                    childLeft + childWidth, childTop + childHeight);
            contentRight = Math.max(contentLeft, childLeft);
        }

        if (message != null && message.getVisibility() != GONE) {
            int childLeft = Math.min(contentRight, contentLeft + horizontalInsetPx);
            int childRight = Math.max(childLeft, contentRight - horizontalInsetPx);
            int childHeight = message.getMeasuredHeight();
            int childTop = centerY - childHeight / 2;
            message.layout(childLeft, childTop, childRight, childTop + childHeight);
        }
    }

    @Override
    protected ViewGroup.LayoutParams generateDefaultLayoutParams() {
        return new MarginLayoutParams(
                LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT);
    }

    @Override
    public ViewGroup.LayoutParams generateLayoutParams(AttributeSet attrs) {
        return new MarginLayoutParams(getContext(), attrs);
    }

    @Override
    protected ViewGroup.LayoutParams generateLayoutParams(ViewGroup.LayoutParams params) {
        return new MarginLayoutParams(params);
    }

    @Override
    protected boolean checkLayoutParams(ViewGroup.LayoutParams params) {
        return params instanceof MarginLayoutParams;
    }
}