package com.callx.app.media;

import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;

import androidx.annotation.NonNull;
import androidx.recyclerview.widget.DiffUtil;
import androidx.recyclerview.widget.ListAdapter;
import androidx.recyclerview.widget.RecyclerView;

import com.callx.app.chat.R;
import com.callx.app.media.canvas.MediaThumbCanvasView;

import java.util.ArrayList;
import java.util.List;

/**
 * MediaThumbAdapter — 3-column square media grid for GroupInfoActivity (preview) and
 * GroupMediaViewerActivity (full).
 *
 * v3:
 *  - ListAdapter + DiffUtil (was notifyDataSetChanged → every cell re-bound/re-decoded on any change).
 *  - Cells are squares via MediaThumbCanvasView#setSquare — no parent.getMeasuredWidth()/3 guess
 *    (that was 0 before first layout → zero-size cells).
 *  - maxItems is a constructor argument. The old hard-coded Math.min(size, 9) in getItemCount()
 *    also capped the full "View all media" screen at 9 items.
 *  - Click passes the item itself (type + thumb), not an O(n) indexOf(url) lookup.
 *  - Videos get a play badge, files get an extension/name label.
 */
public class MediaThumbAdapter extends ListAdapter<SharedMediaItem, MediaThumbAdapter.VH> {

    public interface OnMediaClickListener { void onClick(SharedMediaItem item); }

    private static final DiffUtil.ItemCallback<SharedMediaItem> DIFF = new DiffUtil.ItemCallback<SharedMediaItem>() {
        @Override public boolean areItemsTheSame(@NonNull SharedMediaItem a, @NonNull SharedMediaItem b) {
            return a.id.equals(b.id);
        }
        @Override public boolean areContentsTheSame(@NonNull SharedMediaItem a, @NonNull SharedMediaItem b) {
            return a.sameContent(b);
        }
    };

    private final int maxItems;
    private final OnMediaClickListener listener;

    /** @param maxItems cap on shown cells (Integer.MAX_VALUE for no cap). */
    public MediaThumbAdapter(int maxItems, OnMediaClickListener listener) {
        super(DIFF);
        this.maxItems = maxItems;
        this.listener = listener;
        setHasStableIds(false);
    }

    /** Submit a list, applying the cap. */
    public void submit(List<SharedMediaItem> items) {
        if (items != null && items.size() > maxItems) items = new ArrayList<>(items.subList(0, maxItems));
        submitList(items);
    }

    @NonNull @Override
    public VH onCreateViewHolder(@NonNull ViewGroup parent, int viewType) {
        View v = LayoutInflater.from(parent.getContext())
                .inflate(R.layout.item_media_thumb, parent, false);
        v.setLayoutParams(new RecyclerView.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        VH h = new VH(v);
        h.thumbView.setSquare(true);
        return h;
    }

    @Override
    public void onBindViewHolder(@NonNull VH h, int pos) {
        final SharedMediaItem item = getItem(pos);
        h.thumbView.setPlayBadge("video".equals(item.type));
        h.thumbView.setLabel("file".equals(item.type) ? (item.label != null ? item.label : "file") : null);
        h.thumbView.setImageUrl("file".equals(item.type) ? null : item.thumbUrl);
        h.thumbView.setOnThumbClickListener(() -> listener.onClick(item));
    }

    @Override
    public void onViewRecycled(@NonNull VH h) {
        // Cancel the in-flight Glide request of a cell that scrolled away.
        h.thumbView.setImageUrl(null);
        super.onViewRecycled(h);
    }

    static class VH extends RecyclerView.ViewHolder {
        final MediaThumbCanvasView thumbView;
        VH(@NonNull View itemView) {
            super(itemView);
            thumbView = itemView.findViewById(R.id.iv_media_thumb);
        }
    }
}
