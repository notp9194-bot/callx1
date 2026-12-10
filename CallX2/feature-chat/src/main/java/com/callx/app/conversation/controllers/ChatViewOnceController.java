package com.callx.app.conversation.controllers;

import android.app.Activity;
import android.content.Context;
import android.content.SharedPreferences;
import android.os.Handler;
import android.os.Looper;
import android.view.WindowManager;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import com.callx.app.models.Message;
import com.callx.app.utils.FirebaseUtils;
import com.google.firebase.database.DatabaseReference;
import com.google.firebase.database.ServerValue;

import java.lang.ref.WeakReference;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * ChatViewOnceController — Production-level "View Once / Secret Message" feature.
 *
 * ┌─────────────────────────────────────────────────────────────────────────┐
 * │  STATES:  SENT → DELIVERED → OPENED → DELETED                          │
 * │           SENT → EXPIRED  (timer ran out, never opened)                │
 * │           SENT → REVOKED  (sender revoked before receiver opened)      │
 * │                                                                         │
 * │  Flow (receiver side):                                                  │
 * │    1. Receiver taps "View Once" badge → openViewOnce() called           │
 * │    2. FLAG_SECURE set → screenshot blocked                              │
 * │    3. markOpened() → Firebase: viewOnceState = "opened", openedAt = now │
 * │    4. Sender sees "Opened" tick in their bubble                         │
 * │    5. scheduleDelete() → 1s delay (UX: let receiver see content)       │
 * │    6. hardDeleteFromFirebase() + softDeleteLocally() → both sides clean  │
 * │    7. FLAG_SECURE cleared after close                                   │
 * │                                                                         │
 * │  Flow (expiry timer — Feature 7):                                       │
 * │    viewOnceExpiresAt saved on Firebase when sender picks duration.      │
 * │    Scheduled check (WorkManager/alarm) calls markExpiredByTimer()       │
 * │    → viewOnceState = "expired" + content wiped permanently.            │
 * │    Receiver sees "Expired" bubble; sender sees it too.                 │
 * │                                                                         │
 * │  Flow (revoke — Feature 8):                                             │
 * │    Sender long-presses pending lock bubble → confirm dialog →          │
 * │    revokeViewOnce() → viewOnceState = "revoked" + content wiped.       │
 * │    Receiver sees "Removed" bubble.                                     │
 * │                                                                         │
 * │  Flow (sender side):                                                    │
 * │    Firebase listener in MessagePagingAdapter picks up viewOnceState     │
 * │    change → DiffUtil payload update → bubble shows correct state        │
 * └─────────────────────────────────────────────────────────────────────────┘
 *
 * PERFORMANCE:
 *  - No polling. Event-driven via Firebase listeners.
 *  - Batched Firebase writes (single updateChildren call).
 *  - IO on background executor, never blocks main thread.
 *  - WeakReference for Activity — no memory leak.
 *  - Pending delete queue for offline → sync on reconnect.
 *
 * SECURITY:
 *  - FLAG_SECURE during view → no screenshot, no screen record.
 *  - Forward/copy disabled for view-once messages (enforced in adapter).
 *  - Server-side delete validated (client only soft-deletes locally).
 *  - viewOnceState is write-once: "opened" cannot be reverted to "sent".
 */
public class ChatViewOnceController {

    // ── View-once state constants ─────────────────────────────────────────
    /** Message sent, not yet opened by receiver. */
    public static final String STATE_SENT     = "sent";
    /** Receiver has opened the message — triggers delete pipeline. */
    public static final String STATE_OPENED   = "opened";
    /** Deleted from Firebase (hard delete). Local DB keeps soft-delete row. */
    public static final String STATE_DELETED  = "deleted";
    /**
     * Expiry timer ran out before receiver opened it.
     * Receiver sees "Expired" bubble; content permanently deleted.
     */
    public static final String STATE_EXPIRED  = "expired";
    /**
     * Sender revoked the message before receiver opened it.
     * Receiver sees "Removed" bubble; content permanently deleted.
     */
    public static final String STATE_REVOKED  = "revoked";

