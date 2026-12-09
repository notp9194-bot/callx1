package com.callx.app.repository;

import android.content.Context;
import android.util.Log;

import androidx.lifecycle.LiveData;
import androidx.lifecycle.MutableLiveData;

import com.callx.app.cache.CacheManager;
import com.callx.app.cache.LastMessagesCache;
import com.callx.app.cache.LastMessagesDiskCache;
import com.callx.app.db.AppDatabase;
import com.callx.app.db.entity.MessageEntity;
import com.callx.app.db.paging.MessageCursor;
import com.callx.app.db.entity.UserEntity;
import com.callx.app.models.Message;
import com.callx.app.models.User;
import com.callx.app.utils.Constants;
import com.google.firebase.database.DataSnapshot;
import com.google.firebase.database.DatabaseError;
import com.google.firebase.database.FirebaseDatabase;
import com.google.firebase.database.Query;
import com.google.firebase.database.ValueEventListener;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;

/**
 * ChatRepository — Offline-First + Predictive + Delta Sync.
 *
 * Strategy:
 *   1. Serve from local cache immediately (zero latency for UI)
 *   2. Fetch delta from Firebase (only new messages since last sync)
 *   3. Merge & save — LiveData auto-updates the UI
 */
public class ChatRepository {

    private static final String TAG      = "ChatRepository";
    private static final int    PAGE_SIZE = 50;

    /** See {@link #pruneOldMessagesIfOverHardCap} class doc. */
    public static final int LOCAL_MESSAGE_HARD_CAP = 20_000;

    // ULTRA-OPT: how far under the hard cap a chat needs to have last
    // measured before pruneOldMessagesIfOverHardCap() will trust that
    // number and skip the DB COUNT(*) entirely on the next chat open. See
    // that method's doc for the full reasoning — kept as a named constant
    // since it directly trades off "how stale can the cached count be
    // before we double-check" against "how many chat-opens does the query
    // actually get skipped for".
    private static final int PRUNE_RECHECK_MARGIN   = 2_000;
    private static final String PRUNE_CHECK_PREFS   = "chat_prune_check_state";

    private static ChatRepository sInstance;

    private final CacheManager   mCache;
    private final AppDatabase    mDb;
    private final ExecutorService mExecutor;
    private final FirebaseDatabase mFirebase;
    private final Context mAppContext;
    // One network delta request per chat at a time, regardless of whether it
    // was requested by Room observation, preload, network recovery, or
    // WorkManager. The realtime chat listener remains the live-update path.
    private final ConcurrentHashMap<String, Boolean> mSyncInFlight = new ConcurrentHashMap<>();
    /** Max catch-up pages per open (PAGE_SIZE each); anything beyond continues on the next sync. */
    private static final int MAX_DELTA_PASSES = 20;
    /** Newest messages re-checked for edits/deletes/reactions/ticks that happened while the chat was closed. */
    private static final int REFRESH_WINDOW = 100;
    private static final long REFRESH_MIN_INTERVAL_MS = 10L * 60L * 1000L;
    private final ConcurrentHashMap<String, Long> mLastWindowRefreshAt = new ConcurrentHashMap<>();

    private ChatRepository(Context ctx) {
        mCache      = CacheManager.getInstance(ctx);
        mDb         = AppDatabase.getInstance(ctx);
        mExecutor   = Executors.newFixedThreadPool(4);
        mFirebase   = FirebaseDatabase.getInstance(Constants.DB_URL);
        mAppContext = ctx.getApplicationContext();
    }

    public static synchronized ChatRepository getInstance(Context ctx) {
        if (sInstance == null) sInstance = new ChatRepository(ctx.getApplicationContext());
        return sInstance;
    }

    // ─────────────────────────────────────────────────────────────
    // MESSAGES — offline-first LiveData
    // ─────────────────────────────────────────────────────────────

    /**
     * Returns LiveData backed by Room DB (instant cached UI).
     * Then triggers a background delta sync from Firebase.
     */
    public LiveData<List<MessageEntity>> getMessages(String chatId) {
        // Trigger background delta sync silently
        syncMessagesDelta(chatId);
        // Return Room LiveData — UI auto-updates when DB changes
        return mDb.messageDao().getMessages(chatId);
    }

    /**
     * Delta sync: only fetch messages newer than the last cached timestamp.
     * Reduces Firebase reads by 90%+ on repeat opens.
     */
    /**
     * PERF FIX: warms the in-memory LastMessagesCache straight from Room —
     * pure local disk read, no network wait — so that by the time the user
     * actually taps this chat, ChatActivity.onCreate()'s warmCacheHit fast
     * path has real data ready and renders on the very first frame.
     *
     * This closes the gap where preload only wrote into Room (via
     * syncMessagesDelta) but never touched LastMessagesCache, so the
     * "instant render" path only ever fired on a chat's 2nd+ open within
     * the same ChatActivity lifecycle — never on the very first tap, which
     * is what the user actually experiences as "1 sec delay every time."
     *
     * Safe to call as often as needed — cheap indexed query, background
     * thread only, never touches the UI thread.
     */
    public void warmLastMessagesCache(String chatId) {
        primeChatFromRoom(chatId, null);
    }

