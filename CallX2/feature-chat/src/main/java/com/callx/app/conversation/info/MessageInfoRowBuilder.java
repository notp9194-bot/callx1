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

    public static List<MessageInfoRow> build(MessageInfoData data) {
        return build(null, data);
    }

    /** v1124: with a Context the member rows also carry their row-tier avatar URL, built here (off-main). */
    public static List<MessageInfoRow> build(Context ctx, MessageInfoData data) {
        List<MessageInfoRow> rows = new ArrayList<>();
        final Date date = new Date();   // one Date reused for every row's time label

        rows.add(MessageInfoRow.preview(data.previewLabel, "Sent  •  " + formatTime(date, data.sentAt)));

        if (!data.isOutgoing) {
            // Received message (1:1 or group) — nothing more granular to show.
            rows.add(MessageInfoRow.status(
                    data.incomingStatus != null ? capitalize(data.incomingStatus) : "Sent",
                    "",
                    R.drawable.ic_single_tick,
                    false));
            return rows;
        }

        if (!data.isGroup) {
            // 1:1 outgoing — two rows: Seen, Delivered (WhatsApp order: newest first).
            rows.add(MessageInfoRow.status("Seen",
                    data.readAt != null ? formatTime(date, data.readAt) : "Not seen yet",
                    R.drawable.ic_double_tick_blue,
                    data.readAt == null));
            rows.add(MessageInfoRow.status("Delivered",
                    data.deliveredAt != null ? formatTime(date, data.deliveredAt) : "Not delivered yet",
                    R.drawable.ic_double_tick,
                    data.deliveredAt == null));
            return rows;
        }

        // Group outgoing — sectioned per-member breakdown.
        rows.add(MessageInfoRow.header("READ BY (" + data.readBy.size() + "/" + data.totalOthers + ")"));
        if (data.readBy.isEmpty()) {
            rows.add(MessageInfoRow.empty("No one yet"));
        } else {
            for (MessageInfoData.MemberReceipt r : data.readBy) {
                rows.add(MessageInfoRow.member(r.uid, r.name,
                        r.timestamp != null ? formatTime(date, r.timestamp) : "",
                        R.drawable.ic_double_tick_blue, r.photoUrl, rowUrl(ctx, r)));
            }
        }

        rows.add(MessageInfoRow.header("DELIVERED TO (" + data.deliveredOnly.size() + ")"));
        if (data.deliveredOnly.isEmpty()) {
            rows.add(MessageInfoRow.empty("—"));
        } else {
            for (MessageInfoData.MemberReceipt r : data.deliveredOnly) {
                rows.add(MessageInfoRow.member(r.uid, r.name,
                        r.timestamp != null ? formatTime(date, r.timestamp) : "",
                        R.drawable.ic_double_tick, r.photoUrl, rowUrl(ctx, r)));
            }
        }

        if (!data.pending.isEmpty()) {
            rows.add(MessageInfoRow.header("PENDING (" + data.pending.size() + ")"));
            for (MessageInfoData.MemberReceipt r : data.pending) {
                rows.add(MessageInfoRow.member(r.uid, r.name, "", 0, r.photoUrl, rowUrl(ctx, r)));
            }
        }

        return rows;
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