    // ── Firebase field names ──────────────────────────────────────────────
    public static final String FIELD_VIEW_ONCE          = "viewOnce";
    public static final String FIELD_VIEW_ONCE_STATE    = "viewOnceState";
    public static final String FIELD_OPENED_AT          = "openedAt";
    public static final String FIELD_DELETED            = "deleted";
    public static final String FIELD_TEXT               = "text";
    public static final String FIELD_MEDIA_URL          = "mediaUrl";
    public static final String FIELD_THUMBNAIL_URL      = "thumbnailUrl";
    public static final String FIELD_VIEW_ONCE_EXPIRES_AT = "viewOnceExpiresAt";
    // #9 fix — multi_media view-once messages must wipe their mediaItems
    // array too, otherwise every grouped photo/video stays readable in
    // Firebase after "deletion" (only mediaUrl/thumbnailUrl were wiped before).
    public static final String FIELD_MEDIA_ITEMS         = "mediaItems";

    // ── Delete delay: give receiver 1 second to register the open visually ─
    private static final long DELETE_DELAY_MS = 1_000L;

    private final ChatActivityDelegate            delegate;
    private final WeakReference<Activity>         activityRef;
    private final Handler                         mainHandler;
    // PERF: created lazily on first use instead of in the constructor on every chat open.
    // v1373: shared app pool (was a private Executors.newSingleThreadExecutor() = a new thread on the first tap).
    private java.util.concurrent.Executor ioExecutor() {
        return com.callx.app.utils.AppBgExecutor.get();
    }

    /**
     * Pending hard-delete message IDs (offline queue).
     * Populated when Firebase write fails due to no network.
     * Flushed by flushPendingDeletes() when connectivity returns.
     */
    private final Set<String> pendingDeleteIds = new HashSet<>();

    // ── Maintenance (persisted retry queue + tombstone TTL purge) ─────────
    private static final String MAINT_PREFS        = "view_once_maint";
    private static final String KEY_PENDING        = "pending";       // Set<"chatId|msgId">
    private static final String KEY_PURGE_PREFIX   = "purge_ts_";     // + chatId -> last purge ms
    /** Tombstones (opened/expired/revoked) older than this are removed from Firebase. */
    private static final long   TOMBSTONE_TTL_MS   = 7L * 24 * 60 * 60 * 1000;
    /** Purge runs at most once per chat per this interval. */
    private static final long   PURGE_INTERVAL_MS  = 24L * 60 * 60 * 1000;
    private static final int    PURGE_BATCH        = 50;

    private final Context appCtx;

    // ── Constructor ───────────────────────────────────────────────────────

    public ChatViewOnceController(@NonNull ChatActivityDelegate delegate) {
        this.delegate    = delegate;
        this.activityRef = new WeakReference<>(delegate.getActivity());
        this.appCtx      = delegate.getActivity().getApplicationContext();
        this.mainHandler = new Handler(Looper.getMainLooper());
    }

    // ─────────────────────────────────────────────────────────────────────
    // PUBLIC API
    // ─────────────────────────────────────────────────────────────────────

    /**
     * Called when receiver taps the "View Once" bubble to open the message.
     *
     * @param message  The view-once message being opened.
     * @param onOpened Runs on main thread after state is marked opened —
     *                 caller uses this to launch the full-screen viewer.
     */
    /**
     * Tracks which message is currently being viewed (dialog is open).
     * Prevents double-tap from opening the dialog twice.
     */
    private String currentlyViewingId = null;