    /**
     * Warms visible/near-visible chat rows while the user scrolls the chat
     * list. Disk snapshots win first, then Room is queried only when neither
     * memory nor disk already has the chat. Requests are coalesced per chat.
     */
    public void warmLastMessagesCaches(List<String> chatIds) {
        if (chatIds == null || chatIds.isEmpty()) return;
        final String accountUid = com.callx.app.utils.FirebaseUtils.getCurrentUid();
        if (accountUid == null || accountUid.isEmpty()) return;
        for (String chatId : chatIds) {
            if (chatId == null || chatId.isEmpty()
                    || LastMessagesCache.getInstance().has(chatId)
                    || mSyncInFlight.putIfAbsent("warm:" + chatId, Boolean.TRUE) != null) {
                continue;
            }
            mExecutor.execute(() -> {
                try {
                    // v1242: deleted-for-me ids go in BEFORE the snapshot is seeded (merge, never replaces), so a
                    // scroll-warmed chat has the resurrection guard too, not only the tapped one (ChatOpenPrefetch).
                    // One small indexed query per chat that is not warm yet; empty for groups.
                    try {
                        List<String> hid = mDb.messageDao().getHiddenMessageIds(chatId);
                        if (hid != null && !hid.isEmpty()) LastMessagesCache.getInstance().markHidden(chatId, hid);
                    } catch (Throwable ignored) { /* best effort */ }
                    if (LastMessagesDiskCache.loadIntoMemory(mAppContext, accountUid, chatId)
                            || LastMessagesCache.getInstance().has(chatId)) {
                        return;
                    }
                    List<MessageEntity> entities = mDb.messageDao().getLastMessagesAsc(chatId, 20);
                    List<Message> models = new ArrayList<>(entities.size());
                    for (MessageEntity e : entities) {
                        Message m = com.callx.app.utils.MessageEntityMapper.toModel(e);
                        if (m != null) models.add(m);
                    }
                    if (!models.isEmpty()) {
                        LastMessagesCache.getInstance().seed(chatId, models);
                        LastMessagesDiskCache.saveAsync(
                                mAppContext, accountUid, chatId, models);
                    }
                } finally {
                    mSyncInFlight.remove("warm:" + chatId);
                }
            });
        }
    }

    /**
     * Same Room read as warmLastMessagesCache(), but with a completion
     * callback delivered on the main thread — used by chat-list tap
     * handlers to navigate into ChatActivity only once local data is
     * actually ready (WhatsApp-style: local disk read completes, THEN
     * the screen opens with content already in it), instead of opening a
     * blank screen and racing Paging/Firebase to fill it in afterward.
     *
     * `callback` fires exactly once, always on the main thread:
     *   - as soon as the Room read completes (typically a few ms — it's an
     *     indexed, LIMIT-20 query against local disk, no network involved), or
     *   - immediately if this chat's cache is already warm (skips the read).
     *
     * There is deliberately no artificial delay here (no Thread.sleep, no
     * postDelayed) — the callback fires the moment real data is available,
     * never before and never "padded" to feel slower. Callers should still
     * apply their own short safety cap (see ChatListAdapter.openChat) in
     * case a device's disk I/O is unusually slow, so a tap never feels stuck.
     */
    public void primeChatFromRoom(String chatId, @androidx.annotation.Nullable Runnable callback) {
        if (chatId == null) {
            if (callback != null) callback.run();
            return;
        }
        if (com.callx.app.cache.LastMessagesCache.getInstance().has(chatId)) {
            // Already warm from a previous open this session — nothing to wait for.
            if (callback != null) callback.run();
            return;
        }
        String accountUid = com.callx.app.utils.FirebaseUtils.getCurrentUid();
        mExecutor.execute(() -> {
            // Disk read + decrypt must stay off the main thread.
            if (LastMessagesDiskCache.loadIntoMemory(mAppContext, accountUid, chatId)) {
                if (callback != null) {
                    new android.os.Handler(android.os.Looper.getMainLooper()).post(callback);
                }
                return;
            }
            java.util.List<MessageEntity> entities = mDb.messageDao().getLastMessagesAsc(chatId, 20);
            java.util.List<Message> models = new ArrayList<>(entities.size());
            for (MessageEntity e : entities) {
                Message m = com.callx.app.utils.MessageEntityMapper.toModel(e);
                if (m != null) models.add(m);
            }
            if (!models.isEmpty()) {
                com.callx.app.cache.LastMessagesCache.getInstance().seed(chatId, models);
                LastMessagesDiskCache.saveAsync(mAppContext, accountUid, chatId, models);
            }
            if (callback != null) {
                new android.os.Handler(android.os.Looper.getMainLooper()).post(callback);
            }
        });
    }

    public void syncMessagesDelta(String chatId) {
        if (chatId == null || chatId.isEmpty()) return;
        if (mSyncInFlight.putIfAbsent(chatId, Boolean.TRUE) != null) {
            Log.d(TAG, "Delta sync already in flight — coalescing chatId=" + chatId);
            return;
        }
        runDeltaPass(chatId, 0);
    }

