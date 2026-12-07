package com.callx.app.media;

import androidx.annotation.Nullable;

/** One cell of the group "Shared Media" grid (an album message expands into several). */
public final class SharedMediaItem {
    /** Unique cell id: message id, or "messageId#index" for album children. */
    public final String id;
    /** Owning message id (used to drop deleted messages). */
    public final String msgId;
    public final String url;
    @Nullable public final String thumbUrl;
    /** "image" | "video" | "file" */
    public final String type;
    public final long   timestamp;
    @Nullable public final String label;

    public SharedMediaItem(String id, String msgId, String url, @Nullable String thumbUrl,
                           String type, long timestamp, @Nullable String label) {
        this.id = id; this.msgId = msgId; this.url = url; this.thumbUrl = thumbUrl;
        this.type = type; this.timestamp = timestamp; this.label = label;
    }

    /** Cell is visually identical (DiffUtil content check). */
    public boolean sameContent(SharedMediaItem o) {
        return o != null && url.equals(o.url) && type.equals(o.type)
                && java.util.Objects.equals(thumbUrl, o.thumbUrl)
                && java.util.Objects.equals(label, o.label);
    }
}