    public void openViewOnce(@NonNull Message message, @Nullable Runnable onOpened) {
        String msgId = resolveId(message);
        if (msgId == null) return;

        // Guard: already opened, deleted, expired, or revoked — ignore tap
        if (STATE_OPENED.equals(message.viewOnceState)
                || STATE_DELETED.equals(message.viewOnceState)
                || STATE_EXPIRED.equals(message.viewOnceState)
                || STATE_REVOKED.equals(message.viewOnceState)
                || Boolean.TRUE.equals(message.deleted)) {
            return;
        }

        // Guard: dialog already open for this message — prevent double-tap
        if (msgId.equals(currentlyViewingId)) return;

        // Only receiver can open (sender's own message shows "sent" state only)
        String currentUid = delegate.getCurrentUid();
        if (currentUid == null || currentUid.equals(message.senderId)) return;

        // 1. Block screenshots immediately
        enableSecureWindow();

        // 2. Track that this message is being viewed
        currentlyViewingId = msgId;

        // NOTE: We do NOT call markOpened() here on tap.
        // markOpened (Firebase: viewOnceState="opened") is called only in
        // onViewerClosed(), AFTER the user explicitly closes the dialog.
        // This ensures:
        //   a) Sender does not see "Opened" until receiver has actually finished viewing.
        //   b) No race where Firebase listener fires and shows expired bubble
        //      while receiver is still reading content in the dialog.

        // 3. Notify caller to show dialog.
        // v1372: tap handlers already run on the main thread — run directly instead of post()
        // (saves one full message-loop round trip / frame of latency on every open).
        if (onOpened != null) {
            if (Looper.myLooper() == Looper.getMainLooper()) onOpened.run();
            else mainHandler.post(onOpened);
        }
    }

    /**
     * Called when sender marks a message as view-once before sending.
     * Sets viewOnce = true and viewOnceState = "sent" on the Message object.
     * Must be called BEFORE ChatMessageSender.pushMessage().
     */
    public static void tagMessageAsViewOnce(@NonNull Message m) {
        m.viewOnce      = true;
        m.viewOnceState = STATE_SENT;
    }

    /**
     * Called when the dialog is closed by the user (explicit "Close & Delete" tap).
     * THIS is where we mark opened in Firebase — only after user has actually seen content.
     * Then immediately hard-deletes from Firebase on both sides.
     */
    public void onViewerClosed(@NonNull String messageId) {
        // Clear the in-progress guard
        if (messageId.equals(currentlyViewingId)) {
            currentlyViewingId = null;
        }
        disableSecureWindow();
        // Mark opened + wipe in ONE Firebase write (was 2 back-to-back writes)
        markOpenedAndWipe(messageId);
    }

    /**
     * Called when receiver closes the view-once viewer. Preferred overload —
     * pass the full message so we can send the "viewed" silent push to the sender.
     *
     * @param messageId  Firebase message ID
     * @param senderId   UID of the original sender (receives "viewed" silent push)
     */
    public void onViewerClosed(@NonNull String messageId, @Nullable String senderId) {
        if (messageId.equals(currentlyViewingId)) {
            currentlyViewingId = null;
        }
        disableSecureWindow();
        markOpenedAndWipe(messageId);

        // Silent push to sender: "Your secret message was viewed"
        // Only send if sender != receiver (sanity guard — should never be equal)
        String myUid   = delegate.getCurrentUid();
        String myName  = delegate.getCurrentName();
        String chatId  = delegate.getChatId();
        if (senderId != null && !senderId.isEmpty()
                && myUid != null && !senderId.equals(myUid)) {
            com.callx.app.utils.PushNotify.notifyViewOnceViewed(
                    senderId, myUid, myName, chatId, messageId);
        }
    }

    /**
     * Flush offline-queued deletes. Call from ChatActivity when connectivity
     * is restored (e.g., inside the NetworkCallback or ConnectivityManager listener).
     */
    public void flushPendingDeletes() {
        if (pendingDeleteIds.isEmpty()) return;
        Set<String> toFlush = new HashSet<>(pendingDeleteIds);
        pendingDeleteIds.clear();
        for (String id : toFlush) {
            unpersistPending(id);   // re-queued (and re-persisted) by the write callback on failure
            hardDeleteFromFirebase(id);
        }
    }

    // ─────────────────────────────────────────────────────────────────────
    // MAINTENANCE — survive app kill + purge old tombstones
    // ─────────────────────────────────────────────────────────────────────

