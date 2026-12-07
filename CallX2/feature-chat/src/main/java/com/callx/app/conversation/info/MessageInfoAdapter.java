package com.callx.app.conversation.info;

import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.widget.ImageView;
import android.widget.TextView;

import androidx.annotation.NonNull;
import androidx.recyclerview.widget.DiffUtil;
import androidx.recyclerview.widget.RecyclerView;

import com.callx.app.chat.R;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

import com.callx.app.cache.RowAvatarTarget;

/**
 * MessageInfoAdapter — backs MessageInfoBottomSheet's RecyclerView.
 *
 * Rows are plain MessageInfoRow data built once by MessageInfoRowBuilder,
 * so onBindViewHolder is just text/image assignment on already-inflated,
 * recycled views. The old MessageInfoActivity inflated every row (and, for
 * a group's "Read by" section, fired a Glide load per member) synchronously
 * the moment the screen opened — for a large group that's dozens of
 * inflates + image loads in one go, all before anything was even visible.
 * Here only what's on screen gets inflated/bound, and rows scrolled past
 * get their view (and in-flight avatar load) recycled/cancelled.
 *
 * submitList() runs the new rows through DiffUtil instead of always calling
 * notifyDataSetChanged() — the list is built fresh once per open today, but
 * as soon as this sheet reacts to something live (e.g. a read-receipt
 * arriving while it's open), a full notifyDataSetChanged() would rebind
 * every visible row and drop scroll-position-sensitive state (like an
 * in-flight image fade) for no reason; DiffUtil only touches rows that
 * actually changed.
 */
public class MessageInfoAdapter extends RecyclerView.Adapter<RecyclerView.ViewHolder> {

    public static final int VT_PREVIEW = 0;
    public static final int VT_STATUS  = 1;
    public static final int VT_HEADER  = 2;
    public static final int VT_MEMBER  = 3;
    public static final int VT_EMPTY   = 4;

    /** Member avatar box (dp), matching item_message_info_member.xml. Since v1124 the bitmap itself comes from the
     *  shared 47dp row-tier pipeline (ChatAvatarBinder.rowUrl/peekRow/bindRow), not a 38dp custom tier. */
    public static final int AVATAR_SIZE_DP = 38;

    /**
     * v1128: an IMMUTABLE snapshot that is replaced wholesale (never mutated in place) — that is what lets the
     * DiffUtil pass run on a background thread against a list the main thread is not touching.
     */
    private List<MessageInfoRow> rows = java.util.Collections.emptyList();

    public MessageInfoAdapter() {}

    /** Convenience for the initial bind. */
    public MessageInfoAdapter(List<MessageInfoRow> initialRows) {
        rows = initialRows;
    }

    /** The list currently shown (treat as read-only). */
    public List<MessageInfoRow> currentRows() { return rows; }

    /** Diffs newRows against the current list and dispatches only the
     *  actual inserts/removes/changes instead of rebinding everything. */
    public void submitList(List<MessageInfoRow> newRows) {
        if (rows.isEmpty()) {   // v1125: first fill (every open) — a plain insert, no DiffUtil pass
            if (newRows.isEmpty()) return;
            rows = newRows;
            notifyItemRangeInserted(0, newRows.size());
            return;
        }
        DiffUtil.DiffResult result = DiffUtil.calculateDiff(new RowDiffCallback(rows, newRows));
        rows = newRows;
        result.dispatchUpdatesTo(this);
    }

    /** v1128: the O(N) half of a live update — safe on any thread (both lists are immutable snapshots). */
    public static DiffUtil.DiffResult diff(List<MessageInfoRow> oldRows, List<MessageInfoRow> newRows) {
        return DiffUtil.calculateDiff(new RowDiffCallback(oldRows, newRows));
    }

    /**
     * v1128: main-thread half. Applies a diff that was computed off-main against {@code oldRows}; if the adapter's
     * list is no longer that exact snapshot (a newer submit won the race) the stale diff is dropped and the rows
     * are diffed here instead, so the result is always correct.
     */
    public void applyDiff(List<MessageInfoRow> oldRows, List<MessageInfoRow> newRows, DiffUtil.DiffResult result) {
        if (rows != oldRows) { submitList(newRows); return; }
        rows = newRows;
        result.dispatchUpdatesTo(this);
    }

    @Override
    public int getItemCount() {
        return rows.size();
    }

    @Override
    public int getItemViewType(int position) {
        switch (rows.get(position).type) {
            case PREVIEW: return VT_PREVIEW;
            case STATUS:  return VT_STATUS;
            case HEADER:  return VT_HEADER;
            case MEMBER:  return VT_MEMBER;
            default:      return VT_EMPTY;
        }
    }

