package com.callx.app.chat.ui;

import android.graphics.Rect;
import android.view.View;
import android.view.ViewGroup;

import androidx.annotation.Nullable;

/**
 * v1477 - applies the chat DISPLAY MODE to the header and to what sits under it (ChatActivity + GroupChatActivity).
 *
 *  Normal mode  (staticMode = true) : solid 56dp bar glued to the top. The message list starts exactly at the bar's
 *                                     bottom edge (top padding = bar height) and is clipped there with clipBounds, so the
 *                                     part of the list that would only be drawn to be covered by the opaque bar is never
 *                                     drawn (no overdraw; clipBounds = pure canvas clip, no layout, no allocation per frame).
 *  Full screen  (staticMode = false): floating capsule header, list padding / margins exactly as in activity_chat.xml.
 *
 * Idempotent and cheap: a call that does not change the mode returns at once (it runs on create / every resume).
 */
public final class ChatHeaderMode {

    private ChatHeaderMode() {}

    /** activity_chat.xml values for the floating capsule header. */
    private static final float FLOAT_LIST_TOP_DP = 78f;
    private static final float FLOAT_STICKY_TOP_DP = 76f;
    private static final float STATIC_STICKY_GAP_DP = 8f;   // date chip sits 8dp under the static bar

    public static void apply(@Nullable ChatHeaderBar bar, @Nullable View list, @Nullable View inputStack,
                             @Nullable View stickyDate, boolean staticMode) {
        if (bar == null || bar.isStaticBar() == staticMode) return;
        bar.setStaticBar(staticMode);
        // Normal mode: equal 8dp above and below the input bar. Full screen keeps 6dp / 12dp.
        final View capsule = inputStack == null ? null
                : inputStack.findViewById(com.callx.app.chat.R.id.cv_input_capsule);
        if (capsule != null) {
            final float density = capsule.getResources().getDisplayMetrics().density;
            final ViewGroup.MarginLayoutParams cm = (ViewGroup.MarginLayoutParams) capsule.getLayoutParams();
            cm.topMargin = Math.round((staticMode ? 8f : 6f) * density);
            cm.bottomMargin = Math.round((staticMode ? 8f : 12f) * density);
            capsule.setLayoutParams(cm);
        }
        final float d = bar.getResources().getDisplayMetrics().density;
        final int barH = bar.staticHeightPx();

        if (list != null) {
            list.setPadding(list.getPaddingLeft(),
                    staticMode ? barH : Math.round(FLOAT_LIST_TOP_DP * d),
                    list.getPaddingRight(), list.getPaddingBottom());
            final ClipList old = bar.listClip;
            if (old != null) {
                list.removeOnLayoutChangeListener(old);
                if (old.stack != null) old.stack.removeOnLayoutChangeListener(old);
                bar.listClip = null;
            }
            if (staticMode) {
                final ClipList c = new ClipList(barH, list, inputStack);
                bar.listClip = c;
                list.addOnLayoutChangeListener(c);
                if (inputStack != null) inputStack.addOnLayoutChangeListener(c);
                c.update();
            } else {
                list.setClipBounds(null);
            }
        }

        if (stickyDate != null) {
            final ViewGroup.LayoutParams lp = stickyDate.getLayoutParams();
            if (lp instanceof ViewGroup.MarginLayoutParams) {
                final int top = staticMode ? barH + Math.round(STATIC_STICKY_GAP_DP * d) : Math.round(FLOAT_STICKY_TOP_DP * d);
                final ViewGroup.MarginLayoutParams m = (ViewGroup.MarginLayoutParams) lp;
                if (m.topMargin != top) {
                    m.topMargin = top;
                    // before the first layout the pending first pass already reads the new margin: skip requestLayout
                    if (stickyDate.isLaidOut()) stickyDate.setLayoutParams(m);
                }
            }
        }
    }

    /**
     * Normal mode: list is drawn only between the static header and the input stack, so rows never show behind
     * the input bar while the wallpaper (a separate full-screen view) still does. Draw-only clip, no relayout.
     * List and stack are both bottom-anchored in the same parent, so bottom = listHeight - stackHeight; during a
     * keyboard shift both translate together and the clip stays correct.
     */
    static final class ClipList implements View.OnLayoutChangeListener {
        private final int top;
        private final View list;
        final View stack;
        private final Rect rect = new Rect();   // v1479: View.setClipBounds copies it -> one Rect for the life of the header

        ClipList(int top, View list, @Nullable View stack) {
            this.top = top;
            this.list = list;
            this.stack = stack;
        }

        void update() {
            final int w = list.getWidth(), h = list.getHeight();
            if (w <= 0 || h <= 0) return;
            final int bottom = Math.max(top, h - (stack != null ? stack.getHeight() : 0));
            if (rect.right == w && rect.top == top && rect.bottom == bottom) return;
            rect.set(0, top, w, bottom);
            list.setClipBounds(rect);
        }

        @Override
        public void onLayoutChange(View v, int l, int t, int r, int b, int ol, int ot, int or, int ob) {
            update();
        }
    }
}