    /**
     * Cheap, controller-free check (call from a background thread) so
     * ChatActivity only builds this controller on chat open when there is
     * real work: persisted pending deletes for this chat, or a daily
     * tombstone purge that is due.
     */
    public static boolean isMaintenanceDue(@Nullable Context ctx, @Nullable String chatId) {
        if (ctx == null || chatId == null) return false;
        if (isMaintenanceKnownClean(chatId)) return false;
        final boolean due = computeMaintenanceDue(ctx, chatId);
        if (!due) Memo.markClean(chatId);
        return due;
    }

    /**
     * v1371: in-memory per-process memo. Once a chat was found clean (no pending deletes, purge not due)
     * re-opening it skips the SharedPreferences read + background hop until the purge interval elapses
     * or a new pending delete is queued for that chat. Safe to call from the main thread (map lookup only).
     */
    /**
     * v1373: tiny holder so ChatActivity.onCreate can ask "known clean?" WITHOUT loading/initialising this
     * whole controller class on the main thread (nested class = separate class; the outer is not touched).
     */
    public static final class Memo {
        private Memo() {}
        private static final java.util.concurrent.ConcurrentHashMap<String, Long> CLEAN_AT =
                new java.util.concurrent.ConcurrentHashMap<>();
        private static final long TTL_MS = 24L * 60 * 60 * 1000;

        public static boolean isClean(@Nullable String chatId) {
            if (chatId == null) return false;
            final Long at = CLEAN_AT.get(chatId);
            return at != null && System.currentTimeMillis() - at < TTL_MS;
        }
        static void markClean(@NonNull String chatId) { CLEAN_AT.put(chatId, System.currentTimeMillis()); }
        static void invalidate(@NonNull String chatId) { CLEAN_AT.remove(chatId); }
    }

    public static boolean isMaintenanceKnownClean(@Nullable String chatId) {
        return Memo.isClean(chatId);
    }

    private static boolean computeMaintenanceDue(@NonNull Context ctx, @NonNull String chatId) {
        SharedPreferences sp = ctx.getSharedPreferences(MAINT_PREFS, Context.MODE_PRIVATE);
        Set<String> pending = sp.getStringSet(KEY_PENDING, null);
        if (pending != null) {
            String prefix = chatId + "|";
            for (String e : pending) if (e.startsWith(prefix)) return true;
        }
        long last = sp.getLong(KEY_PURGE_PREFIX + chatId, 0L);
        return System.currentTimeMillis() - last >= PURGE_INTERVAL_MS;
    }

    /** Re-load persisted pending deletes for this chat, flush them, then purge old tombstones. */
    public void runMaintenance() {
        final String chatId = delegate.getChatId();
        if (chatId == null) return;
        try {
            ioExecutor().execute(() -> {
                SharedPreferences sp = appCtx.getSharedPreferences(MAINT_PREFS, Context.MODE_PRIVATE);
                final java.util.List<String> reload = new java.util.ArrayList<>();
                Set<String> persisted = sp.getStringSet(KEY_PENDING, null);
                if (persisted != null) {
                    String prefix = chatId + "|";
                    for (String e : persisted) {
                        if (e.startsWith(prefix)) reload.add(e.substring(prefix.length()));
                    }
                }
                // pendingDeleteIds is main-thread state: mutate + flush there.
                mainHandler.post(() -> {
                    pendingDeleteIds.addAll(reload);
                    flushPendingDeletes();
                });
                purgeOldTombstones(chatId, sp);
            });
        } catch (java.util.concurrent.RejectedExecutionException ignored) {
            // controller already released
        }
    }

