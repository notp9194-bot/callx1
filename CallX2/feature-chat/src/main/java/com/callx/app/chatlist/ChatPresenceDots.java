package com.callx.app.chatlist;

import com.callx.app.chatlist.canvas.ChatRowAvatarView;
import com.callx.app.utils.PartnerPresence;

import java.util.Iterator;
import java.util.LinkedHashMap;

/**
 * Online dots for the chat list (UI thread only). One subscription per contact, kept while it is among the
 * {@link #MAX} most recently used, so scrolling back and forth does not subscribe/unsubscribe again.
 * A bind is a map lookup; a presence change redraws only that avatar, and only if the value flipped.
 */
final class ChatPresenceDots {
    private static final int MAX = 40;

    private static final class Entry {
        boolean online;
        Runnable unsub;
        ChatRowAvatarView view;   // row currently showing this contact, or null
    }

    private final LinkedHashMap<String, Entry> entries = new LinkedHashMap<>(64, 0.75f, true);

    /** Row (re)bound from oldUid to uid: shows the last known value, never subscribes. */
    void bind(ChatRowAvatarView view, String oldUid, String uid) {
        release(view, oldUid);
        final Entry e = uid == null ? null : entries.get(uid);
        if (e != null) e.view = view;
        view.setOnline(e != null && e.online);
    }

    void release(ChatRowAvatarView view, String uid) {
        final Entry e = uid == null ? null : entries.get(uid);
        if (e != null && e.view == view) e.view = null;
    }

    /** Last known value only; never subscribes. */
    boolean isOnline(String uid) {
        final Entry e = uid == null ? null : entries.get(uid);
        return e != null && e.online;
    }

    /** Called after scrolling settles. No-op when this contact is already subscribed. */
    void watch(ChatRowAvatarView view, String uid) {
        if (uid == null) return;
        Entry e = entries.get(uid);
        if (e == null) {
            e = new Entry();
            entries.put(uid, e);
        }
        e.view = view;
        view.setOnline(e.online);
        if (e.unsub == null) subscribe(uid, e);
        trim();
    }

    private void subscribe(String uid, Entry e) {
        e.unsub = PartnerPresence.observe(uid, (online, lastSeen, ghost, incognito, visibility) -> {
            final boolean show = Boolean.TRUE.equals(online)
                    && !Boolean.TRUE.equals(ghost) && !Boolean.TRUE.equals(incognito);
            if (show == e.online) return;
            e.online = show;
            if (e.view != null) e.view.setOnline(show);
        });
    }

    private void trim() {
        final Iterator<Entry> it = entries.values().iterator();
        while (entries.size() > MAX && it.hasNext()) {
            final Entry e = it.next();
            if (e.view != null) continue;
            if (e.unsub != null) e.unsub.run();
            it.remove();
        }
    }

    /** Screen not visible: drop every network listener, keep rows and last values. */
    void pause() {
        for (Entry e : entries.values()) {
            if (e.unsub != null) { e.unsub.run(); e.unsub = null; }
        }
    }

    /** View hierarchy gone: also forget the row views so they can be collected. */
    void destroy() {
        pause();
        for (Entry e : entries.values()) e.view = null;
    }

    /** Screen visible again: resubscribe only the contacts that have a row. */
    void resume() {
        for (java.util.Map.Entry<String, Entry> m : entries.entrySet()) {
            final Entry e = m.getValue();
            if (e.view != null && e.unsub == null) subscribe(m.getKey(), e);
        }
    }
}