    /**
     * One delta page. When the page is full (PAGE_SIZE rows) the cursor advanced and more rows may be
     * waiting, so the next page is requested right away instead of leaving a hole between the old
     * cursor and the live listener's newest rows until some later sync. mSyncInFlight stays set for the
     * whole catch-up; the recent-window refresh runs once it finishes.
     */
    private void runDeltaPass(final String chatId, final int pass) {
        mExecutor.execute(() -> {
            // TraceSectionMetric("ChatRepo#syncDelta") — full Firebase delta sync
            // wall time per chat open (background thread). Measures network +
            // Room insert. If > 2s consistently → consider WebSocket or push-triggered
            // sync instead of open-triggered pull.
            MessageCursor cursor = mCache.getLastSyncCursor(chatId);
            Log.d(TAG, "Delta sync chatId=" + chatId + " since=" + cursor);

            // FIX: startAfter(null, "timestamp") is invalid Firebase syntax when lastTs==0.
            // When no prior sync: use limitToLast to get the most recent PAGE_SIZE messages.
            // When delta sync: use startAfter((double)lastTs) which is the correct overload.
            Query query;
            // PERF FIX v8: Firebase path was WRONG ("chats/{id}/messages").
            // Correct path matches ChatActivity: "messages/{chatId}"
            // Old wrong path = Room always empty = 3-4s load on every open.
            // TraceSectionMetric("ChatRepo#syncDelta") — synchronous query-build cost
            // on the executor thread (Trace sections are thread-local; we only wrap
            // the synchronous portion here; the async Firebase round-trip is tracked
            // separately via DB#insertMessages in the onDataChange callback).
            android.os.Trace.beginSection("ChatRepo#syncDelta");
            try {
                if (cursor == null) {
                    query = mFirebase.getReference("messages")
                        .child(chatId)
                        .orderByChild("timestamp")
                        .limitToLast(PAGE_SIZE);
                } else if (cursor.hasSeq()) {
                    // GAP FIX (#1 — true server cursor): once this chat has a
                    // server-assigned seq to anchor on, prefer it outright —
                    // startAt(seq) on the "seq" index is a genuine ack-style
                    // cursor (see Message#seq), not a client-derived keyset
                    // approximation. inclusive startAt is fine here the same
                    // way it is for the timestamp path below: the isAfter()
                    // check in onDataChange still filters out the boundary
                    // row itself using seq comparison.
                    query = mFirebase.getReference("messages")
                        .child(chatId)
                        .orderByChild("seq")
                        .startAt((double) cursor.seq)
                        .limitToFirst(PAGE_SIZE);
                } else {
                    query = mFirebase.getReference("messages")
                        .child(chatId)
                        .orderByChild("timestamp")
                        // Inclusive start + client-side id filtering is the
                        // RTDB equivalent of a (timestamp, id) keyset cursor.
                        // limitToFirst catches up oldest-first instead of
                        // jumping over a burst larger than PAGE_SIZE.
                        .startAt((double) cursor.timestamp)
                        .limitToFirst(PAGE_SIZE);
                }
            } finally {
                android.os.Trace.endSection();
            }

            final boolean seqAnchored = cursor != null && cursor.hasSeq();
            // LIVE-DELIVERY FIX: the seq query above can never see messages the
            // server hasn't stamped with a seq yet (null sorts outside startAt(n)).
            // Pull that seq-less tail by timestamp once per sync so nothing is
            // left waiting for the server poll.
            if (seqAnchored && pass == 0) syncSeqlessTail(chatId, cursor);

            query.addListenerForSingleValueEvent(new ValueEventListener() {
                @Override
                public void onDataChange(DataSnapshot snapshot) {
                    final int batchSize = (int) snapshot.getChildrenCount();
                    final MessageCursor startCursor = cursor;
                    List<MessageEntity> newMessages = new ArrayList<>();
                    long maxTimestamp = Long.MIN_VALUE;
                    String maxId = null;
                    Long maxSeq = null;
                    for (DataSnapshot child : snapshot.getChildren()) {
                        Message m = child.getValue(Message.class);
                        if (m == null) continue;
                        if (m.id == null) m.id = child.getKey();
                        if (m.id == null || m.timestamp == null) continue;

                        boolean isNew = seqAnchored
                                ? isAfterSeq(m, cursor)
                                : (cursor == null || isAfter(m.timestamp, m.id, cursor));
                        if (isNew) {
                            newMessages.add(toEntity(m, chatId));
                        }
                        // Track the newest row in this batch by whichever
                        // ordering this query actually ran under, so the
                        // cursor we advance to matches the query's own
                        // ordering instead of silently mixing the two.
                        if (seqAnchored) {
                            if (m.seq != null && (maxSeq == null || m.seq > maxSeq)) {
                                maxSeq = m.seq;
                                maxTimestamp = m.timestamp;
                                maxId = m.id;
                            }
                        } else if (maxId == null || isAfter(m.timestamp, m.id,
                                new MessageCursor(maxTimestamp, maxId))) {
                            maxTimestamp = m.timestamp;
                            maxId = m.id;
                            maxSeq = m.seq;
                        }
                    }
                    final long finalMaxTimestamp = maxTimestamp;
                    final String finalMaxId = maxId;
                    final Long finalMaxSeq = maxSeq;
                    mExecutor.execute(() -> {
                        boolean continued = false;
                        try {
                            // TraceSectionMetric("DB#insertMessages") — Room bulk insert
                            // cost per delta sync batch. Target: < 50ms for PAGE_SIZE=50
                            // rows. If > 100ms, chatId+timestamp index likely missing —
                            // verify MIGRATION_17_18 ran on this device.
                            android.os.Trace.beginSection("DB#insertMessages");
                            try {
                            if (!newMessages.isEmpty()) {
                                mDb.messageDao().mergeIncomingMessages(newMessages);
                            }
                            if (finalMaxId != null) {
                                mCache.advanceSyncCursor(chatId, finalMaxTimestamp, finalMaxId, finalMaxSeq);
                            }
                            } finally {
                                android.os.Trace.endSection();
                            }
                            mCache.invalidateMessages(chatId);
                            Log.d(TAG, "Delta sync: inserted " + newMessages.size()
                                    + " new messages for " + chatId);
                            // Full page + cursor really moved => keep catching up.
                            if (startCursor != null && batchSize >= PAGE_SIZE && finalMaxId != null
                                    && !finalMaxId.equals(startCursor.id) && pass + 1 < MAX_DELTA_PASSES) {
                                continued = true;
                                runDeltaPass(chatId, pass + 1);
                            }
                        } finally {
                            if (!continued) mSyncInFlight.remove(chatId);
                        }
                        if (!continued) refreshRecentWindowIfDue(chatId, startCursor == null);
                    });
                }

                @Override
                public void onCancelled(DatabaseError error) {
                    Log.w(TAG, "Delta sync cancelled: " + error.getMessage());
                    mSyncInFlight.remove(chatId);
                }
            });
        });
    }

