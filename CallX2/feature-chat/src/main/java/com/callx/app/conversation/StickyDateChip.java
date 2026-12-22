package com.callx.app.conversation;

import android.os.SystemClock;
import android.view.View;
import android.widget.TextView;
import androidx.recyclerview.widget.RecyclerView;
import com.callx.app.models.Message;

/** v1524: floating date chip shared by 1:1 and group chat. */
public final class StickyDateChip {
    private static final long HIDE_DELAY_MS = 1200L;
    private static final long HIDE_RESET_THROTTLE_MS = 400L;

    private final RecyclerView list;
    private final TextView chip;
    private final MessagePagingAdapter adapter;
    private final Runnable hideRunnable = this::hide;

    private int lastPosition = RecyclerView.NO_POSITION;
    private long lastDay = Long.MIN_VALUE;
    private String lastLabel;
    private long lastHideResetAt;
    private boolean shown;
    private long todayKey;
    private final int chipReachPx;   // chip sits at the list's top padding; this is roughly its lower edge

    public StickyDateChip(RecyclerView list, TextView chip, MessagePagingAdapter adapter) {
        this.list = list;
        this.chip = chip;
        this.adapter = adapter;
        chipReachPx = Math.round(24f * list.getResources().getDisplayMetrics().density);
        todayKey = PagingDateLabels.todayKey();
        adapter.addOnPagesUpdatedListener(() -> {   // positions may have shifted
            lastPosition = RecyclerView.NO_POSITION;
            lastDay = Long.MIN_VALUE;
            return kotlin.Unit.INSTANCE;
        });
    }

    public void onScrolled(int dy) {
        if (dy == 0) return;
        updateLabel();
        show();
        final long now = SystemClock.uptimeMillis();
        if (now - lastHideResetAt < HIDE_RESET_THROTTLE_MS) return;
        lastHideResetAt = now;
        scheduleHide();
    }

    public void onScrollStateChanged(int newState) {
        if (newState == RecyclerView.SCROLL_STATE_IDLE) scheduleHide();
    }

    /** Forget cached position / label and recompute (day rollover, locale change). */
    public void reset() {
        lastPosition = RecyclerView.NO_POSITION;
        lastDay = Long.MIN_VALUE;
        lastLabel = null;
        updateLabel();
    }

    public void refreshIfDayChanged() {
        PagingDateLabels.refreshNow();
        final long today = PagingDateLabels.todayKey();
        if (today == todayKey) return;
        todayKey = today;
        adapter.refreshVisibleDateRows(list);
        reset();
    }

    private void scheduleHide() {
        list.removeCallbacks(hideRunnable);
        list.postDelayed(hideRunnable, HIDE_DELAY_MS);
    }

    private void updateLabel() {
        final int first = positionUnderChip();
        if (first == RecyclerView.NO_POSITION || first == lastPosition || first >= adapter.getItemCount()) return;
        PagingDateLabels.refresh();
        lastPosition = first;
        final Message m = adapter.peek(first);
        if (m == null) return;
        final String label;
        if ("date_separator".equals(m.type)) {
            label = PagingDateLabels.displayLabel(m);
            lastDay = Long.MIN_VALUE;
        } else if (m.timestamp != null) {
            final long day = PagingDateLabels.dayKey(m.timestamp);
            label = day == lastDay && lastLabel != null ? lastLabel : PagingDateLabels.displayLabel(m.timestamp);
            lastDay = day;
        } else {
            return;
        }
        if (label == null || label.isEmpty()) return;
        lastLabel = label;
        if (!label.contentEquals(chip.getText())) chip.setText(label);
    }

    /**
     * v1526 FIX: the list scrolls behind the header (top padding, clipToPadding=false), so the first visible item is
     * often hidden. Take the topmost row that reaches below the chip instead. Only the few attached rows are checked.
     */
    private int positionUnderChip() {
        final int line = list.getPaddingTop() + chipReachPx;
        View best = null;
        for (int i = 0, n = list.getChildCount(); i < n; i++) {
            final View row = list.getChildAt(i);
            if (row.getBottom() > line && (best == null || row.getTop() < best.getTop())) best = row;
        }
        return best == null ? RecyclerView.NO_POSITION : list.getChildAdapterPosition(best);
    }

    private void show() {
        // v1524 FIX: a fade-in already running is left alone (it used to restart on every scroll event)
        if (shown && chip.getVisibility() == View.VISIBLE) return;
        shown = true;
        chip.animate().cancel();
        chip.setVisibility(View.VISIBLE);
        chip.animate().alpha(1f).setDuration(150L).withLayer().start();
    }

    private void hide() {
        shown = false;
        if (chip.getVisibility() != View.VISIBLE) return;
        chip.animate().cancel();
        chip.animate().alpha(0f).setDuration(250L).withLayer()
                .withEndAction(() -> chip.setVisibility(View.GONE))
                .start();
    }
}