    /**
     * Removes view-once tombstones older than TOMBSTONE_TTL_MS from Firebase so the
     * chat listener / delta sync stops re-downloading them on every open.
     * Local Room rows are kept (the \"Opened\" card stays); the resulting
     * onChildRemoved just soft-deletes the already soft-deleted row.
     * Runs on ioExecutor, at most once per chat per day.
     */
    private void purgeOldTombstones(@NonNull String chatId, @NonNull SharedPreferences sp) {
        try {
            long cutoff = System.currentTimeMillis() - TOMBSTONE_TTL_MS;
            java.util.List<String> ids = com.callx.app.db.AppDatabase.getInstance(appCtx)
                    .messageDao().getViewOnceTombstoneIdsOlderThan(chatId, cutoff, PURGE_BATCH);
            for (String id : ids) {
                DatabaseReference ref = getMessageRef(id);
                if (ref != null) ref.removeValue();
            }
            // Full batch => more remain; leave the timer unset so the next open continues.
            if (ids.size() < PURGE_BATCH) {
                sp.edit().putLong(KEY_PURGE_PREFIX + chatId, System.currentTimeMillis()).apply();
            }
        } catch (Exception ignored) {}
    }

    private void queuePending(@NonNull String msgId) {
        pendingDeleteIds.add(msgId);
        String chatId = delegate.getChatId();
        if (chatId == null) return;
        Memo.invalidate(chatId);   // new pending work -> next open must re-check
        SharedPreferences sp = appCtx.getSharedPreferences(MAINT_PREFS, Context.MODE_PRIVATE);
        synchronized (ChatViewOnceController.class) {
            Set<String> cur = new HashSet<>(sp.getStringSet(KEY_PENDING, new HashSet<>()));
            cur.add(chatId + "|" + msgId);
            sp.edit().putStringSet(KEY_PENDING, cur).apply();
        }
    }

    private void unpersistPending(@NonNull String msgId) {
        String chatId = delegate.getChatId();
        if (chatId == null) return;
        SharedPreferences sp = appCtx.getSharedPreferences(MAINT_PREFS, Context.MODE_PRIVATE);
        synchronized (ChatViewOnceController.class) {
            Set<String> cur = new HashSet<>(sp.getStringSet(KEY_PENDING, new HashSet<>()));
            if (cur.remove(chatId + "|" + msgId)) {
                sp.edit().putStringSet(KEY_PENDING, cur).apply();
            }
        }
    }

    /**
     * Returns true if this message is view-once AND not yet opened.
     * Used by adapter to render the "View Once" badge.
     */
    public static boolean isViewOnce(@Nullable Message m) {
        return m != null && Boolean.TRUE.equals(m.viewOnce);
    }

    /**
     * Returns true if message was view-once and has already been opened/deleted/expired/revoked.
     * Adapter uses this to render the post-view bubble state.
     */
    public static boolean isExpired(@Nullable Message m) {
        if (m == null || !Boolean.TRUE.equals(m.viewOnce)) return false;
        return STATE_OPENED.equals(m.viewOnceState)
                || STATE_DELETED.equals(m.viewOnceState)
                || STATE_EXPIRED.equals(m.viewOnceState)
                || STATE_REVOKED.equals(m.viewOnceState)
                || Boolean.TRUE.equals(m.deleted);
    }

    /**
     * Returns true if message was revoked by sender before receiver opened it.
     * Adapter uses this to show "Removed" bubble to receiver.
     */
    public static boolean isRevoked(@Nullable Message m) {
        if (m == null || !Boolean.TRUE.equals(m.viewOnce)) return false;
        return STATE_REVOKED.equals(m.viewOnceState);
    }

    /**
     * Returns true if the expiry timer ran out before receiver opened.
     * Adapter uses this to show "Expired" bubble to receiver.
     */
    public static boolean isTimerExpired(@Nullable Message m) {
        if (m == null || !Boolean.TRUE.equals(m.viewOnce)) return false;
        return STATE_EXPIRED.equals(m.viewOnceState);
    }

