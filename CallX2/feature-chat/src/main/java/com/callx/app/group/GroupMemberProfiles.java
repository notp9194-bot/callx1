package com.callx.app.group;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.collection.LruCache;

import com.callx.app.utils.FirebaseUtils;
import com.google.firebase.database.DataSnapshot;
import com.google.firebase.database.DatabaseError;
import com.google.firebase.database.ValueEventListener;

import java.util.Collection;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Process-wide cache of member profile bits (photo / thumb / avatarVersion / name) for group screens.
 *
 * Why: groups/{id}/members/{uid} only stores {name, role, addedAt} — it never carried a photo, so any screen
 * reading photos from there (Message info) showed placeholders. The photo lives on users/{uid}. This resolves
 * those once, keeps them in an LRU, and only fetches the uids that are missing — a second open of the same
 * screen (or another group with the same people) is served with zero network.
 *
 * All callbacks arrive on the main thread (Firebase listeners).
 */
final class GroupMemberProfiles {

    static final class P {
        final String photo, thumb, name;
        final long avatarVersion;
        P(String photo, String thumb, long avatarVersion, String name) {
            this.photo = photo; this.thumb = thumb; this.avatarVersion = avatarVersion; this.name = name;
        }
        /** Small thumb preferred for list rows, full photo as fallback. */
        @Nullable String rowUrl() {
            if (thumb != null && !thumb.isEmpty()) return thumb;
            return photo != null && !photo.isEmpty() ? photo : null;
        }
    }

    private static final LruCache<String, P> CACHE = new LruCache<>(400);
    private static final P NONE = new P(null, null, 0L, null);

    private GroupMemberProfiles() {}

    @Nullable static P get(@Nullable String uid) {
        return uid == null ? null : CACHE.get(uid);
    }

    /** Fetches only the uids not cached yet (in parallel), then runs {@code done} once. */
    static void resolve(@NonNull Collection<String> uids, @NonNull Runnable done) {
        final java.util.List<String> missing = new java.util.ArrayList<>();
        for (String uid : uids) if (uid != null && CACHE.get(uid) == null) missing.add(uid);
        if (missing.isEmpty()) { done.run(); return; }

        final AtomicInteger left = new AtomicInteger(missing.size());
        for (final String uid : missing) {
            FirebaseUtils.getUserRef(uid).addListenerForSingleValueEvent(new ValueEventListener() {
                @Override public void onDataChange(@NonNull DataSnapshot s) {
                    if (s.exists()) {
                        final Long v = s.child("avatarVersion").getValue(Long.class);
                        CACHE.put(uid, new P(s.child("photoUrl").getValue(String.class),
                                s.child("thumbUrl").getValue(String.class), v != null ? v : 0L,
                                s.child("name").getValue(String.class)));
                    } else {
                        CACHE.put(uid, NONE);
                    }
                    if (left.decrementAndGet() == 0) done.run();
                }
                @Override public void onCancelled(@NonNull DatabaseError e) {
                    if (left.decrementAndGet() == 0) done.run();
                }
            });
        }
    }
}
