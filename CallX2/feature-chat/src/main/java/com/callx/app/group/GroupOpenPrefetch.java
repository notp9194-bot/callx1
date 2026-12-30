package com.callx.app.group;

import android.content.Context;
import android.os.SystemClock;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/**
 * v1128: moves the two disk restores of a group open off GroupChatActivity.onCreate's main thread.
 *
 * Before: onCreate ran {@code ChatAvatarBinder.restoreInlineAvatars} (SharedPreferences load + up to 12 avatar
 * file reads + bitmap decode) and {@code GroupMemberSnapshot.restore} (file read + parse) synchronously, on
 * every open, between setContentView and the first message bind.
 *
 * Now: the chat-list / group-list row tap calls {@link #start} (main thread, O(1)); both restores run on the
 * shared background pool while the Activity is still being launched (typically 80-150ms). onCreate then calls
 * {@link #take}, which in the normal case returns an already finished result without waiting. If the pool is
 * slower than that, {@code take} waits at most one frame; on a miss the caller falls back to the old
 * synchronous restore, so a first frame can never lose the v1127 "no rebind after ~600ms" guarantee.
 *
 * Launches that do not go through a row tap (notification, deep link) simply have no entry -> take() == null ->
 * synchronous path, exactly as before.
 */
public final class GroupOpenPrefetch {

    /** A result older than this is not trusted (the user backed out and came back much later). */
    private static final long MAX_AGE_MS = 15_000L;

    static final class Result {
        final Map<String, String> photos;                 // never null
        @Nullable final GroupMemberSnapshot.Data snap;    // null = nothing stored
        Result(Map<String, String> photos, @Nullable GroupMemberSnapshot.Data snap) {
            this.photos = photos; this.snap = snap;
        }
    }

    private static final class Entry {
        final CountDownLatch done = new CountDownLatch(1);
        final long startedAt = SystemClock.uptimeMillis();
        volatile Result result;
    }

    /** groupId -> in-flight/finished restore. Main thread only. */
    private static final Map<String, Entry> PENDING = new HashMap<>();

    private GroupOpenPrefetch() {}

    /** Main thread. Call right when a group row is tapped, before startActivity(). Cheap and idempotent. */
    public static void start(@Nullable Context ctx, @Nullable String groupId) {
        if (ctx == null || groupId == null || groupId.isEmpty()) return;
        final long now = SystemClock.uptimeMillis();
        if (PENDING.size() > 4) {   // a few rows tapped without opening: drop the stale ones
            java.util.Iterator<Map.Entry<String, Entry>> it = PENDING.entrySet().iterator();
            while (it.hasNext()) if (now - it.next().getValue().startedAt > MAX_AGE_MS) it.remove();
        }
        final Entry prev = PENDING.get(groupId);
        if (prev != null && now - prev.startedAt < MAX_AGE_MS) return;   // double tap: already running
        final Entry e = new Entry();
        PENDING.put(groupId, e);
        final Context app = ctx.getApplicationContext();
        final String uid = com.callx.app.utils.FirebaseUtils.getCurrentUid();
        com.callx.app.utils.AppBgExecutor.execute(() -> {
            try {
                android.os.Trace.beginSection("GroupOpen#prefetch");
                try {
                    final Map<String, String> photos =
                            com.callx.app.cache.ChatAvatarBinder.restoreInlineAvatars(app, groupId);
                    final GroupMemberSnapshot.Data snap = GroupMemberSnapshot.restore(app, groupId);
                    e.result = new Result(photos, snap);
                    // The avatars/members result is ready: release the Activity's wait NOW (idempotent) ...
                    e.done.countDown();
                    // v1134: ... then also warm the last-messages snapshot (file read + decrypt + GSON, up to 20
                    // messages) so onCreate's LastMessagesDiskCache.loadIntoMemory() is an in-memory hit instead
                    // of running synchronously on the UI thread. If this is slower than the open, onCreate
                    // simply loads it itself as before (seed is synchronized, so a double load is harmless).
                    if (uid != null && !uid.isEmpty()) {
                        com.callx.app.cache.LastMessagesDiskCache.loadIntoMemory(app, uid, groupId);
                        com.callx.app.cache.ChatAvatarBinder.warmSnapshotCards(app, groupId);
                    }
                } finally {
                    android.os.Trace.endSection();
                }
            } catch (Throwable ignored) {
                // result stays null -> the Activity restores synchronously
            } finally {
                e.done.countDown();
            }
        });
    }

    /**
     * Main thread. Consumes the entry for {@code groupId}. Returns the finished restore, or null when none was
     * started / it did not finish within {@code maxWaitMs} / it failed (caller then restores synchronously).
     */
    @Nullable
    static Result take(@Nullable String groupId, long maxWaitMs) {
        if (groupId == null) return null;
        final Entry e = PENDING.remove(groupId);
        if (e == null) return null;
        if (SystemClock.uptimeMillis() - e.startedAt > MAX_AGE_MS) return null;
        try {
            if (e.done.getCount() > 0 && !e.done.await(maxWaitMs, TimeUnit.MILLISECONDS)) return null;
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
            return null;
        }
        return e.result;
    }
}
