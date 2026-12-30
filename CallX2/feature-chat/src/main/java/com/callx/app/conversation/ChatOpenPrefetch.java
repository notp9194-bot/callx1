package com.callx.app.conversation;

import android.content.Context;

import androidx.annotation.Nullable;

import com.callx.app.cache.ChatAvatarBinder;
import com.callx.app.cache.LastMessagesCache;
import com.callx.app.cache.LastMessagesDiskCache;
import com.callx.app.models.Message;
import com.callx.app.utils.FirebaseUtils;
import com.callx.app.db.AppDatabase;
import com.callx.app.repository.ChatRepository;
import com.callx.app.utils.AppBgExecutor;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * v1242: 1:1 twin of GroupOpenPrefetch. Everything a 1:1 open can prepare off the main thread is started here, from
 * the row tap (main thread, O(1)), while ChatActivity is still being launched (typically 80-150 ms):
 *
 *  1. (runs 2nd) Room hidden-message ids (deleted-for-me) -> LastMessagesCache BEFORE the last-messages snapshot is seeded and
 *     before ChatActivity's early Firebase listener replays anything. Until now they were primed only by onDbReady's
 *     background task, i.e. after the first render, so a replayed hidden message could briefly re-enter the warm list.
 *  2. (runs 3rd) Last-messages snapshot warm (memory -> disk, else Room via ChatRepository) + off-main bind prep of those
 *     messages (ChatActivity.precomputeBindWork).
 *  3. (runs 1st) The partner's HEADER avatar bitmap (the exact url / L2 key ChatActivity's toolbar bind reads synchronously),
 *     so the first frame already has the photo instead of the placeholder + a later Glide hop.
 *
 * Nothing here is ever waited for: ChatActivity.onCreate keeps its own cold paths, so a miss only costs what it
 * cost before. Launches without a row tap (notification, deep link) simply have no prefetch.
 */
public final class ChatOpenPrefetch {

    /** A repeat tap within this window for the same chat is ignored (double tap / bounce back). */
    private static final long DEDUPE_MS = 3_000L;

    /** chatId -> uptime of the last start(). Main thread only (called from row taps). */
    private static final Map<String, Long> LAST_START = new HashMap<>();

    private ChatOpenPrefetch() {}

    /**
     * Main thread. Call right when a 1:1 row (or the avatar-sheet "Message" button) is tapped, before startActivity().
     *
     * @param chatId the 1:1 chat id (FirebaseUtils.getChatId(me, partner)); null/empty = no-op
     * @param thumb  partner thumbUrl as the row has it (may be null/empty)
     * @param photo  partner photoUrl as the row has it (may be null/empty)
     */
    public static void start(@Nullable Context ctx, @Nullable String chatId,
                             @Nullable String thumb, @Nullable String photo) {
        if (ctx == null || chatId == null || chatId.isEmpty()) return;
        final long now = android.os.SystemClock.uptimeMillis();
        final Long prev = LAST_START.get(chatId);
        if (prev != null && now - prev < DEDUPE_MS) return;
        if (LAST_START.size() > 16) LAST_START.clear();
        LAST_START.put(chatId, now);

        final Context app = ctx.getApplicationContext();
        AppBgExecutor.execute(() -> {
            try {
                android.os.Trace.beginSection("ChatOpen#prefetch");
                try {
                    // (1) header avatar bitmap first (no DB needed, so a cold AppDatabase build below cannot delay it):
                    //     hot cache + L2 under the toolbar's key (HIGH: it is on the first frame).
                    ChatAvatarBinder.warmHeader(app, thumb, photo, /*high=*/true);

                    // (2) hidden ids BEFORE the snapshot warm: warmLastMessagesCaches seeds the list only after this is set.
                    //     markHidden merges (never drops what this session already hid); skipped when Room has none.
                    try {
                        List<String> hidden = AppDatabase.getInstance(app).messageDao().getHiddenMessageIds(chatId);
                        if (hidden != null && !hidden.isEmpty()) {
                            LastMessagesCache.getInstance().markHidden(chatId, hidden);
                        }
                    } catch (Throwable ignored) { /* ChatActivity.onDbReady primes them as before */ }

                    // (3) last-messages snapshot. Disk snapshot first (this thread; loadIntoMemory is idempotent, a
                    //     double load with ChatActivity's own is harmless); then the bind prep for those messages
                    //     (StaticLayouts, reply/poll/caption layouts, waveform, media bind caches, day key) - the
                    //     work Room-mapped messages already get off-main but snapshot-restored ones did not, so
                    //     their first bind used to build every layout on the main thread.
                    //     Nothing on disk -> the repository's memory/disk/Room warm (own executor, deduped).
                    final String uid = FirebaseUtils.getCurrentUid();
                    boolean ready = LastMessagesCache.getInstance().has(chatId);
                    if (!ready && uid != null && !uid.isEmpty()) {
                        ready = LastMessagesDiskCache.loadIntoMemory(app, uid, chatId)
                                || LastMessagesCache.getInstance().has(chatId);
                    }
                    if (ready) {
                        com.callx.app.cache.ChatAvatarBinder.warmSnapshotCards(app, chatId);
                        final List<Message> cached = LastMessagesCache.getInstance().get(chatId);
                        if (cached != null) {
                            for (Message m : new java.util.ArrayList<>(cached)) ChatActivity.precomputeBindWork(m);
                        }
                    } else {
                        ChatRepository.getInstance(app).warmLastMessagesCaches(java.util.Collections.singletonList(chatId));
                    }
                } finally {
                    android.os.Trace.endSection();
                }
            } catch (Throwable ignored) {
                // best effort only
            }
        });
    }
}