    /**
     * Feature 7 — Expiry timer ran out.
     * Called by a scheduled background check (e.g. WorkManager / alarm) when
     * System.currentTimeMillis() >= message.viewOnceExpiresAt and the message
     * is still in STATE_SENT (not yet opened).
     *
     * Sets viewOnceState = "expired" on Firebase + permanently wipes content.
     * Receiver will see "Expired" bubble; sender sees it too.
     */
    public void markExpiredByTimer(@NonNull String messageId) {
        DatabaseReference msgRef = getMessageRef(messageId);
        if (msgRef == null) {
            queuePending(messageId);
            return;
        }

        Map<String, Object> updates = new HashMap<>();
        updates.put(FIELD_VIEW_ONCE_STATE, STATE_EXPIRED);
        updates.put(FIELD_DELETED,         true);
        updates.put(FIELD_TEXT,            "");
        updates.put(FIELD_MEDIA_URL,       null);
        updates.put(FIELD_THUMBNAIL_URL,   null);
        updates.put("fileName",            null);
        updates.put(FIELD_MEDIA_ITEMS,      null);

        msgRef.updateChildren(updates, (error, ref) -> {
            if (error != null) {
                queuePending(messageId);
            }
        });

        // Reflect locally immediately
        softDeleteLocally(messageId, STATE_EXPIRED);
    }

    /**
     * Feature 8 — Sender revokes the message before receiver opens it.
     * Called when sender long-presses the pending lock bubble and confirms revoke.
     *
     * Sets viewOnceState = "revoked" on Firebase + permanently wipes content.
     * Receiver will see "Removed" bubble.
     *
     * @param messageId  The view-once message to revoke.
     * @param onSuccess  Runs on main thread after Firebase write succeeds (optional).
     * @param onFailure  Runs on main thread if Firebase write fails (optional).
     */
    public void revokeViewOnce(@NonNull String messageId,
                               @Nullable Runnable onSuccess,
                               @Nullable Runnable onFailure) {
        DatabaseReference msgRef = getMessageRef(messageId);
        if (msgRef == null) {
            queuePending(messageId);
            if (onFailure != null) mainHandler.post(onFailure);
            return;
        }

        Map<String, Object> updates = new HashMap<>();
        updates.put(FIELD_VIEW_ONCE_STATE, STATE_REVOKED);
        updates.put(FIELD_DELETED,         true);
        updates.put(FIELD_TEXT,            "");
        updates.put(FIELD_MEDIA_URL,       null);
        updates.put(FIELD_THUMBNAIL_URL,   null);
        updates.put("fileName",            null);
        updates.put(FIELD_MEDIA_ITEMS,      null);

        msgRef.updateChildren(updates, (error, ref) -> {
            if (error != null) {
                queuePending(messageId);
                if (onFailure != null) mainHandler.post(onFailure);
            } else {
                if (onSuccess != null) mainHandler.post(onSuccess);
            }
        });

        // Reflect locally immediately
        softDeleteLocally(messageId, STATE_REVOKED);
    }

    public void release() {
        mainHandler.removeCallbacksAndMessages(null);
        synchronized (this) {
        }
        disableSecureWindow();
        currentlyViewingId = null;
    }

    // ─────────────────────────────────────────────────────────────────────
    // PRIVATE — State machine
    // ─────────────────────────────────────────────────────────────────────

    /**
     * Receiver closed the viewer: ONE updateChildren() that records openedAt,
     * flips state to deleted and wipes all content (text, media, thumbnail,
     * fileName, mediaItems). Replaces the old markOpened() + hardDelete pair —
     * one network round-trip and one listener event on the sender instead of two.
     * Node is kept as a tombstone; purgeOldTombstones() removes it after the TTL.
     */
    private void markOpenedAndWipe(@NonNull String msgId) {
        DatabaseReference msgRef = getMessageRef(msgId);
        if (msgRef == null) {
            queuePending(msgId);
            softDeleteLocally(msgId);
            return;
        }

        Map<String, Object> updates = new HashMap<>();
        updates.put(FIELD_OPENED_AT,        ServerValue.TIMESTAMP);
        updates.put(FIELD_VIEW_ONCE_STATE,  STATE_DELETED);
        updates.put(FIELD_DELETED,          true);
        updates.put(FIELD_TEXT,             "");
        updates.put(FIELD_MEDIA_URL,        null);
        updates.put(FIELD_THUMBNAIL_URL,    null);
        updates.put("fileName",             null);
        updates.put(FIELD_MEDIA_ITEMS,      null);

        msgRef.updateChildren(updates, (error, ref) -> {
            if (error != null) queuePending(msgId); // retry on reconnect / next open
        });

        // Mirror in local Room DB immediately (optimistic update)
        softDeleteLocally(msgId);
    }