    /** Fetches messages newer than the cursor that have no server seq yet and merges them into Room. */
    private void syncSeqlessTail(final String chatId, final MessageCursor cursor) {
        mFirebase.getReference("messages")
                .child(chatId)
                .orderByChild("timestamp")
                .startAt((double) cursor.timestamp)
                .limitToFirst(PAGE_SIZE)
                .addListenerForSingleValueEvent(new ValueEventListener() {
                    @Override
                    public void onDataChange(DataSnapshot snapshot) {
                        final List<MessageEntity> tail = new ArrayList<>();
                        for (DataSnapshot child : snapshot.getChildren()) {
                            Message m = child.getValue(Message.class);
                            if (m == null) continue;
                            if (m.id == null) m.id = child.getKey();
                            if (m.id == null || m.timestamp == null || m.seq != null) continue;
                            if (isAfter(m.timestamp, m.id, cursor) || m.timestamp == cursor.timestamp) {
                                tail.add(toEntity(m, chatId));
                            }
                        }
                        if (tail.isEmpty()) return;
                        mExecutor.execute(() -> {
                            mDb.messageDao().mergeIncomingMessages(tail);
                            mCache.invalidateMessages(chatId);
                            Log.d(TAG, "Seq-less tail sync: merged " + tail.size() + " for " + chatId);
                        });
                    }

                    @Override
                    public void onCancelled(DatabaseError error) {
                        Log.w(TAG, "Seq-less tail sync cancelled: " + error.getMessage());
                    }
                });
    }

    private static boolean isAfterSeq(Message m, MessageCursor cursor) {
        return m.seq != null && cursor.seq != null && m.seq > cursor.seq;
    }

    private static boolean isAfter(Long timestamp, String id, MessageCursor cursor) {
        if (timestamp == null || id == null || cursor == null) return false;
        return timestamp > cursor.timestamp
                || (timestamp == cursor.timestamp && id.compareTo(cursor.id) > 0);
    }

    // ─────────────────────────────────────────────────────────────
    // REMOTE MEDIATOR SUPPORT — on-demand older-history fetch
    // ─────────────────────────────────────────────────────────────

