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

    public static void apply(@Nullable ChatHeaderBar bar, @Nullable View list, @Nullable View stickyDate, boolean staticMode) {
        if (bar == null || bar.isStaticBar() == staticMode) return;
        bar.setStaticBar(staticMode);
        final float d = bar.getResources().getDisplayMetrics().density;
        final int barH = bar.staticHeightPx();

        if (list != null) {
            list.setPadding(list.getPaddingLeft(),
                    staticMode ? barH : Math.round(FLOAT_LIST_TOP_DP * d),
                    list.getPaddingRight(), list.getPaddingBottom());
            if (staticMode) {
                if (bar.listClip != null) list.removeOnLayoutChangeListener(bar.listClip);
                final ClipTop c = new ClipTop(barH);
                bar.listClip = c;
                list.addOnLayoutChangeListener(c);
                c.update(list);
            } else {
                final ClipTop c = bar.listClip;
                bar.listClip = null;
                if (c != null) list.removeOnLayoutChangeListener(c);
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

    /** Keeps the list's clip rect = (0, barHeight, width, height); zero allocation (one reusable Rect). */
    static final class ClipTop implements View.OnLayoutChangeListener {
        private final int top;
        private int lastW = -1, lastH = -1;
        private final Rect rect = new Rect();   // v1479: View.setClipBounds copies it -> one Rect for the life of the header

        ClipTop(int top) { this.top = top; }

        void update(View v) {
            final int w = v.getWidth(), h = v.getHeight();
            if (w <= 0 || h <= 0 || (w == lastW && h == lastH)) return;
            lastW = w; lastH = h;
            rect.set(0, top, w, h);
            v.setClipBounds(rect);
        }

        @Override
        public void onLayoutChange(View v, int l, int t, int r, int b, int ol, int ot, int or, int ob) {
            update(v);
        }
    }
}