    /**
     * Schedule hard Firebase delete after DELETE_DELAY_MS.
     * Using mainHandler.postDelayed (single shot, no loop — PERF safe).
     */
    private void scheduleDelete(@NonNull String msgId) {
        mainHandler.postDelayed(() -> hardDeleteFromFirebase(msgId), DELETE_DELAY_MS);
    }

    /**
     * Hard delete from Firebase: wipe text/media fields + mark deleted.
     * Does NOT remove the node entirely — keeps the node as a tombstone
     * so the sender's listener can also react and clean up their local DB.
     *
     * Firebase path: messages/{chatId}/{msgId}
     */
    private void hardDeleteFromFirebase(@NonNull String msgId) {
        DatabaseReference msgRef = getMessageRef(msgId);
        if (msgRef == null) {
            queuePending(msgId); // offline — queue for later
            return;
        }

        Map<String, Object> wipe = new HashMap<>();
        wipe.put(FIELD_DELETED,       true);
        wipe.put(FIELD_VIEW_ONCE_STATE, STATE_DELETED);
        wipe.put(FIELD_TEXT,          "");          // wipe content
        wipe.put(FIELD_MEDIA_URL,     null);        // wipe media
        wipe.put(FIELD_THUMBNAIL_URL, null);        // wipe thumbnail
        wipe.put("fileName",          null);        // wipe file name
        wipe.put(FIELD_MEDIA_ITEMS,    null);        // wipe grouped media (#9 fix)

        msgRef.updateChildren(wipe, (error, ref) -> {
            if (error != null) {
                queuePending(msgId); // retry on reconnect
            }
        });
    }

    /**
     * Soft-delete in Room DB: marks deleted=1, clears text.
     * Runs on background IO thread. Triggers PagingSource invalidation
     * → adapter removes bubble via DiffUtil (no notifyDataSetChanged).
     */
    private void softDeleteLocally(@NonNull String msgId) {
        softDeleteLocally(msgId, STATE_DELETED);
    }

    private void softDeleteLocally(@NonNull String msgId, @NonNull String state) {
        ioExecutor().execute(() -> {
            Activity act = activityRef.get();
            if (act == null) return;
            com.callx.app.db.AppDatabase.getInstance(act)
                    .messageDao()
                    .softDeleteViewOnce(msgId, state);
        });
    }

    // ─────────────────────────────────────────────────────────────────────
    // PRIVATE — Security
    // ─────────────────────────────────────────────────────────────────────

    /** Block screenshots and screen recording during view-once viewing. */
    private void enableSecureWindow() {
        // v1372: intentionally a no-op. The viewer dialog sets FLAG_SECURE on ITS OWN window before show()
        // (ChatActivity#showViewOnceDialog), which is the only window that ever displays view-once content
        // (the chat list only shows the "View Once" card, never the media). Toggling FLAG_SECURE on the
        // activity window forced a window-attribute update + relayout on every open and every close.
    }

    /** Restore normal window after viewer closes. */
    private void disableSecureWindow() {
        // v1372: no-op — see enableSecureWindow(). The dialog window (and its flag) goes away on dismiss.
    }

    // ─────────────────────────────────────────────────────────────────────
    // PRIVATE — Helpers
    // ─────────────────────────────────────────────────────────────────────

    @Nullable
    private DatabaseReference getMessageRef(@NonNull String msgId) {
        String chatId = delegate.getChatId();
        if (chatId == null) return null;
        return FirebaseUtils.getMessagesRef(chatId).child(msgId);
    }

    @Nullable
    private static String resolveId(@NonNull Message m) {
        if (m.messageId != null) return m.messageId;
        return m.id;
    }
}