    /**
     * Fetches one page of messages OLDER than `beforeTimestamp` directly from
     * Firebase and inserts them into Room. Used by {@link com.callx.app.db.paging.MessageRemoteMediator}
     * on PREPEND, when the local Room table has run out of older messages for
     * this chat and infinite-scroll needs to reach further back than the
     * initial delta sync ever fetched (delta sync only ever pulls the most
     * recent PAGE_SIZE messages — see syncMessagesDelta above).
     *
     * Returns the number of NEW rows actually inserted — the caller uses
     * `inserted < pageSize` to decide endOfPaginationReached (fewer rows than
     * requested means Firebase has no more history above this point).
     */
    /**
     * TELEGRAM-LEVEL FIX: bootstrap fetch for when {@link MessageRemoteMediator}'s
     * PREPEND runs with NOTHING loaded in Room yet for this chat — the exact
     * situation right after an uninstall+reinstall+relogin (Room is a brand
     * new empty database) combined with Paging3's own automatic prefetch,
     * which can fire a PREPEND probe before {@link #syncMessagesDelta}'s
     * async Firebase call has had a chance to land.
     *
     * Previously that "nothing loaded yet" case was read as "no older
     * history exists on the server" and permanently marked
     * endOfPaginationReached=true for the rest of that chat screen's
     * session — so scrolling up after a fresh install silently showed
     * nothing beyond whatever first page happened to arrive, exactly like
     * the reported bug. This fetches the newest window directly from
     * Firebase (same query syncMessagesDelta uses for a first-ever sync)
     * so PREPEND always gets a real, current answer instead of guessing
     * "empty" from a Room table that just hasn't caught up yet.
     */
    public io.reactivex.rxjava3.core.Single<Integer> fetchInitialMessagesFromFirebase(
            String chatId, int pageSize) {
        return io.reactivex.rxjava3.core.Single.<Integer>create(emitter -> {
            Query query = mFirebase.getReference("messages")
                    .child(chatId)
                    .orderByChild("timestamp")
                    .limitToLast(pageSize);

            query.addListenerForSingleValueEvent(new ValueEventListener() {
                @Override
                public void onDataChange(DataSnapshot snapshot) {
                    List<MessageEntity> initial = new ArrayList<>();
                    for (DataSnapshot child : snapshot.getChildren()) {
                        Message m = child.getValue(Message.class);
                        if (m == null) continue;
                        if (m.id == null) m.id = child.getKey();
                        initial.add(toEntity(m, chatId));
                    }
                    mExecutor.execute(() -> {
                        if (!initial.isEmpty()) {
                            mDb.messageDao().mergeIncomingMessages(initial);
                            MessageEntity newest = initial.get(initial.size() - 1);
                            if (newest.timestamp != null && newest.id != null) {
                                mCache.advanceSyncCursor(
                                        chatId, newest.timestamp, newest.id, newest.seq);
                            }
                            mCache.invalidateMessages(chatId);
                        }
                        if (!emitter.isDisposed()) emitter.onSuccess(initial.size());
                    });
                }

                @Override
                public void onCancelled(DatabaseError error) {
                    if (!emitter.isDisposed()) emitter.onError(error.toException());
                }
            });
        }).subscribeOn(io.reactivex.rxjava3.schedulers.Schedulers.io());
    }

    public io.reactivex.rxjava3.core.Single<Integer> fetchOlderMessagesFromFirebase(
            String chatId, MessageCursor beforeCursor, int pageSize) {
        return io.reactivex.rxjava3.core.Single.<Integer>create(emitter -> {
            Query query = mFirebase.getReference("messages")
                    .child(chatId)
                    .orderByChild("timestamp")
                    // BUG FIX (scroll-up shows only a few messages at a time,
                    // repeats forever): endAt(timestamp) alone is INCLUSIVE, so
                    // whenever the boundary row's timestamp is shared by other
                    // messages (a Firebase sync burst, an offline-queue flush,
                    // simultaneous senders — not rare), this re-fetched rows
                    // already sitting in Room. The old isBefore(...) filter below
                    // then threw those overlap rows away, so insertedCount came
                    // back smaller than pageSize even though plenty of older
                    // history was still on the server. MessageRemoteMediator took
                    // that shrunken count as "end of history" and permanently
                    // stopped PREPEND for the rest of that Pager's life — hence
                    // "a few new messages, then nothing" on every reopen.
                    //
                    // endBefore(value, key) asks Firebase for the same compound
                    // (timestamp, key) ordering isBefore() uses client-side, but
                    // EXCLUSIVE of the boundary pair itself — matching the keyset
                    // cursor semantics exactly, so the query never re-returns
                    // anything already loaded and insertedCount reflects real
                    // remaining history again.
                    .endBefore((double) beforeCursor.timestamp, beforeCursor.id)
                    .limitToLast(pageSize);

            query.addListenerForSingleValueEvent(new ValueEventListener() {
                @Override
                public void onDataChange(DataSnapshot snapshot) {
                    List<MessageEntity> older = new ArrayList<>();
                    for (DataSnapshot child : snapshot.getChildren()) {
                        Message m = child.getValue(Message.class);
                        if (m == null) continue;
                        if (m.id == null) m.id = child.getKey();
                        if (m.id == null || m.timestamp == null) continue;
                        if (isBefore(m.timestamp, m.id, beforeCursor)) {
                            older.add(toEntity(m, chatId));
                        }
                    }
                    mExecutor.execute(() -> {
                        if (!older.isEmpty()) {
                            mDb.messageDao().mergeIncomingMessages(older);
                        }
                        if (!emitter.isDisposed()) emitter.onSuccess(older.size());
                    });
                }

                @Override
                public void onCancelled(DatabaseError error) {
                    if (!emitter.isDisposed()) emitter.onError(error.toException());
                }
            });
        }).subscribeOn(io.reactivex.rxjava3.schedulers.Schedulers.io());
    }

