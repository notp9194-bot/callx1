package com.callx.app.utils;

import android.content.Context;

import androidx.annotation.Nullable;
import androidx.room.InvalidationTracker;

import com.callx.app.db.AppDatabase;
import com.callx.app.db.ChatMediaFreshness;
import com.callx.app.db.ChatMediaRow;
import com.callx.app.db.dao.MessageDao;

import java.util.List;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * PERF — zero-hop gallery open.
 * ──────────────────────────────────────────────────────────────────────
 * Tap → viewer used to go UI thread → single-thread executor → Room
 * COUNT/MAX probe (+ full row fetch on a cold cache) → back to the UI
 * thread → startActivity(). That DB hop sat in front of every open
 * animation.
 *
 * This keeps the active chat's gallery cache (see ChatMediaGalleryBuilder)
 * continuously verified in the background: a Room InvalidationTracker
 * observer on the messages table flips {@code clean} to false, a debounced
 * background pass re-checks the same COUNT/MAX freshness the tap path used
 * to run (and rebuilds only if it really changed), then flips {@code clean}
 * back to true. While clean, {@link #tryFast} answers a tap straight from
 * memory on the UI thread — no executor hop, no DB. Dirty / cold / other
 * chat → returns null and the caller uses the old (still correct) async
 * path, so correctness is unchanged.
 */
public final class ChatMediaGalleryWarmer {

    private ChatMediaGalleryWarmer() {}

    private static final long DEBOUNCE_MS = 250L;

    private static final ScheduledExecutorService EXEC =
            Executors.newSingleThreadScheduledExecutor();
    private static final AtomicInteger INVALIDATION_VERSION = new AtomicInteger();

    private static final Object LOCK = new Object();
    @Nullable private static String chatId;
    @Nullable private static AppDatabase db;
    @Nullable private static InvalidationTracker.Observer observer;
    @Nullable private static ScheduledFuture<?> pending;
    private static volatile boolean clean = false;
    private static volatile String cleanChatId = null;

    /** Start (or keep) tracking {@code id}. Cheap when already tracking it. Any thread. */
    public static void ensure(@Nullable Context ctx, @Nullable String id) {
        if (ctx == null || id == null || id.isEmpty()) return;
        synchronized (LOCK) {
            if (id.equals(chatId) && observer != null) return;
            stopLocked();
            try {
                final AppDatabase database = AppDatabase.getInstance(ctx.getApplicationContext());
                final String tracked = id;
                InvalidationTracker.Observer obs = new InvalidationTracker.Observer("messages") {
                    @Override public void onInvalidated(java.util.Set<String> tables) {
                        INVALIDATION_VERSION.incrementAndGet();
                        clean = false;
                        schedule(tracked);
                    }
                };
                database.getInvalidationTracker().addObserver(obs);
                db = database;
                observer = obs;
                chatId = id;
                clean = false;
                cleanChatId = null;
            } catch (Throwable t) {
                // No tracker → no fast path; the async tap path still works.
                db = null; observer = null; chatId = null; clean = false; cleanChatId = null;
                return;
            }
        }
        schedule(id);
    }

    /** Stop tracking (chat screen detached). */
    public static void stop() {
        synchronized (LOCK) { stopLocked(); }
    }

    private static void stopLocked() {
        try {
            if (db != null && observer != null) db.getInvalidationTracker().removeObserver(observer);
        } catch (Throwable ignored) { }
        if (pending != null) { pending.cancel(false); pending = null; }
        db = null; observer = null; chatId = null;
        clean = false; cleanChatId = null;
    }

    private static void schedule(final String id) {
        synchronized (LOCK) {
            if (pending != null) pending.cancel(false);
            pending = EXEC.schedule(() -> refresh(id), DEBOUNCE_MS, TimeUnit.MILLISECONDS);
        }
    }

    private static void refresh(final String id) {
        final AppDatabase database;
        synchronized (LOCK) {
            if (!id.equals(chatId) || db == null) return;
            database = db;
        }
        final int versionBefore = INVALIDATION_VERSION.get();
        try {
            MessageDao dao = database.messageDao();
            ChatMediaFreshness freshness = dao.getChatMediaFreshness(id);
            if (ChatMediaGalleryBuilder.peek(id, freshness, null, -1) == null) {
                List<ChatMediaRow> rows = dao.getChatMediaRows(id);
                ChatMediaGalleryBuilder.resolve(id, rows, freshness, null, -1);
            }
            // Only trust the result if nothing changed while we were checking.
            if (versionBefore == INVALIDATION_VERSION.get()) {
                synchronized (LOCK) {
                    if (id.equals(chatId)) { cleanChatId = id; clean = true; }
                }
            }
        } catch (Throwable ignored) {
            clean = false;
        }
    }

    /**
     * UI-thread-safe: the tapped item's gallery Result straight from memory, or null when the
     * cache is not currently verified fresh (caller falls back to the async DB path).
     */
    @Nullable
    public static ChatMediaGalleryBuilder.Result tryFast(@Nullable String id, @Nullable String messageId, int subIndex) {
        if (id == null || messageId == null || !clean || !id.equals(cleanChatId)) return null;
        ChatMediaGalleryBuilder.Result r = ChatMediaGalleryBuilder.peekUnchecked(id, messageId, subIndex);
        return (r != null && r.startIndex >= 0) ? r : null;
    }
}
