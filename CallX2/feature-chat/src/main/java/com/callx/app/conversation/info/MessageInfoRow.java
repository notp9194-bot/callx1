package com.callx.app.conversation.info;

/**
 * MessageInfoRow — one flattened row for MessageInfoAdapter's RecyclerView.
 *
 * MessageInfoRowBuilder turns a MessageInfoData into a List<MessageInfoRow>
 * up front as plain data (no LayoutInflater, no Glide). The old
 * MessageInfoActivity built the same rows by directly inflating +
 * populating a View per row into a LinearLayout — this splits that in two
 * so the adapter only has to bind/recycle whatever's actually on screen.
 */
public class MessageInfoRow {

    public enum Type { PREVIEW, STATUS, HEADER, MEMBER, EMPTY }

    public final Type type;
    /** Stable identity independent of changing receipt counts/timestamps. */
    public String stableKey;

    // PREVIEW
    public String previewLabel;
    public String sentTimeLabel;

    // STATUS / MEMBER (shared fields)
    /** Status label ("Seen"/"Delivered") or member display name. */
    public String label;
    /** Formatted timestamp, or "" when not yet available. */
    public String timeLabel;
    /** Tick drawable res id; 0 = none. */
    public int iconRes;
    /** STATUS only — dims the icon when the state hasn't happened yet. */
    public boolean dim;
    /** MEMBER only. */
    public String photoUrl;
    /** MEMBER only, v1124: row-tier URL (ChatAvatarBinder.rowUrl) built once off-main by the row builder, so the
     *  bind does no URL string work and shares the chat list's bitmap-cache key. null = no photo. */
    public String rowUrl;

    private MessageInfoRow(Type type) {
        this.type = type;
    }

    public static MessageInfoRow preview(String previewLabel, String sentTimeLabel) {
        MessageInfoRow r = new MessageInfoRow(Type.PREVIEW);
        r.stableKey = "preview";
        r.previewLabel = previewLabel;
        r.sentTimeLabel = sentTimeLabel;
        return r;
    }

    public static MessageInfoRow status(String label, String timeLabel, int iconRes, boolean dim) {
        MessageInfoRow r = new MessageInfoRow(Type.STATUS);
        r.stableKey = "status:" + label;
        r.label = label;
        r.timeLabel = timeLabel;
        r.iconRes = iconRes;
        r.dim = dim;
        return r;
    }

    public static MessageInfoRow header(String text) {
        MessageInfoRow r = new MessageInfoRow(Type.HEADER);
        r.stableKey = text != null && text.startsWith("READ BY")
                ? "header:read" : text != null && text.startsWith("DELIVERED TO")
                ? "header:delivered" : "header:pending";
        r.label = text;
        return r;
    }

    public static MessageInfoRow member(String name, String timeLabel, int iconRes, String photoUrl) {
        return member(null, name, timeLabel, iconRes, photoUrl);
    }

    public static MessageInfoRow member(String uid, String name, String timeLabel,
                                        int iconRes, String photoUrl) {
        return member(uid, name, timeLabel, iconRes, photoUrl, null);
    }

    public static MessageInfoRow member(String uid, String name, String timeLabel,
                                        int iconRes, String photoUrl, String rowUrl) {
        MessageInfoRow r = new MessageInfoRow(Type.MEMBER);
        r.rowUrl = rowUrl;
        r.stableKey = uid == null ? "member:" + name : "member:" + uid;
        r.label = name;
        r.timeLabel = timeLabel;
        r.iconRes = iconRes;
        r.photoUrl = photoUrl;
        return r;
    }

    public static MessageInfoRow empty(String text) {
        MessageInfoRow r = new MessageInfoRow(Type.EMPTY);
        r.stableKey = "empty";
        r.label = text;
        return r;
    }

    /** Field-level equality used by MessageInfoAdapter's DiffUtil callback
     *  to decide whether a row actually needs rebinding. */
    public boolean contentEquals(MessageInfoRow o) {
        if (o == this) return true;   // v1128: RowCache hands the same instance to unchanged members
        if (o == null || type != o.type) return false;
        return java.util.Objects.equals(previewLabel, o.previewLabel)
                && java.util.Objects.equals(sentTimeLabel, o.sentTimeLabel)
                && java.util.Objects.equals(label, o.label)
                && java.util.Objects.equals(timeLabel, o.timeLabel)
                && iconRes == o.iconRes
                && dim == o.dim
                && java.util.Objects.equals(photoUrl, o.photoUrl)
                && java.util.Objects.equals(rowUrl, o.rowUrl);
    }
}