    private static boolean isBefore(Long timestamp, String id, MessageCursor cursor) {
        if (timestamp == null || id == null || cursor == null) return false;
        return timestamp < cursor.timestamp
                || (timestamp == cursor.timestamp && id.compareTo(cursor.id) < 0);
    }

    // ─────────────────────────────────────────────────────────────
    // USER PROFILE — offline-first
    // ─────────────────────────────────────────────────────────────

    public LiveData<UserEntity> getUserProfile(String uid) {
        // Trigger background refresh
        refreshUserProfile(uid);
        return mDb.userDao().getUserLive(uid);
    }

    private void refreshUserProfile(String uid) {
        mExecutor.execute(() -> {
            mFirebase.getReference("users").child(uid)
                .addListenerForSingleValueEvent(new ValueEventListener() {
                    @Override
                    public void onDataChange(DataSnapshot snapshot) {
                        User u = snapshot.getValue(User.class);
                        if (u == null) return;
                        if (u.uid == null) u.uid = snapshot.getKey();
                        UserEntity entity = userToEntity(u);
                        mExecutor.execute(() -> mCache.saveUser(entity));
                    }
                    @Override
                    public void onCancelled(DatabaseError error) {}
                });
        });
    }

    // ─────────────────────────────────────────────────────────────
    // PREDICTIVE PRELOADING
    // ─────────────────────────────────────────────────────────────

    /**
     * When user opens Chat A, preload Chat B + C (most recent chats) in background.
     * Called from ChatActivity.
     */
    public void preloadRecentChats(String currentChatId) {
        mExecutor.execute(() -> {
            List<String> topChats = mCache.getAnalytics().getTopChats(5);
            for (String chatId : topChats) {
                if (!chatId.equals(currentChatId)) {
                    syncMessagesDelta(chatId);
                }
            }
        });
    }

    // ─────────────────────────────────────────────────────────────
    // RECENT-WINDOW REFRESH — old rows that changed while the chat was closed
    // ─────────────────────────────────────────────────────────────

    /**
     * Delta sync only ever returns rows NEWER than the cursor, so an edit / delete-for-everyone /
     * reaction / read tick on a row that was already synced never reached Room unless the live listener
     * happened to replay it. Re-read the newest REFRESH_WINDOW rows (at most once per chat per
     * REFRESH_MIN_INTERVAL_MS) and apply only what changed. Edits older than the window are still not synced.
     */
    private void refreshRecentWindowIfDue(String chatId, boolean justBootstrapped) {
        long now = System.currentTimeMillis();
        if (justBootstrapped) {            // the bootstrap page IS the newest window — nothing to re-read
            mLastWindowRefreshAt.put(chatId, now);
            return;
        }
        Long last = mLastWindowRefreshAt.get(chatId);
        if (last != null && now - last < REFRESH_MIN_INTERVAL_MS) return;
        mLastWindowRefreshAt.put(chatId, now);
        mFirebase.getReference("messages").child(chatId)
                .orderByChild("timestamp").limitToLast(REFRESH_WINDOW)
                .addListenerForSingleValueEvent(new ValueEventListener() {
                    @Override public void onDataChange(DataSnapshot snapshot) {
                        List<Message> fetched = new ArrayList<>();
                        for (DataSnapshot child : snapshot.getChildren()) {
                            Message m = child.getValue(Message.class);
                            if (m == null) continue;
                            if (m.id == null) m.id = child.getKey();
                            if (m.id == null || m.timestamp == null) continue;
                            fetched.add(m);
                        }
                        if (fetched.isEmpty()) return;
                        mExecutor.execute(() -> applyWindowRefresh(chatId, fetched));
                    }
                    @Override public void onCancelled(DatabaseError error) {
                        mLastWindowRefreshAt.remove(chatId);   // allow a retry on the next open
                    }
                });
    }

    private void applyWindowRefresh(String chatId, List<Message> fetched) {
        try {
            List<String> ids = new ArrayList<>(fetched.size());
            for (Message m : fetched) ids.add(m.id);
            java.util.HashMap<String, MessageEntity> localById = new java.util.HashMap<>();
            for (MessageEntity l : mDb.messageDao().getMessagesByIds(ids)) {
                if (l != null && l.id != null) localById.put(l.id, l);
            }
            List<MessageEntity> changed = new ArrayList<>();
            for (Message m : fetched) {
                MessageEntity local = localById.get(m.id);
                if (local == null) {                       // a row we never got (gap) — normal full path
                    changed.add(toEntity(m, chatId));
                    continue;
                }
                // Never re-run E2E decryption on a row we already decrypted (ratchet keys are single-use and a
                // failed re-decrypt must not overwrite good plaintext): keep the local text unless the
                // server copy carries a NEWER edit.
                boolean editedNewer = m.editedAt != null
                        && (local.editedAt == null || m.editedAt > local.editedAt);
                MessageEntity inc = editedNewer
                        ? toEntity(m, chatId)
                        : com.callx.app.utils.MessageEntityMapper.fromModel(m, chatId);
                if (!editedNewer) inc.text = local.text;
                if (windowRowDiffers(local, inc)) changed.add(inc);
            }
            if (!changed.isEmpty()) {
                // mergeIncomingMessages keeps delete tombstones, newer local edits, tick state, local file paths.
                mDb.messageDao().mergeIncomingMessages(changed);
                mCache.invalidateMessages(chatId);
            }
            Log.d(TAG, "Window refresh " + chatId + ": " + changed.size() + "/" + fetched.size() + " rows changed");
        } catch (Exception e) {
            Log.w(TAG, "Window refresh failed for " + chatId + ": " + e.getMessage());
            mLastWindowRefreshAt.remove(chatId);
        }
    }

