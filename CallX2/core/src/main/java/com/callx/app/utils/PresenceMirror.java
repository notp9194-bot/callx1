package com.callx.app.utils;

import android.os.Handler;
import android.os.Looper;

import com.google.firebase.database.DatabaseReference;
import com.google.firebase.database.ServerValue;

import java.util.HashMap;
import java.util.Map;

/**
 * Single publisher for my own presence. One multi-path root update writes users/{uid}/{online,lastSeen} AND the lean
 * userPresence/{uid} mirror in ONE network round trip / ONE rules pass / one server-side fan-out (was 3-4 separate writes).
 *
 *  - dedup: re-publishing the state that is already live is dropped (every Activity onResume/onPause used to write);
 *  - offline debounce (activity switches): onPause -> offline is delayed, the next onResume cancels it, so partners no
 *    longer see online -> offline -> online flicker (and we skip 2 writes + 2 fan-outs per screen change);
 *  - reconnect-safe: reset() lets PresenceManager force a re-publish after the server already ran onDisconnect.
 */
public final class PresenceMirror {
    private PresenceMirror() {}

    private static final long OFFLINE_DEBOUNCE_MS = 1500L;
    private static final Handler H = new Handler(Looper.getMainLooper());

    private static String liveUid;
    private static Boolean liveState;          // last state we published (null = unknown)
    private static Runnable pendingOffline;

    /** Publish now. force = skip the dedup (ghost override, reconnect). */
    public static synchronized void publish(String uid, boolean online, boolean stampLastSeen, boolean force) {
        if (uid == null || uid.isEmpty()) return;
        if (pendingOffline != null) { H.removeCallbacks(pendingOffline); pendingOffline = null; }
        if (!force && uid.equals(liveUid) && liveState != null && liveState == online) return;
        liveUid = uid;
        liveState = online;
        try {
            final DatabaseReference root = FirebaseUtils.db().getReference();
            final Map<String, Object> m = new HashMap<>(4);
            m.put("users/" + uid + "/online", online);
            m.put("userPresence/" + uid + "/online", online);
            if (!online && stampLastSeen) {
                m.put("users/" + uid + "/lastSeen", ServerValue.TIMESTAMP);
                m.put("userPresence/" + uid + "/lastSeen", ServerValue.TIMESTAMP);
            }
            root.updateChildren(m);
        } catch (Exception ignored) {}
    }

    /** Per-Activity lifecycle path: online immediately (cancels a pending offline), offline after a short debounce. */
    public static synchronized void publishLifecycle(final String uid, boolean online) {
        if (uid == null || uid.isEmpty()) return;
        if (online) {
            publish(uid, true, false, false);
            return;
        }
        if (pendingOffline != null) H.removeCallbacks(pendingOffline);
        pendingOffline = () -> publish(uid, false, true, false);
        H.postDelayed(pendingOffline, OFFLINE_DEBOUNCE_MS);
    }

    /** Forget what is live (connection dropped -> server may have run onDisconnect). */
    public static synchronized void reset() { liveState = null; }

    public static void setPrivacy(String uid, String key, Object value) {
        if (uid == null || uid.isEmpty()) return;
        final String k;
        switch (key) {
            case "ghost": k = "ghost"; break;
            case "incognito": k = "incognito"; break;
            case "lastSeenVisibility": k = "lsv"; break;
            default: return;
        }
        try { FirebaseUtils.getPresenceRef(uid).child(k).setValue(value); } catch (Exception ignored) {}
    }
}
