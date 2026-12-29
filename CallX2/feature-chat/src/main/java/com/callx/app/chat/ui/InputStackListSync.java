package com.callx.app.chat.ui;

import android.view.View;

import androidx.annotation.NonNull;
import androidx.dynamicanimation.animation.DynamicAnimation;
import androidx.dynamicanimation.animation.SpringAnimation;
import androidx.dynamicanimation.animation.SpringForce;
import androidx.recyclerview.widget.LinearLayoutManager;
import androidx.recyclerview.widget.RecyclerView;

import com.callx.app.chat.R;

/**
 * v1485: keeps the message list in step with the input stack (reply bar / extra lines / pending media).
 *
 * <p>Problem: when the stack grows, the list's bottom padding was set to its final value in ONE frame
 * (list jumps up Δ) while the capsule is revealed gradually by {@link CapsuleRevealAnimator}'s spring
 * (grows over ~250ms) - so the list and the capsule moved out of step ("chat screen upar niche").</p>
 *
 * <p>Fix (FLIP): the padding is still set once (a single RecyclerView layout), but the list is
 * immediately translated back down by Δ so nothing visibly moves, then a spring with the SAME
 * stiffness / damping as the capsule reveal slides it to 0. Capsule and list now rise together.
 * Shrink stays instant on both sides (capsule shrink is instant), so it is already in step.</p>
 */
public final class InputStackListSync {

    private InputStackListSync() { }

    public interface AtBottom { boolean get(); }

    /** Slide the list up by {@code deltaPx} (padding already grew by that much) in step with the capsule reveal. */
    public static void rise(@NonNull RecyclerView rv, int deltaPx) {
        if (deltaPx == 0 || !rv.isLaidOut()) return;   // v1525: negative = stack shrank, list slides down
        // The IME shift also drives rv.translationY (absolute value): never fight it - keyboard open/animating = old instant path.
        SpringAnimation sp = (SpringAnimation) rv.getTag(R.id.rv_rise_spring);
        final boolean running = sp != null && sp.isRunning();
        if (!running && rv.getTranslationY() != 0f) return;
        if (sp == null) {
            sp = new SpringAnimation(rv, DynamicAnimation.TRANSLATION_Y, 0f);
            sp.setSpring(new SpringForce(0f)
                    .setStiffness(SpringForce.STIFFNESS_MEDIUM)            // == CapsuleRevealAnimator
                    .setDampingRatio(SpringForce.DAMPING_RATIO_NO_BOUNCY));
            sp.setMinimumVisibleChange(DynamicAnimation.MIN_VISIBLE_CHANGE_PIXELS);
            sp.addEndListener((a, canceled, v, vel) -> { if (!canceled) rv.setTranslationY(0f); });
            rv.setTag(R.id.rv_rise_spring, sp);
        }
        final float start = (running ? rv.getTranslationY() : 0f) + deltaPx;
        if (running) sp.cancel();
        rv.setTranslationY(start);          // visually exactly where the rows were before the padding grew
        sp.setStartValue(start);
        sp.start();
    }

    /** v1525: reading older messages - rows stay exactly where they are when the bottom padding changes. */
    public static void keepRows(@NonNull final RecyclerView rv) {
        if (rv.getScrollState() != RecyclerView.SCROLL_STATE_IDLE || rv.getChildCount() == 0) return;
        final View anchor = rv.getChildAt(0);
        final int position = rv.getChildAdapterPosition(anchor);
        final int top = anchor.getTop();
        if (position == RecyclerView.NO_POSITION) return;
        rv.addOnLayoutChangeListener(new View.OnLayoutChangeListener() {
            @Override public void onLayoutChange(View v, int l, int t, int r, int b, int ol, int ot, int or, int ob) {
                rv.removeOnLayoutChangeListener(this);
                final RecyclerView.ViewHolder h = rv.findViewHolderForAdapterPosition(position);
                if (h != null) {
                    final int moved = h.itemView.getTop() - top;
                    if (moved != 0) rv.scrollBy(0, moved);
                }
            }
        });
    }

    /** Equal capsule margins (normal mode): the list ends exactly at the stack, so the gap equals the margin. */
    public static int wantPadding(@NonNull View stack, int base, int stackH, int gap) {
        final View capsule = stack.findViewById(R.id.cv_input_capsule);
        if (capsule != null && capsule.getLayoutParams() instanceof android.view.ViewGroup.MarginLayoutParams) {
            final android.view.ViewGroup.MarginLayoutParams m =
                    (android.view.ViewGroup.MarginLayoutParams) capsule.getLayoutParams();
            if (m.topMargin == m.bottomMargin) return stackH;
        }
        return Math.max(base, stackH + gap);
    }

    /** Newest row must end ABOVE the input stack (same rule as ChatActivity.snapTailClearOfInputStack). */
    public static void snapTail(@NonNull RecyclerView rv) {
        if (rv.getScrollState() != RecyclerView.SCROLL_STATE_IDLE || rv.getAdapter() == null) return;
        final RecyclerView.LayoutManager raw = rv.getLayoutManager();
        final int n = rv.getAdapter().getItemCount();
        if (!(raw instanceof LinearLayoutManager) || n <= 0) return;
        final LinearLayoutManager lm = (LinearLayoutManager) raw;
        final View last = lm.findViewByPosition(n - 1);
        if (last == null) return;
        final int over = lm.getDecoratedBottom(last) - (rv.getHeight() - rv.getPaddingBottom());
        if (over > 0) rv.scrollBy(0, over);
    }

    /**
     * Group chat (shares activity_chat.xml but never followed the stack height: the list kept the fixed XML
     * bottom padding, so a reply bar / multi-line input slid OVER the newest bubbles). Same rule as 1:1:
     * bottom padding = max(xml padding, stack height + 6dp), applied only when the stack HEIGHT changes.
     */
    public static void attach(@NonNull final View stack, @NonNull final RecyclerView rv, @NonNull final AtBottom atBottom) {
        final int base = rv.getPaddingBottom();
        final int gap = Math.round(6f * rv.getResources().getDisplayMetrics().density);
        stack.addOnLayoutChangeListener((v, l, t, r, b, ol, ot, or, ob) -> {
            final int h = b - t;
            final int oldH = ob - ot;
            if (h == oldH || h <= 0) return;
            final int want = wantPadding(stack, base, h, gap);
            final int old = rv.getPaddingBottom();
            if (want == old) return;
            final boolean bottom = atBottom.get();
            if (!bottom && oldH > 0) keepRows(rv);
            rv.setPadding(rv.getPaddingLeft(), rv.getPaddingTop(), rv.getPaddingRight(), want);
            if (!bottom) return;
            if (oldH > 0) rise(rv, want - old);
            rv.post(() -> snapTail(rv));
        });
    }
}