    private static int windowStatusRank(String s) {
        if ("read".equals(s)) return 4;
        if ("delivered".equals(s)) return 3;
        if ("sent".equals(s)) return 2;
        if ("failed".equals(s)) return 1;
        return 0;
    }

    /** True only for server-side changes worth a Room write (avoids pointless Paging invalidations). */
    private static boolean windowRowDiffers(MessageEntity l, MessageEntity n) {
        return (Boolean.TRUE.equals(n.deleted) && !Boolean.TRUE.equals(l.deleted))
                || !java.util.Objects.equals(l.reactionsJson, n.reactionsJson)
                || !java.util.Objects.equals(l.pollVotesJson, n.pollVotesJson)
                || !java.util.Objects.equals(l.pollClosed, n.pollClosed)
                || (n.editedAt != null && (l.editedAt == null || n.editedAt > l.editedAt))
                || windowStatusRank(n.status) > windowStatusRank(l.status)
                || (n.mediaUrl != null && !n.mediaUrl.isEmpty() && !n.mediaUrl.equals(l.mediaUrl));
    }

    // ─────────────────────────────────────────────────────────────
    // CLEANUP — prune old DB records
    // ─────────────────────────────────────────────────────────────

    public void pruneOldMessages(String chatId, int keepCount) {
        mExecutor.execute(() -> pruneNow(chatId, keepCount));
    }

    private static final String PRUNE_MARKER_PREFS = "chat_prune_markers_v1";

    /**
     * COUNT-first (a DELETE that removes nothing still invalidates Paging), then prune, then remember where
     * local history now starts. Starred and not-yet-delivered rows are never pruned (see MessageDao query).
     * Must run on mExecutor.
     */
    private void pruneNow(String chatId, int keepCount) {
        if (mDb.messageDao().getMessageCount(chatId) <= keepCount) return;
        mDb.messageDao().pruneOldMessages(chatId, keepCount);
        Long oldest = mDb.messageDao().getOldestTimestamp(chatId);
        if (oldest != null) {
            mAppContext.getSharedPreferences(PRUNE_MARKER_PREFS, Context.MODE_PRIVATE)
                    .edit().putLong(chatId, oldest).apply();
        }
    }

    /**
     * Timestamp where this device's local history starts after the last prune, or 0 if the chat was never
     * pruned. Anything OLDER than this still exists on the server and is re-fetched on scroll-back — callers
     * (e.g. an "older messages are online" hint or a smarter end-of-history check) can use this to tell
     * "start of the chat" apart from "start of what we kept locally".
     */
    public long getPrunedBeforeTimestamp(String chatId) {
        return mAppContext.getSharedPreferences(PRUNE_MARKER_PREFS, Context.MODE_PRIVATE).getLong(chatId, 0L);
    }

    /**
     * GAP FIX (#3): the storage-pressure-gated entry point pruning call
     * sites should use instead of {@link #pruneOldMessages} directly.
     * Skips the delete entirely — no DB query at all, not even a read —
     * unless {@link DeviceStorageUtils#isDeviceStorageLow} says the device
     * genuinely needs the space back right now. `keepCount` here is
     * intentionally much higher than the old per-open (500) / periodic
     * (200) values: this only fires under real pressure, so when it does
     * fire it should still leave a generous amount of recent history
     * intact rather than clawing all the way down to a small number.
     */
    public void pruneOldMessagesIfLowStorage(Context ctx, String chatId, int keepCountWhenLow) {
        if (!com.callx.app.utils.DeviceStorageUtils.isDeviceStorageLow(ctx)) return;
        pruneOldMessages(chatId, keepCountWhenLow);
    }

