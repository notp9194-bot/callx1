package com.callx.app.feed;

import androidx.annotation.NonNull;
import androidx.recyclerview.widget.DiffUtil;
import androidx.recyclerview.widget.ListUpdateCallback;
import androidx.recyclerview.widget.RecyclerView;
import java.util.List;
import java.util.Objects;

/**
 * DiffUtil over {id, content signature} snapshots. Signatures are captured at
 * submit time, so models mutated in place are still detected.
 */
public final class SignatureDiff {
    private SignatureDiff() {}

    public static String[] key(Object id, Object... content) {
        return new String[] { String.valueOf(id), java.util.Arrays.toString(content) };
    }

    /** @param offset number of fixed header rows before the diffed items. */
    public static void dispatch(RecyclerView.Adapter<?> adapter, RecyclerView rv,
                                List<String[]> oldKeys, List<String[]> newKeys, int offset) {
        DiffUtil.DiffResult result = DiffUtil.calculateDiff(new DiffUtil.Callback() {
            @Override public int getOldListSize() { return oldKeys.size(); }
            @Override public int getNewListSize() { return newKeys.size(); }
            @Override public boolean areItemsTheSame(int o, int n) {
                return Objects.equals(oldKeys.get(o)[0], newKeys.get(n)[0]);
            }
            @Override public boolean areContentsTheSame(int o, int n) {
                return Objects.equals(oldKeys.get(o)[1], newKeys.get(n)[1]);
            }
            // Non-null payload: rebind the same holder, no cross-fade flicker.
            @Override public Object getChangePayload(int o, int n) { return Boolean.TRUE; }
        });
        RecyclerView.LayoutManager lm = rv != null ? rv.getLayoutManager() : null;
        android.os.Parcelable scroll = lm != null ? lm.onSaveInstanceState() : null;
        result.dispatchUpdatesTo(new ListUpdateCallback() {
            @Override public void onInserted(int p, int c) { adapter.notifyItemRangeInserted(p + offset, c); }
            @Override public void onRemoved(int p, int c) { adapter.notifyItemRangeRemoved(p + offset, c); }
            @Override public void onMoved(int from, int to) { adapter.notifyItemMoved(from + offset, to + offset); }
            @Override public void onChanged(int p, int c, @NonNull Object payload) {
                adapter.notifyItemRangeChanged(p + offset, c, payload);
            }
        });
        if (scroll != null) lm.onRestoreInstanceState(scroll);
    }
}
