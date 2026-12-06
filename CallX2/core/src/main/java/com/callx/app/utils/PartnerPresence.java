package com.callx.app.utils;

import androidx.annotation.NonNull;

import com.google.firebase.database.DataSnapshot;

/**
 * Partner presence for the chat header. Listens to the tiny userPresence/{uid} mirror (shared + kept warm through
 * ChatPresenceRepo). Partners who have not written the mirror yet (older app versions) transparently fall back to
 * the legacy full users/{uid} listener, which is detached again as soon as the mirror becomes usable.
 */
public final class PartnerPresence {
    private PartnerPresence() {}

    public interface Callback {
        void onPresence(Boolean online, Long lastSeen, Boolean ghost, Boolean incognito, String lastSeenVis);
    }

    public static Runnable observe(@NonNull String uid, @NonNull Callback cb) {
        final Runnable[] legacy = new Runnable[1];
        final boolean[] state = new boolean[2];   // [0] closed, [1] lean mirror usable
        final Runnable lean = ChatPresenceRepo.get().observe("pres:" + uid, FirebaseUtils.getPresenceRef(uid), s -> {
            if (state[0]) return;
            final Boolean online = s.child("online").getValue(Boolean.class);
            final boolean usable = s.exists() && (s.hasChild("lastSeen") || Boolean.TRUE.equals(online));
            state[1] = usable;
            if (usable) {
                if (legacy[0] != null) { legacy[0].run(); legacy[0] = null; }
                cb.onPresence(online, s.child("lastSeen").getValue(Long.class),
                        s.child("ghost").getValue(Boolean.class), s.child("incognito").getValue(Boolean.class),
                        s.child("lsv").getValue(String.class));
            } else if (legacy[0] == null) {
                legacy[0] = ChatPresenceRepo.get().observe("status:" + uid, FirebaseUtils.getUserRef(uid), u -> {
                    if (state[0] || state[1]) return;
                    DataSnapshot p = u.child("privacy");
                    cb.onPresence(u.child("online").getValue(Boolean.class), u.child("lastSeen").getValue(Long.class),
                            p.child("ghost").getValue(Boolean.class), p.child("incognito").getValue(Boolean.class),
                            p.child("lastSeenVisibility").getValue(String.class));
                });
            }
        });
        return () -> {
            state[0] = true;
            lean.run();
            if (legacy[0] != null) { legacy[0].run(); legacy[0] = null; }
        };
    }
}
