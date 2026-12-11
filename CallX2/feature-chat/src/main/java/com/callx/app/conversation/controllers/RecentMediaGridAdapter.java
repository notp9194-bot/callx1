package com.callx.app.conversation.controllers;

import android.content.Context;
import android.net.Uri;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.widget.ImageView;
import android.widget.TextView;

import androidx.annotation.NonNull;
import androidx.core.view.ViewCompat;
import androidx.recyclerview.widget.DiffUtil;
import androidx.recyclerview.widget.ListUpdateCallback;
import androidx.recyclerview.widget.RecyclerView;

import com.bumptech.glide.Glide;
import com.bumptech.glide.ListPreloader;
import com.bumptech.glide.RequestBuilder;
import com.bumptech.glide.RequestManager;
import com.bumptech.glide.load.DecodeFormat;
import com.bumptech.glide.request.RequestOptions;
import com.callx.app.chat.R;

import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * 4-column "Recents" grid shown in the attach sheet — camera tile at
 * position 0 (folded in here instead of a separate horizontal strip, so
 * the collapsed/peek state can show camera + recent thumbnails as one
 * continuous grid, matching the reference screenshot) followed by recent
 * gallery thumbnails. Deliberately plain View-based cells, not Canvas —
 * this list is short-lived (only inflated while the sheet is open) and
 * RecyclerView recycling already keeps it smooth; canvas-rendering it
 * would add complexity for no measurable gain here. Chat message list is
 * where canvas rendering actually pays off (persistent, long-lived, high
 * scroll volume).
 *
 * Performance pass:
 *  - Selection taps used to notifyDataSetChanged() the whole grid, which
 *    re-issued a Glide load for every bound cell on every tap. Now the
 *    grid listens directly to MediaSelectionState's per-uri
 *    ToggleListener and does a targeted notifyItemChanged(pos, PAYLOAD)
 *    so onBindViewHolder can skip the Glide call entirely and just flip
 *    the selection scrim/badge (see onBindViewHolder(payloads) below).
 *  - Thumbnails are decoded pre-downsampled to the actual cell size
 *    (.override(), same options + same Drawable request type for bind AND
 *    preload so Glide's cache keys match) instead of full MediaStore resolution, and use
 *    RGB_565 (no alpha needed for photos) to halve per-bitmap memory —
 *    both cut CPU/GC pressure while flinging.
 *  - A single RequestOptions instance is built once and reused for every
 *    bind instead of Glide re-building a fresh options chain per cell.
 *  - Implements Glide's ListPreloader.PreloadModelProvider so the next
 *    ~12 thumbnails below the fold are already warm in Glide's cache
 *    before they scroll into view (see AttachSheetRecentMediaBinder,
 *    which wires a RecyclerViewPreloader against this adapter).
 */
public class RecentMediaGridAdapter extends RecyclerView.Adapter<RecentMediaGridAdapter.VH>
        implements ListPreloader.PreloadModelProvider<Uri> {

    private static final Object PAYLOAD_SELECTION = new Object();
    private static final long CAMERA_ITEM_ID = -1L;

    public interface Listener {
        /** Tap toggles selection now (see MediaSelectionState) instead of sending immediately. */
        void onMediaToggled(RecentMediaLoader.Item item);
    }

    /** Long-press on a media cell (not the camera tile) — used for the larger preview. */
    public interface LongPressListener {
        void onMediaLongPressed(RecentMediaLoader.Item item);
    }

    /** Fired when the camera tile (position 0) is tapped. Optional — pass null if this
     *  grid instance doesn't render a camera tile (kept off getItemCount/position math either way). */
    public interface CameraListener {
        void onCameraTapped();
    }

    private final Context context;
    private final Listener listener;
    private final CameraListener cameraListener;
    private final MediaSelectionState selection;
    private int cellSizePx;
    private RequestOptions thumbOptions;
    private LongPressListener longPressListener;
    private List<RecentMediaLoader.Item> items = Collections.emptyList();
    /** uri -> adapter position (item index, NOT accounting for the +1 camera-tile offset). */
    private final Map<Uri, Integer> positionByUri = new HashMap<>();

    public RecentMediaGridAdapter(Context context, Listener listener, MediaSelectionState selection, int cellSizePx) {
        this(context, listener, null, selection, cellSizePx);
    }

    public RecentMediaGridAdapter(Context context, Listener listener, CameraListener cameraListener,
                                   MediaSelectionState selection, int cellSizePx) {
        this.context = context.getApplicationContext();
        this.listener = listener;
        this.cameraListener = cameraListener;
        this.selection = selection;
        this.cellSizePx = cellSizePx;
        this.thumbOptions = buildThumbOptions(cellSizePx);
        setHasStableIds(true);
        selection.addToggleListener(this::notifyUriChanged);
    }

    // PERF: one shared RequestOptions per cell size (same instance for bind + preload + pool warm-up).
    private static volatile RequestOptions sThumbOptions;
    private static volatile int sThumbPx = -1;

    static RequestOptions thumbOptions(int px) {
        final int p = Math.max(1, px);
        RequestOptions o = sThumbOptions;
        if (o != null && sThumbPx == p) return o;
        o = new RequestOptions()
                .centerCrop()
                .override(p)
                .format(DecodeFormat.PREFER_RGB_565)
                .dontAnimate();
        sThumbOptions = o;
        sThumbPx = p;
        return o;
    }

    private static RequestOptions buildThumbOptions(int px) { return thumbOptions(px); }

    /**
     * THE one way a grid thumbnail request is built (bind, RecyclerViewPreloader, prewarm pool) so
     * their Glide cache keys match. Q+: MediaStore's own thumbnail (cheap, also for video), with the
     * plain uri load as the error fallback; older: plain uri load.
     */
    static RequestBuilder<android.graphics.drawable.Drawable> thumbRequest(
            RequestManager rm, Uri uri, int px, RequestOptions opts) {
        RequestBuilder<android.graphics.drawable.Drawable> plain = rm.load(uri).apply(opts);
        if (android.os.Build.VERSION.SDK_INT < 29) return plain;
        // MediaStore's thumbnail is already a small pre-generated file: re-encoding + writing it into Glide's
        // resource disk cache would only add CPU/IO per cell on first load. The fallback (full decode) keeps
        // the default strategy, where the resource cache does pay off.
        return rm.load(new RecentMediaThumb(uri, Math.max(1, px))).apply(opts)
                .diskCacheStrategy(com.bumptech.glide.load.engine.DiskCacheStrategy.NONE)
                .error(plain);
    }

    /**
     * Full-screen preview request (long-press preview). ONE builder shared by the preview dialog and the
     * touch-down warm-up below so both hit the same Glide cache key.
     */
    static RequestBuilder<android.graphics.drawable.Drawable> previewRequest(
            RequestManager rm, Uri uri, int w, int h) {
        return rm.load(uri).override(w, h).fitCenter().dontAnimate();
    }

    /**
     * Column count / sheet width changed (rotation, tablet, split-screen): new square cell size.
     * Cell height is re-applied on every bind, so recycled holders pick it up too.
     */
    public void setCellSize(int px) {
        if (px <= 0 || px == cellSizePx) return;
        cellSizePx = px;
        thumbOptions = buildThumbOptions(px);
        notifyDataSetChanged();
    }

    public void setLongPressListener(LongPressListener l) {
        this.longPressListener = l;
    }

    /** Media item shown at this adapter position, or null for the camera tile / out of range. */
    public RecentMediaLoader.Item itemAt(int adapterPosition) {
        int idx = adapterPosition - offset();
        return idx < 0 || idx >= items.size() ? null : items.get(idx);
    }

    /** +1 slot reserved for the camera tile at position 0 when this grid renders one. */
    private int offset() {
        return cameraListener != null ? 1 : 0;
    }

    public void submit(List<RecentMediaLoader.Item> newItems) {
        final List<RecentMediaLoader.Item> old = this.items;
        this.items = newItems;
        reindex();
        // PERF: a refresh used to rebind (and re-issue a Glide load for) every cell;
        // diff by uri so only the really inserted/removed cells are touched.
        if (old == null || old.isEmpty() || newItems == null || newItems.isEmpty()) {
            notifyDataSetChanged();
            return;
        }
        final List<RecentMediaLoader.Item> neu = newItems;
        final int off = offset();
        DiffUtil.calculateDiff(new DiffUtil.Callback() {
            @Override public int getOldListSize() { return old.size(); }
            @Override public int getNewListSize() { return neu.size(); }
            @Override public boolean areItemsTheSame(int o, int n) {
                return old.get(o).uri.equals(neu.get(n).uri);
            }
            @Override public boolean areContentsTheSame(int o, int n) {
                RecentMediaLoader.Item a = old.get(o), b = neu.get(n);
                return a.isVideo == b.isVideo && a.durationMs == b.durationMs;
            }
        }, false).dispatchUpdatesTo(new ListUpdateCallback() {
            @Override public void onInserted(int position, int count) { notifyItemRangeInserted(position + off, count); }
            @Override public void onRemoved(int position, int count) { notifyItemRangeRemoved(position + off, count); }
            @Override public void onMoved(int from, int to) { notifyItemMoved(from + off, to + off); }
            @Override public void onChanged(int position, int count, Object payload) {
                notifyItemRangeChanged(position + off, count, payload);
            }
        });
    }

    /** Appends a page fetched by RecentMediaLoader#loadRecentPage — powers the
     *  grid's infinite scroll (see AttachSheetRecentMediaBinder's scroll listener). */
    public void append(List<RecentMediaLoader.Item> more) {
        if (more.isEmpty()) return;
        int start = items.size();
        List<RecentMediaLoader.Item> combined = new java.util.ArrayList<>(items);
        combined.addAll(more);
        items = combined;
        for (int i = start; i < items.size(); i++) positionByUri.put(items.get(i).uri, i);
        notifyItemRangeInserted(offset() + start, more.size());
    }

    private void reindex() {
        positionByUri.clear();
        for (int i = 0; i < items.size(); i++) positionByUri.put(items.get(i).uri, i);
    }

    /** Targeted refresh triggered by MediaSelectionState.ToggleListener — no full rebind. */
    private void notifyUriChanged(Uri uri) {
        Integer pos = positionByUri.get(uri);
        if (pos != null) notifyItemChanged(pos + offset(), PAYLOAD_SELECTION);
    }

    /** Last media item currently loaded (the keyset-paging cursor), or null if none. */
    public RecentMediaLoader.Item getLastItem() {
        return items.isEmpty() ? null : items.get(items.size() - 1);
    }

    public int getLoadedCount() {
        return items.size();
    }

    public boolean isEmpty() {
        return items.isEmpty();
    }

    @Override
    public long getItemId(int position) {
        if (cameraListener != null && position == 0) return CAMERA_ITEM_ID;
        return items.get(position - offset()).uri.hashCode();
    }

    @NonNull @Override
    public VH onCreateViewHolder(@NonNull ViewGroup parent, int viewType) {
        // Single canvas-drawn cell (see MediaCellView) instead of inflating a 7-view XML per holder.
        MediaCellView v = new MediaCellView(parent.getContext());
        final int side = cellSizePx > 0 ? cellSizePx : ViewGroup.LayoutParams.MATCH_PARENT;
        v.setLayoutParams(new RecyclerView.LayoutParams(side, side));
        VH h = new VH(v);
        // Click listener registered once per ViewHolder instead of a fresh
        // lambda allocation on every onBindViewHolder call; the holder
        // always dispatches whatever item is currently bound to it.
        h.itemView.setOnClickListener(x -> {
            if (h.isCamera) {
                if (cameraListener != null) cameraListener.onCameraTapped();
            } else if (h.boundItem != null) {
                listener.onMediaToggled(h.boundItem);
            }
        });
        // PERF: a finger that rests on a photo for ~120ms is probably a long-press -> decode the
        // full-screen preview now (the long-press fires at ~400ms), so the preview opens already decoded.
        // Cancelled on lift / move; never consumes the touch (click + long-click work as before).
        final android.util.DisplayMetrics dm = parent.getResources().getDisplayMetrics();
        final int slop = android.view.ViewConfiguration.get(parent.getContext()).getScaledTouchSlop();
        h.previewWarm = () -> {
            RecentMediaLoader.Item it = h.boundItem;
            if (it == null || it.isVideo) return;
            try {
                previewRequest(Glide.with(context), it.uri, dm.widthPixels, dm.heightPixels)
                        .preload(dm.widthPixels, dm.heightPixels);
            } catch (Throwable ignored) { /* Glide not ready / low memory */ }
        };
        h.itemView.setOnTouchListener((tv, e) -> {
            switch (e.getActionMasked()) {
                case android.view.MotionEvent.ACTION_DOWN:
                    tv.removeCallbacks(h.previewWarm);
                    if (!h.isCamera && h.boundItem != null && !h.boundItem.isVideo && longPressListener != null) {
                        h.downX = e.getX(); h.downY = e.getY();
                        tv.postDelayed(h.previewWarm, 120);
                    }
                    break;
                case android.view.MotionEvent.ACTION_MOVE:
                    if (Math.abs(e.getX() - h.downX) > slop || Math.abs(e.getY() - h.downY) > slop) {
                        tv.removeCallbacks(h.previewWarm);
                    }
                    break;
                case android.view.MotionEvent.ACTION_UP:
                case android.view.MotionEvent.ACTION_CANCEL:
                    tv.removeCallbacks(h.previewWarm);
                    break;
                default: break;
            }
            return false;
        });
        h.itemView.setOnLongClickListener(x -> {
            if (h.isCamera || h.boundItem == null || longPressListener == null) return false;
            longPressListener.onMediaLongPressed(h.boundItem);
            return true;
        });
        return h;
    }

    @Override
    public void onBindViewHolder(@NonNull VH h, int position) {
        onBindViewHolder(h, position, Collections.emptyList());
    }

    @Override
    public void onBindViewHolder(@NonNull VH h, int position, @NonNull List<Object> payloads) {
        ViewGroup.LayoutParams cellLp = h.itemView.getLayoutParams();
        if (cellSizePx > 0 && cellLp != null && cellLp.height != cellSizePx) cellLp.height = cellSizePx;
        boolean selectionOnly = !payloads.isEmpty() && payloads.contains(PAYLOAD_SELECTION);

        if (cameraListener != null && position == 0) {
            h.isCamera = true;
            h.boundItem = null;
            if (!selectionOnly) {
                Glide.with(h.thumb).clear(h.thumb);
                h.thumb.bindCamera();
            }
            h.thumb.setSelectionOrder(0);
            h.itemView.setContentDescription(h.itemView.getContext().getString(R.string.attach_camera));
            ViewCompat.setStateDescription(h.itemView, null);
            return;
        }

        h.isCamera = false;
        RecentMediaLoader.Item item = items.get(position - offset());
        h.boundItem = item;

        if (!selectionOnly) {
            h.thumb.bindMedia(item.isVideo ? formatDuration(item.durationMs) : null);
            thumbRequest(Glide.with(h.thumb), item.uri, cellSizePx, thumbOptions).into(h.thumb);
            if (item.isVideo) {
                h.itemView.setContentDescription(h.itemView.getContext().getString(
                        R.string.attach_video_duration, formatDuration(item.durationMs)));
            } else {
                h.itemView.setContentDescription(h.itemView.getContext().getString(R.string.attach_photo));
            }
        }

        boolean isSelected = selection.isSelected(item.uri);
        int order = isSelected ? selection.orderOf(item.uri) : 0;
        h.thumb.setSelectionOrder(isSelected ? Math.max(1, order) : 0);
        // Screen readers: announce "Selected, number N" / "Not selected" as the cell's state.
        ViewCompat.setStateDescription(h.itemView, isSelected
                ? h.itemView.getContext().getString(R.string.attach_selected_n, order)
                : h.itemView.getContext().getString(R.string.attach_not_selected));
    }

    @Override
    public int getItemCount() {
        return offset() + items.size();
    }

    private static String formatDuration(long ms) {
        long totalSec = ms / 1000;
        return String.format(Locale.US, "%d:%02d", totalSec / 60, totalSec % 60);
    }

    // --- ListPreloader.PreloadModelProvider: warms upcoming thumbnails ahead of scroll ---

    @NonNull @Override
    public List<Uri> getPreloadItems(int position) {
        int idx = position - offset();
        if (idx < 0 || idx >= items.size()) return Collections.emptyList();
        return Collections.singletonList(items.get(idx).uri);
    }

    @Override
    public RequestBuilder<?> getPreloadRequestBuilder(@NonNull Uri uri) {
        return thumbRequest(Glide.with(context), uri, cellSizePx, thumbOptions);
    }

    static class VH extends RecyclerView.ViewHolder {
        final MediaCellView thumb;   // the whole cell (ImageView: Glide target + overlays)
        boolean isCamera;
        Runnable previewWarm;
        float downX, downY;
        RecentMediaLoader.Item boundItem;
        VH(@NonNull MediaCellView v) {
            super(v);
            thumb = v;
        }
    }
}
