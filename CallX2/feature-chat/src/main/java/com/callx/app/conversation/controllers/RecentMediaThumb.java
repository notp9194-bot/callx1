package com.callx.app.conversation.controllers;

import android.net.Uri;

/**
 * Glide model for an attach-sheet grid cell on Q+: "the MediaStore thumbnail of this uri at this
 * size". Handled by {@link RecentMediaThumbLoader} (registered in CallxGlideModule). Same instance
 * shape is used by bind, the RecyclerViewPreloader and the prewarm pool so Glide's cache keys match.
 */
public final class RecentMediaThumb {
    public final Uri uri;
    public final int size;

    public RecentMediaThumb(Uri uri, int size) {
        this.uri = uri;
        this.size = size;
    }

    @Override public boolean equals(Object o) {
        if (this == o) return true;
        if (!(o instanceof RecentMediaThumb)) return false;
        RecentMediaThumb t = (RecentMediaThumb) o;
        return size == t.size && uri.equals(t.uri);
    }

    @Override public int hashCode() { return uri.hashCode() * 31 + size; }

    @Override public String toString() { return "RecentMediaThumb{" + uri + "@" + size + "}"; }
}