    @NonNull
    @Override
    public RecyclerView.ViewHolder onCreateViewHolder(@NonNull ViewGroup parent, int viewType) {
        LayoutInflater inf = LayoutInflater.from(parent.getContext());
        switch (viewType) {
            case VT_PREVIEW:
                return new PreviewVH(inf.inflate(R.layout.item_message_info_preview, parent, false));
            case VT_STATUS:
                return new StatusVH(inf.inflate(R.layout.item_message_info_status_row, parent, false));
            case VT_HEADER:
                return new HeaderVH(inf.inflate(R.layout.item_message_info_header, parent, false));
            default: // VT_MEMBER, VT_EMPTY share the same row layout
                return new MemberVH(inf.inflate(R.layout.item_message_info_member, parent, false));
        }
    }

    @Override
    public void onBindViewHolder(@NonNull RecyclerView.ViewHolder holder, int position) {
        MessageInfoRow row = rows.get(position);
        switch (row.type) {
            case PREVIEW: ((PreviewVH) holder).bind(row); break;
            case STATUS:  ((StatusVH) holder).bind(row); break;
            case HEADER:  ((HeaderVH) holder).bind(row); break;
            case MEMBER:  ((MemberVH) holder).bind(row); break;
            case EMPTY:   ((MemberVH) holder).bindEmpty(row); break;
        }
    }

    /**
     * v1126: partial rebind. A live receipt tick usually changes one thing on a row (time label, or the tick when
     * it moves Delivered -> Read), so DiffUtil's payload names exactly those fields and only they are touched —
     * no setText on an unchanged name, no setImageResource on an unchanged tick, no avatar re-peek.
     */
    @Override
    public void onBindViewHolder(@NonNull RecyclerView.ViewHolder holder, int position,
                                 @NonNull List<Object> payloads) {
        if (payloads.isEmpty()) { onBindViewHolder(holder, position); return; }
        int mask = 0;
        for (Object p : payloads) if (p instanceof Integer) mask |= (Integer) p; else { mask = P_ALL; break; }
        final MessageInfoRow row = rows.get(position);
        if (row.type == MessageInfoRow.Type.MEMBER && holder instanceof MemberVH) ((MemberVH) holder).bindPartial(row, mask);
        else if (row.type == MessageInfoRow.Type.STATUS && holder instanceof StatusVH) ((StatusVH) holder).bindPartial(row, mask);
        else onBindViewHolder(holder, position);
    }

    static final int P_LABEL = 1, P_TIME = 1 << 1, P_ICON = 1 << 2, P_AVATAR = 1 << 3, P_DIM = 1 << 4,
            P_ALL = 0xFF;

    @Override
    public void onViewRecycled(@NonNull RecyclerView.ViewHolder holder) {
        super.onViewRecycled(holder);
        // Cancel any in-flight avatar load so a recycled row can't get a
        // stale image swapped in a frame after it's already been rebound.
        if (holder instanceof MemberVH) ((MemberVH) holder).avatar.cancel();
    }

    // ── ViewHolders ───────────────────────────────────────────────────────

    static class PreviewVH extends RecyclerView.ViewHolder {
        final TextView tvPreview, tvSentTime;
        PreviewVH(View v) {
            super(v);
            tvPreview = v.findViewById(R.id.tv_preview);
            tvSentTime = v.findViewById(R.id.tv_sent_time);
        }
        void bind(MessageInfoRow row) {
            tvPreview.setText(row.previewLabel);
            tvSentTime.setText(row.sentTimeLabel);
        }
    }

    static class StatusVH extends RecyclerView.ViewHolder {
        final TextView tvLabel, tvTime;
        final ImageView ivIcon;
        StatusVH(View v) {
            super(v);
            tvLabel = v.findViewById(R.id.tv_status_label);
            tvTime = v.findViewById(R.id.tv_status_time);
            ivIcon = v.findViewById(R.id.iv_status_icon);
        }
        private int shownIcon = -1;
        void bind(MessageInfoRow row) { bindPartial(row, P_ALL); }
        void bindPartial(MessageInfoRow row, int mask) {
            if ((mask & P_LABEL) != 0) tvLabel.setText(row.label);
            if ((mask & P_TIME) != 0) tvTime.setText(row.timeLabel);
            if ((mask & P_ICON) != 0 && row.iconRes != shownIcon) { ivIcon.setImageResource(row.iconRes); shownIcon = row.iconRes; }
            if ((mask & P_DIM) != 0) ivIcon.setAlpha(row.dim ? 0.35f : 1f);
        }
    }

    static class HeaderVH extends RecyclerView.ViewHolder {
        final TextView tvHeader;
        HeaderVH(View v) {
            super(v);
            tvHeader = (TextView) v; // item_message_info_header.xml root IS the TextView
        }
        void bind(MessageInfoRow row) {
            tvHeader.setText(row.label);
        }
    }

