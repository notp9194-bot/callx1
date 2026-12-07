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
        /** v1125: when this entry was fetched/seeded (System.currentTimeMillis); drives {@link #isFresh}. */
        final long at;
        P(String photo, String thumb, long avatarVersion, String name) {
            this(photo, thumb, avatarVersion, name, System.currentTimeMillis());
        }
        P(String photo, String thumb, long avatarVersion, String name, long at) {
            this.photo = photo; this.thumb = thumb; this.avatarVersion = avatarVersion; this.name = name; this.at = at;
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

    // ── v1125: persistence + freshness ──────────────────────────────────────────────────────────────────────────────
    // The cache used to live only for the process AND the chat screen re-read users/{uid} for EVERY member on every
    // open (its own per-instance "already fetched" set). Now: loaded once per process from SharedPreferences (bg),
    // a fresh entry needs no read at all, a stale one is shown immediately and refreshed in the background.
    private static final long FRESH_MS = 6L * 60 * 60 * 1000;
    private static final String PREFS = "group_member_profiles", KEY = "v1";
    private static final char SEP_F = '\u0001', SEP_E = '\u0002';
    private static volatile boolean sLoaded;
    private static final android.os.Handler MAIN = new android.os.Handler(android.os.Looper.getMainLooper());
    private static boolean sSavePending;

    /** Idempotent; reads the persisted profiles on a background thread (entries land in the LRU as they parse). */
    static void init(@NonNull final android.content.Context ctx) {
        if (sLoaded) return;
        sLoaded = true;
        final android.content.Context app = ctx.getApplicationContext();
        com.callx.app.utils.AppBgExecutor.execute(() -> {
            try {
                final String rec = app.getSharedPreferences(PREFS, android.content.Context.MODE_PRIVATE).getString(KEY, null);
                if (rec == null || rec.isEmpty()) return;
                for (String e : rec.split(String.valueOf(SEP_E))) {
                    final String[] f = e.split(String.valueOf(SEP_F), -1);
                    if (f.length < 6 || f[0].isEmpty() || CACHE.get(f[0]) != null) continue;
                    CACHE.put(f[0], new P(nz(f[1]), nz(f[2]), Long.parseLong(f[3]), nz(f[4]), Long.parseLong(f[5])));
                }
            } catch (Throwable ignored) { }
        });
    }

    private static String nz(String s) { return s == null || s.isEmpty() ? null : s; }

    /** Debounced (2s) background write of the whole LRU — one string, one apply(), however many profiles arrived. */
    private static void persistSoon(final android.content.Context ctx) {
        if (ctx == null) return;
        final android.content.Context app = ctx.getApplicationContext();
        synchronized (MAIN) {
            if (sSavePending) return;
            sSavePending = true;
        }
        MAIN.postDelayed(() -> {
            synchronized (MAIN) { sSavePending = false; }
            com.callx.app.utils.AppBgExecutor.execute(() -> {
                try {
                    final StringBuilder sb = new StringBuilder(4096);
                    for (java.util.Map.Entry<String, P> en : CACHE.snapshot().entrySet()) {
                        final P p = en.getValue();
                        if (p == NONE || p.name == null && p.photo == null && p.thumb == null) continue;
                        if (sb.length() > 0) sb.append(SEP_E);
                        sb.append(en.getKey()).append(SEP_F).append(p.photo == null ? "" : p.photo)
                          .append(SEP_F).append(p.thumb == null ? "" : p.thumb).append(SEP_F).append(p.avatarVersion)
                          .append(SEP_F).append(p.name == null ? "" : p.name).append(SEP_F).append(p.at);
                    }
                    app.getSharedPreferences(PREFS, android.content.Context.MODE_PRIVATE).edit()
                            .putString(KEY, sb.toString()).apply();
                } catch (Throwable ignored) { }
            });
        }, 2000L);
    }

    static boolean isFresh(@Nullable P p) {
        return p != null && System.currentTimeMillis() - p.at < FRESH_MS;
    }

    /** Stores a profile fetched by someone else (the chat screen's own users/{uid} read). */
    static void put(@Nullable android.content.Context ctx, @NonNull String uid, @NonNull P p) {
        CACHE.put(uid, p);
        persistSoon(ctx);
    }

    @Nullable static P get(@Nullable String uid) {
        return uid == null ? null : CACHE.get(uid);
    }

    /** avatarVersion for the row-tier URL (0 when the profile is not resolved yet). */
    static long versionOf(@Nullable String uid) {
        final P p = get(uid);
        return p != null ? p.avatarVersion : 0L;
    }

    /**
     * v1124: seed from the group chat screen's LIVE maps (same data the bubble avatars / mentions already use) so the
     * Seen-by screen paints names + avatars on its first frame. Only complete entries are seeded (real name AND
     * photo) and never over an already-resolved profile; everything else still goes through {@link #resolve}, which
     * then reads users/{uid} for the missing uids only.
     */
    static void seed(@Nullable java.util.Map<String, String> names, @Nullable java.util.Map<String, String> photos) {
        if (names == null || photos == null) return;
        for (java.util.Map.Entry<String, String> e : photos.entrySet()) {
            final String uid = e.getKey(), photo = e.getValue();
            if (uid == null || photo == null || photo.isEmpty() || CACHE.get(uid) != null) continue;
            final String name = names.get(uid);
            if (name == null || name.isEmpty() || "Member".equals(name)) continue;
            CACHE.put(uid, new P(photo, null, 0L, name));
        }
    }

    /** Fetches only the uids not cached yet (in parallel), then runs {@code done} once. */
    static void resolve(@Nullable final android.content.Context ctx, @NonNull Collection<String> uids, @NonNull Runnable done) {
        if (ctx != null) init(ctx);
        final java.util.List<String> missing = new java.util.ArrayList<>();
        for (String uid : uids) if (uid != null && !isFresh(CACHE.get(uid))) missing.add(uid);   // v1125: stale = refetch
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
                    if (left.decrementAndGet() == 0) { if (ctx != null) persistSoon(ctx); done.run(); }
                }
                @Override public void onCancelled(@NonNull DatabaseError e) {
                    if (left.decrementAndGet() == 0) done.run();
                }
            });
        }
    }
}
