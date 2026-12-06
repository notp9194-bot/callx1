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
                // v1070: legacy fallback (partner on an old app version without the userPresence mirror) no longer
                // downloads + re-parses the WHOLE users/{uid} node on every unrelated profile change: it listens to
                // just the 5 leaf fields, each shared + grace-warm through ChatPresenceRepo. The callback fires once
                // all 5 first values have arrived (no half-filled flash), then on every field change.
                final Object[] v = new Object[5];      // online, lastSeen, ghost, incognito, lsv
                final boolean[] got = new boolean[5];
                final Runnable[] subs = new Runnable[5];
                final com.google.firebase.database.DatabaseReference u = FirebaseUtils.getUserRef(uid);
                final String[] paths = {"online", "lastSeen", "privacy/ghost", "privacy/incognito", "privacy/lastSeenVisibility"};
                for (int i = 0; i < 5; i++) {
                    final int idx = i;
                    subs[i] = ChatPresenceRepo.get().observe("status:" + paths[i] + ":" + uid, u.child(paths[i]), snap -> {
                        if (state[0] || state[1]) return;
                        switch (idx) {
                            case 0: case 2: case 3: v[idx] = snap.getValue(Boolean.class); break;
                            case 1: v[idx] = snap.getValue(Long.class); break;
                            default: v[idx] = snap.getValue(String.class);
                        }
                        got[idx] = true;
                        for (boolean g : got) if (!g) return;
                        cb.onPresence((Boolean) v[0], (Long) v[1], (Boolean) v[2], (Boolean) v[3], (String) v[4]);
                    });
                }
                legacy[0] = () -> { for (Runnable r : subs) if (r != null) r.run(); };
            }
        });
        return () -> {
            state[0] = true;
            lean.run();
            if (legacy[0] != null) { legacy[0].run(); legacy[0] = null; }
        };
    }
}