    static class MemberVH extends RecyclerView.ViewHolder {
        final ImageView ivAvatar;
        final RowAvatarTarget avatar;
        final TextView tvName, tvTime;
        final ImageView ivTick;
        // v1124: resolved once per holder instead of two Resources.getColor() lookups on every bind.
        final int colorPrimary, colorMuted;
        MemberVH(View v) {
            super(v);
            ivAvatar = v.findViewById(R.id.iv_member_avatar);
            avatar = new RowAvatarTarget(ivAvatar, R.drawable.ic_person);
            tvName = v.findViewById(R.id.tv_member_name);
            tvTime = v.findViewById(R.id.tv_member_time);
            ivTick = v.findViewById(R.id.iv_member_tick);
            colorPrimary = androidx.core.content.ContextCompat.getColor(v.getContext(), R.color.text_primary);
            colorMuted   = androidx.core.content.ContextCompat.getColor(v.getContext(), R.color.text_muted);
        }
        /** v1126: what this holder currently shows, so a (re)bind skips calls that would not change anything.
         *  Pool-reused holders keep these across sheet opens — the guards stay valid because they mirror the
         *  views' real state, which recycling does not reset. */
        private int shownTick = -1, shownColor = 0;
        private boolean shownEmpty = true;   // fresh inflate = layout defaults, treat as "unknown"
        void bind(MessageInfoRow row) { bindPartial(row, P_ALL); }
        void bindPartial(MessageInfoRow row, int mask) {
            if (shownEmpty) {
                ivAvatar.setVisibility(View.VISIBLE);
                tvTime.setVisibility(View.VISIBLE);
                shownEmpty = false;
                mask = P_ALL;
            }
            if ((mask & P_LABEL) != 0) tvName.setText(row.label);
            if (shownColor != colorPrimary) { tvName.setTextColor(colorPrimary); shownColor = colorPrimary; }
            if ((mask & P_TIME) != 0) tvTime.setText(row.timeLabel);

            if ((mask & (P_ICON | P_TIME)) != 0) {
                boolean showTick = row.iconRes != 0 && row.timeLabel != null && !row.timeLabel.isEmpty();
                ivTick.setVisibility(showTick ? View.VISIBLE : View.GONE);
                if (showTick && row.iconRes != shownTick) { ivTick.setImageResource(row.iconRes); shownTick = row.iconRes; }
            }

            // v1124: same row-tier bitmap pipeline as the chat list (url built once off-main in
            // MessageInfoRowBuilder). Hit = synchronous setImageBitmap; miss = one deduped HIGH load.
            // v1126: skipped entirely on a payload bind that did not touch the avatar.
            if ((mask & P_AVATAR) != 0) avatar.set(ivAvatar.getContext(), row.rowUrl);
        }
        void bindEmpty(MessageInfoRow row) {
            avatar.cancel();
            ivAvatar.setVisibility(View.GONE);
            ivTick.setVisibility(View.GONE);
            tvTime.setVisibility(View.GONE);
            shownEmpty = true;
            tvName.setText(row.label);
            if (shownColor != colorMuted) { tvName.setTextColor(colorMuted); shownColor = colorMuted; }
        }
    }

    // ── Diffing ───────────────────────────────────────────────────────────

    private static class RowDiffCallback extends DiffUtil.Callback {
        private final List<MessageInfoRow> oldRows;
        private final List<MessageInfoRow> newRows;

        RowDiffCallback(List<MessageInfoRow> oldRows, List<MessageInfoRow> newRows) {
            this.oldRows = oldRows;
            this.newRows = newRows;
        }

        @Override public int getOldListSize() { return oldRows.size(); }
        @Override public int getNewListSize() { return newRows.size(); }

        @Override
        public boolean areItemsTheSame(int oldPos, int newPos) {
            MessageInfoRow a = oldRows.get(oldPos);
            MessageInfoRow b = newRows.get(newPos);
            if (a.type != b.type) return false;
            // Receipt counts and timestamps change in place. A member UID,
            // rather than a display name, keeps DiffUtil attached to the same
            // person even when names are duplicated or edited.
            return Objects.equals(a.stableKey, b.stableKey);
        }

        @Override
        public boolean areContentsTheSame(int oldPos, int newPos) {
            return oldRows.get(oldPos).contentEquals(newRows.get(newPos));
        }

        /** v1126: which fields changed → partial bind (see onBindViewHolder with payloads). */
        @Override
        public Object getChangePayload(int oldPos, int newPos) {
            final MessageInfoRow a = oldRows.get(oldPos), b = newRows.get(newPos);
            if (a.type != MessageInfoRow.Type.MEMBER && a.type != MessageInfoRow.Type.STATUS) return null; // full bind
            int m = 0;
            if (!Objects.equals(a.label, b.label)) m |= P_LABEL;
            if (!Objects.equals(a.timeLabel, b.timeLabel)) m |= P_TIME;
            if (a.iconRes != b.iconRes) m |= P_ICON;
            if (a.dim != b.dim) m |= P_DIM;
            if (!Objects.equals(a.rowUrl, b.rowUrl) || !Objects.equals(a.photoUrl, b.photoUrl)) m |= P_AVATAR;
            return m == 0 ? null : m;
        }
    }
}