    /**
     * ULTRA-OPT (million-message chat cap): a hard ceiling on how much of
     * ONE chat's history Room will ever hold locally, independent of device
     * storage pressure. Deliberately separate from
     * {@link #pruneOldMessagesIfLowStorage} above rather than folding into
     * it — that one is storage-pressure-gated by design (GAP FIX #3: it
     * must stay a genuine no-op on a healthy device, or offline history
     * quietly disappears on a schedule the user can't predict). This one
     * is unconditional but the ceiling is high enough (default 20,000) that
     * a normal chat — even a very active one — never reaches it; it only
     * bites for the pathological case (a chat heading toward 100k/1M+
     * messages) where letting Room grow unbounded would eventually slow
     * every query that touches this chat and bloat the on-disk DB/backup
     * size. Anything pruned locally is NOT gone — it's still on the
     * server (Firebase) and gets re-fetched on demand the same way
     * MessageKeysetPagingSource already loads any older page today.
     *
     * COUNT-first, same reasoning as the Paging3-invalidation bug fixed in
     * ChatActivity's/GroupChatActivity's call sites: a DELETE (even one
     * that deletes zero rows) still invalidates the `messages` table's
     * Room invalidation tracker, which force-reloads any observing
     * PagingSource — visible as the chat "reloading" even though nothing
     * actually changed. Checking the count first means the 99.9% of chats
     * that never get anywhere near the cap pay for one cheap indexed
     * COUNT(*) and nothing else — no DELETE, no invalidation, no reload.
     *
     * ULTRA-OPT v2: that "cheap indexed COUNT(*)" was still a genuine DB
     * hit — a background-thread query, cursor, and disk-cache touch — on
     * literally every single chat open, forever, even for a chat that has
     * sat at 40 messages since the day it was created. There's no reason
     * to re-ask a question whose answer barely moves: message count only
     * ever grows, and it grows by (at most) a handful of messages between
     * one chat-open and the next, so a chat last measured comfortably
     * under the cap is still comfortably under it now. This method now
     * remembers each chat's last-measured count in SharedPreferences
     * (survives app restarts, unlike a simple in-memory cache) and skips
     * the COUNT(*) query entirely whenever that remembered count is more
     * than {@link #PRUNE_RECHECK_MARGIN} below the cap — which is every
     * open, for every normal-sized chat, after the first time it's ever
     * been measured. Only a chat that's already within the margin (i.e.
     * one that's actually approaching 20,000 messages) pays for a fresh
     * COUNT(*) on each subsequent open, which is exactly the case where
     * re-checking is actually worth something.
     */
    public void pruneOldMessagesIfOverHardCap(String chatId, int hardCap) {
        mExecutor.execute(() -> {
            android.content.SharedPreferences prefs = mAppContext
                    .getSharedPreferences(PRUNE_CHECK_PREFS, Context.MODE_PRIVATE);
            int lastKnownCount = prefs.getInt(chatId, -1);
            if (lastKnownCount >= 0 && lastKnownCount < hardCap - PRUNE_RECHECK_MARGIN) {
                // Comfortably under the cap as of last measurement — trust
                // it and skip the query entirely. No DB hit at all.
                return;
            }
            int count = mDb.messageDao().getMessageCount(chatId);
            if (count > hardCap) {
                pruneNow(chatId, hardCap);
                // Record the post-prune count, not the pre-prune one, so
                // the very next open doesn't immediately think it's still
                // sitting right at the edge and re-query again.
                prefs.edit().putInt(chatId, hardCap).apply();
            } else {
                prefs.edit().putInt(chatId, count).apply();
            }
        });
    }

    // ─────────────────────────────────────────────────────────────
    // HELPERS — model ↔ entity conversion
    // ─────────────────────────────────────────────────────────────

    /**
     * E2EE: decrypts m.text in place if it's a ratchet envelope (1:1 chat
     * text only). This repository is a SECOND, independent path (besides
     * ChatActivity's live ChildEventListener) that pulls messages straight
     * from Firebase into Room — used for the initial delta sync on chat
     * open and for older-history pagination (MessageRemoteMediator). Both
     * paths must decrypt before touching Room, or whichever one writes
     * last wins the race and can silently overwrite an already-decrypted
     * row with raw ciphertext.
     *
     * GAP FIX (#6): this used to be its own hand-written copy of the same
     * logic ChatActivity#decryptIncomingIfNeeded implements — two copies of
     * a subtle rule (own-message-echo vs. real decrypt) that could drift
     * apart. Both now delegate to the single canonical implementation in
     * {@link com.callx.app.sync.MessageDecryptor}, so there's exactly one
     * place this rule lives.
     */
    private void decryptIfNeeded(Message m) {
        com.callx.app.sync.MessageDecryptor.decryptIfNeeded(
                mAppContext, m, com.callx.app.utils.FirebaseUtils.getCurrentUid());
    }

    private MessageEntity toEntity(Message m, String chatId) {
        decryptIfNeeded(m);
        return com.callx.app.utils.MessageEntityMapper.fromModel(m, chatId);
    }

    private UserEntity userToEntity(User u) {
        UserEntity e = new UserEntity();
        e.uid           = u.uid != null ? u.uid : "";
        e.email         = u.email;
        e.name          = u.name;
        e.emoji         = u.emoji;
        e.callxId       = u.callxId;
        e.username      = u.username;
        e.about         = u.about;
        e.photoUrl      = u.photoUrl;
        e.fcmToken      = u.fcmToken;
        e.lastSeen      = u.lastSeen;
        e.lastMessage   = u.lastMessage;
        e.lastMessageAt = u.lastMessageAt;
        e.unread        = u.unread;
        e.cachedAt      = System.currentTimeMillis();
        return e;
    }
}
