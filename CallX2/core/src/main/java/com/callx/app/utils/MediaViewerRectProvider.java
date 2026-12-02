package com.callx.app.utils;

import android.graphics.Rect;

import androidx.annotation.Nullable;

import java.lang.ref.WeakReference;

/**
 * LIVE CLOSE-TARGET LOOKUP for the chat media viewer.
 * ──────────────────────────────────────────────────────────────────────
 * MediaViewerSourceRect hands the viewer the bubble's on-screen rect as it
 * was at TAP time. That rect goes stale the moment anything moves: the user
 * swipes to a different photo in the gallery, the chat list scrolls, a new
 * message pushes the bubble up, etc. — closing then shrank the photo into the
 * wrong spot (or a spot that no longer holds that bubble).
 *
 * The chat adapter registers itself here while it is attached to its
 * RecyclerView; MediaViewerActivity asks {@link #query} at CLOSE time for the
 * rect of the media that is currently showing (messageId + sub index inside a
 * grouped message) and docks into that instead. A null answer means "that
 * bubble is not on screen" and the viewer does a short fade-out instead of
 * flying to a stale rectangle.
 *
 * Main thread only. Holds a WeakReference, so it never leaks the chat screen.
 */
public final class MediaViewerRectProvider {

    /** Intent extra: opened from a chat bubble, so close should resolve the target live. */
    public static final String EXTRA_LIVE_RECT = "srcRectLive";

    public interface Provider {
        /**
         * @param messageId chat message id that owns the media
         * @param subIndex  index inside a grouped (multi_media) message, 0 for a single media message
         * @return the media slot's current on-screen rect, or null if that bubble is not visible
         */
        @Nullable Rect rectForMedia(@Nullable String messageId, int subIndex);

        /**
         * Scroll the chat list (if needed) so that message's bubble is on screen, so closing the viewer can
         * dock into it instead of fading. Cheap no-op when it is already visible.
         * @return true if the bubble is visible now or a scroll to it was started
         */
        boolean ensureMediaVisible(@Nullable String messageId);

        /**
         * True width/height of that message's photo (the bubble only shows a centre-crop of it), or 0 if unknown.
         * Lets the viewer lay out its frame-1 bubble bitmap with the real aspect instead of the bubble's.
         */
        float aspectForMedia(@Nullable String messageId, int subIndex);
    }

    private static WeakReference<Provider> ref;

    private MediaViewerRectProvider() {}

    public static void register(@Nullable Provider p) {
        ref = (p == null) ? null : new WeakReference<>(p);
    }

    public static void unregister(@Nullable Provider p) {
        WeakReference<Provider> r = ref;
        if (r != null && r.get() == p) ref = null;
    }

    public static boolean hasProvider() {
        WeakReference<Provider> r = ref;
        return r != null && r.get() != null;
    }

    /** Asks the chat list to bring that message into view (see {@link Provider#ensureMediaVisible}). Main thread. */
    public static boolean ensureVisible(@Nullable String messageId) {
        WeakReference<Provider> r = ref;
        Provider p = (r == null) ? null : r.get();
        if (p == null || messageId == null || messageId.isEmpty()) return false;
        try {
            return p.ensureMediaVisible(messageId);
        } catch (Throwable t) {
            return false;
        }
    }

    /** True aspect (w/h) of the message's photo, or 0 if unknown / the chat list is gone. Main thread. */
    public static float queryAspect(@Nullable String messageId, int subIndex) {
        WeakReference<Provider> r = ref;
        Provider p = (r == null) ? null : r.get();
        if (p == null || messageId == null || messageId.isEmpty()) return 0f;
        try {
            return p.aspectForMedia(messageId, subIndex);
        } catch (Throwable t) {
            return 0f;
        }
    }

    /** Live rect for the media currently showing in the viewer, or null if its bubble is off-screen / unknown. */
    @Nullable
    public static Rect query(@Nullable String messageId, int subIndex) {
        WeakReference<Provider> r = ref;
        Provider p = (r == null) ? null : r.get();
        if (p == null || messageId == null || messageId.isEmpty()) return null;
        try {
            return p.rectForMedia(messageId, subIndex);
        } catch (Throwable t) {
            return null;
        }
    }
}
