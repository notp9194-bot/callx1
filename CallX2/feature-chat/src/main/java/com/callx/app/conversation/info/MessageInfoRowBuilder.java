package com.callx.app.conversation.info;

import android.content.Context;

import com.callx.app.cache.ChatAvatarBinder;
import com.callx.app.chat.R;

import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Locale;

/**
 * Builds the flattened List<MessageInfoRow> MessageInfoBottomSheet's
 * RecyclerView is backed by. Same sent/delivered/seen (1:1) and
 * read-by/delivered-to/pending (group) logic MessageInfoActivity used to
 * run straight against inflated Views — here it just appends plain data,
 * so it runs once, cheaply, before the RecyclerView is even attached.
 */
public final class MessageInfoRowBuilder {

    private static final ThreadLocal<java.text.SimpleDateFormat> SDF =
            new ThreadLocal<java.text.SimpleDateFormat>() {
                @Override protected java.text.SimpleDateFormat initialValue() {
                    return new java.text.SimpleDateFormat("dd MMM yyyy, hh:mm a",
                            Locale.getDefault());
                }
            };

    private MessageInfoRowBuilder() {}

    /**
     * v1128: per-sheet memo of the member rows from the previous build, keyed by uid. A live receipt tick changes
     * ONE member (Pending -> Delivered -> Read); the other N-1 rows are identical, so their MessageInfoRow objects
     * (already formatted time label + row-tier avatar URL) are reused as-is: no SimpleDateFormat.format(), no CDN URL
     * string building and no new row allocation per unchanged member — only the member that moved is rebuilt, and
     * it lands in its new section because the list is still assembled section by section. Reused instances also let
     * the adapter's DiffUtil short-circuit on identity.
     *
     * Not thread-safe: owned by one sheet and used only from MessageInfoBottomSheet's single-thread row executor.
     */
    public static final class RowCache {
        private static final class Entry {
            MessageInfoRow row; String name; Long ts; String photo; long av; int icon; boolean showTime; int gen;
        }
        private final java.util.HashMap<String, Entry> map = new java.util.HashMap<>();
        private int gen;
    }

    public static List<MessageInfoRow> build(MessageInfoData data) {
        return build(null, data);
    }

    /** v1124: with a Context the member rows also carry their row-tier avatar URL, built here (off-main). */
    public static List<MessageInfoRow> build(Context ctx, MessageInfoData data) {
        return build(ctx, data, null);
    }

    public static List<MessageInfoRow> build(Context ctx, MessageInfoData data, RowCache cache) {
        if (cache != null) cache.gen++;
        List<MessageInfoRow> rows = new ArrayList<>(data.readBy.size() + data.deliveredOnly.size()
                + data.pending.size() + 6);
        final Date date = new Date();   // one Date reused for every row's time label

        rows.add(MessageInfoRow.preview(data.previewLabel, "Sent  •  " + formatTime(date, data.sentAt)));

        if (!data.isOutgoing) {
            // Received message (1:1 or group) — nothing more granular to show.
            rows.add(MessageInfoRow.status(
                    data.incomingStatus != null ? capitalize(data.incomingStatus) : "Sent",
                    "",
                    R.drawable.ic_chat_tick_single,
                    false));
            return rows;
        }

        if (!data.isGroup) {
            // 1:1 outgoing — two rows: Seen, Delivered (WhatsApp order: newest first).
            rows.add(MessageInfoRow.status("Seen",
                    data.readAt != null ? formatTime(date, data.readAt) : "Not seen yet",
                    R.drawable.ic_chat_tick_read,
                    data.readAt == null));
            rows.add(MessageInfoRow.status("Delivered",
                    data.deliveredAt != null ? formatTime(date, data.deliveredAt) : "Not delivered yet",
                    R.drawable.ic_chat_tick_delivered,
                    data.deliveredAt == null));
            return rows;
        }

        // Group outgoing — sectioned per-member breakdown.
        rows.add(MessageInfoRow.header("READ BY (" + data.readBy.size() + "/" + data.totalOthers + ")"));
        if (data.readBy.isEmpty()) {
            rows.add(MessageInfoRow.empty("No one yet"));
        } else {
            for (MessageInfoData.MemberReceipt r : data.readBy) {
                rows.add(memberRow(ctx, date, r, R.drawable.ic_chat_tick_read, true, cache));
            }
        }

        rows.add(MessageInfoRow.header("DELIVERED TO (" + data.deliveredOnly.size() + ")"));
        if (data.deliveredOnly.isEmpty()) {
            rows.add(MessageInfoRow.empty("—"));
        } else {
            for (MessageInfoData.MemberReceipt r : data.deliveredOnly) {
                rows.add(memberRow(ctx, date, r, R.drawable.ic_chat_tick_delivered, true, cache));
            }
        }

        if (!data.pending.isEmpty()) {
            rows.add(MessageInfoRow.header("PENDING (" + data.pending.size() + ")"));
            for (MessageInfoData.MemberReceipt r : data.pending) {
                rows.add(memberRow(ctx, date, r, 0, false, cache));
            }
        }

        if (cache != null && !cache.map.isEmpty()) {   // members that left / are no longer listed
            final java.util.Iterator<RowCache.Entry> it = cache.map.values().iterator();
            while (it.hasNext()) if (it.next().gen != cache.gen) it.remove();
        }
        return rows;
    }

    /** One member row; reuses the previous build's row when nothing that is shown has changed. */
    private static MessageInfoRow memberRow(Context ctx, Date date, MessageInfoData.MemberReceipt r,
                                            int iconRes, boolean showTime, RowCache cache) {
        final boolean cacheable = cache != null && r.uid != null;
        RowCache.Entry e = null;
        if (cacheable) {
            e = cache.map.get(r.uid);
            if (e != null && e.icon == iconRes && e.showTime == showTime && e.av == r.avatarVersion
                    && java.util.Objects.equals(e.ts, r.timestamp)
                    && java.util.Objects.equals(e.name, r.name)
                    && java.util.Objects.equals(e.photo, r.photoUrl)) {
                e.gen = cache.gen;
                return e.row;
            }
        }
        final MessageInfoRow row = MessageInfoRow.member(r.uid, r.name,
                showTime && r.timestamp != null ? formatTime(date, r.timestamp) : "",
                iconRes, r.photoUrl, rowUrl(ctx, r));
        if (cacheable) {
            if (e == null) { e = new RowCache.Entry(); cache.map.put(r.uid, e); }
            e.row = row; e.name = r.name; e.ts = r.timestamp; e.photo = r.photoUrl; e.av = r.avatarVersion;
            e.icon = iconRes; e.showTime = showTime; e.gen = cache.gen;
        }
        return row;
    }

    private static String rowUrl(Context ctx, MessageInfoData.MemberReceipt r) {
        if (ctx == null || r.photoUrl == null || r.photoUrl.isEmpty()) return null;
        return ChatAvatarBinder.rowUrl(ctx, r.photoUrl, r.avatarVersion);
    }

    private static String formatTime(Date reuse, long ts) {
        if (ts <= 0) return "";
        reuse.setTime(ts);
        return SDF.get().format(reuse);
    }

    private static String capitalize(String s) {
        if (s == null || s.isEmpty()) return s;
        return Character.toUpperCase(s.charAt(0)) + s.substring(1);
    }
}
