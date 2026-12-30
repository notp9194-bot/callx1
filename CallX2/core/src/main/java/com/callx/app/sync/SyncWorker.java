package com.callx.app.sync;

import android.content.Context;
import android.util.Log;

import androidx.annotation.NonNull;
import androidx.work.BackoffPolicy;
import androidx.work.Constraints;
import androidx.work.Data;
import androidx.work.ExistingPeriodicWorkPolicy;
import androidx.work.NetworkType;
import androidx.work.PeriodicWorkRequest;
import androidx.work.WorkManager;
import androidx.work.Worker;
import androidx.work.WorkerParameters;

import com.callx.app.cache.CacheManager;
import com.callx.app.db.AppDatabase;
import com.callx.app.db.entity.ChatEntity;
import com.callx.app.repository.ChatRepository;
import com.callx.app.utils.FirebaseUtils;
import com.callx.app.utils.SecurityManager;
import com.google.firebase.auth.FirebaseAuth;

import java.util.List;
import java.util.concurrent.TimeUnit;

/**
 * Background Smart Sync Worker.
 *
 * FIX #2 (HIGH): Three problems fixed:
 *
 *   A) No backoff policy:
 *      Old: Result.retry() → WorkManager default LINEAR backoff (30s initial).
 *      New: BackoffPolicy.EXPONENTIAL with 1-minute initial delay → retries
 *           at 1m, 2m, 4m, 8m… up to WorkManager's 5h cap.
 *           Prevents battery drain from tight retry loops on permanent errors
 *           (DB corruption, no auth, no network).
 *
 *   B) No max retry limit:
 *      Old: infinite retry on any exception.
 *      New: getRunAttemptCount() check — after MAX_ATTEMPTS consecutive failures,
 *           returns Result.failure() so WorkManager stops retrying until the
 *           next scheduled period. Prevents perpetual battery drain.
 *
 *   C) Light and Heavy sync ran identical code:
 *      Old: Both PeriodicWorkRequests called the same doWork() blindly.
 *      New: InputData key SYNC_TYPE distinguishes LIGHT vs HEAVY.
 *           LIGHT (15 min): delta sync + predictive preload only (fast).
 *           HEAVY (30 min, WiFi+charging): full cleanup + DB prune + analytics prune.
 */
public class SyncWorker extends Worker {

    private static final String TAG = "SyncWorker";

    // InputData key for sync type
    public static final String KEY_SYNC_TYPE   = "sync_type";
    public static final String TYPE_LIGHT      = "light";
    public static final String TYPE_HEAVY      = "heavy";

    private static final String WORK_NAME_LIGHT = "callx_sync_light";
    private static final String WORK_NAME_HEAVY = "callx_sync_heavy";

    // FIX #2B: max consecutive attempts before giving up until next period
    private static final int MAX_ATTEMPTS = 3;

    public SyncWorker(@NonNull Context context, @NonNull WorkerParameters params) {
        super(context, params);
    }

    @NonNull
    @Override
    public Result doWork() {

        // FIX #2B: stop retrying after MAX_ATTEMPTS consecutive failures
        if (getRunAttemptCount() >= MAX_ATTEMPTS) {
            Log.w(TAG, "Max retry attempts reached — giving up until next period");
            return Result.failure();
        }

        // FIX #2C: differentiate light vs heavy via InputData
        String syncType = getInputData().getString(KEY_SYNC_TYPE);
        boolean isHeavy = TYPE_HEAVY.equals(syncType);

        Log.d(TAG, "SyncWorker started — type=" + syncType
                + " attempt=" + getRunAttemptCount());

        try {
            Context ctx = getApplicationContext();
            CacheManager   cache = CacheManager.getInstance(ctx);
            ChatRepository repo  = ChatRepository.getInstance(ctx);
            AppDatabase    db    = AppDatabase.getInstance(ctx);

            // ── Step 1 (BOTH): Delta sync all known chats ────────────────
            List<ChatEntity> chats = db.chatDao().getAllChatsSync();
            if (chats != null && !chats.isEmpty()) {
                for (ChatEntity chat : chats) {
                    repo.syncMessagesDelta(chat.chatId);
                }
                Log.d(TAG, "Delta sync triggered for " + chats.size() + " chats");
            }

            // ── Step 2 (BOTH): Predictive preload top 3 chats into RAM ───
            cache.preloadTopChats();

            // ── v18 IMPROVEMENT 1+4: Pending messages retry + read receipts flush ──
            // Notification se offline reply kiye the — ab Firebase push karo
            String myUidSync = com.google.firebase.auth.FirebaseAuth.getInstance().getCurrentUser() != null
                    ? com.callx.app.utils.FirebaseUtils.getCurrentUid() : null;

            if (myUidSync != null) {
                // IMPROVEMENT 1: Pending text messages retry (notification reply + chat reply)
                List<com.callx.app.db.entity.MessageEntity> pendingMsgs =
                        db.messageDao().getAllPendingMessages();
                if (pendingMsgs != null) {
                    for (com.callx.app.db.entity.MessageEntity pe : pendingMsgs) {
                        // Sirf text messages retry karo yahan (media alag step mein)
                        if (pe.mediaLocalPath != null && !pe.mediaLocalPath.isEmpty()) continue;
                        boolean isGroup = Boolean.TRUE.equals(pe.isGroup);
                        com.google.firebase.database.DatabaseReference msgRef = isGroup
                            ? FirebaseUtils.getGroupMessagesRef(pe.chatId).child(pe.id)
                            : FirebaseUtils.getMessagesRef(pe.chatId).child(pe.id);
                        java.util.Map<String, Object> m = new java.util.HashMap<>();
                        m.put("id",         pe.id);
                        m.put("senderId",   pe.senderId);
                        m.put("senderName", pe.senderName);
                        String outText = pe.text;
                        // v1686: this retry wrote group text in clear. Encrypt it, or leave it pending.
                        if (isGroup && outText != null && !outText.isEmpty()
                                && (pe.type == null || "text".equals(pe.type))) {
                            try {
                                com.callx.app.utils.GroupE2EManager g = com.callx.app.utils.GroupE2EManager
                                        .getInstance(getApplicationContext());
                                outText = g.encryptGroupMessage(pe.text, pe.chatId);
                                g.cacheOwnPlaintext(pe.id, pe.text);
                            } catch (Exception e) {
                                Log.w(TAG, "group retry not sent, encrypt failed: " + e.getMessage());
                                continue;
                            }
                        }
                        m.put("text",       outText);
                        m.put("type",       pe.type != null ? pe.type : "text");
                        m.put("timestamp",  pe.timestamp);
                        final String finalMsgId = pe.id;
                        msgRef.setValue(m)
                            .addOnSuccessListener(u ->
                                new Thread(() -> db.messageDao().updateStatus(finalMsgId, "sent")).start());
                    }
                    Log.d(TAG, "v18: Pending messages retry — " + pendingMsgs.size() + " msgs");
                }

                // IMPROVEMENT 4: Pending read receipts flush
                List<ChatEntity> pendingReads = db.chatDao().getPendingMarkReadChats();
                if (pendingReads != null) {
                    for (ChatEntity chat : pendingReads) {
                        // Private chat read receipt
                        if ("private".equals(chat.type) && chat.partnerUid != null) {
                            FirebaseUtils.getContactsRef(myUidSync)
                                .child(chat.partnerUid).child("unread").setValue(0)
                                .addOnSuccessListener(u -> {
                                    new Thread(() -> db.chatDao().clearPendingMarkRead(chat.chatId)).start();
                                });
                        } else {
                            // Group unread reset
                            FirebaseUtils.db().getReference("groups")
                                .child(chat.chatId).child("unread").child(myUidSync).setValue(0)
                                .addOnSuccessListener(u -> {
                                    new Thread(() -> db.chatDao().clearPendingMarkRead(chat.chatId)).start();
                                });
                        }
                    }
                    Log.d(TAG, "v18: Pending read receipts flush — " + pendingReads.size() + " chats");
                }
            }

            // ── Step 3 (HEAVY ONLY): Full cleanup + DB prune ─────────────
            if (isHeavy) {
                // GAP FIX (#3 — offline history loss): this used to
                // unconditionally hard-delete every chat down to 200
                // messages on every heavy periodic sync, regardless of
                // whether the device needed the space — the single biggest
                // contributor to "old messages offline nahi milte" since it
                // ran silently in the background with no user action at
                // all. Now gated on real storage pressure (see
                // DeviceStorageUtils) and, when it does trigger, prunes to
                // a much more generous floor (2000) instead of 200 — this
                // stays a genuine last-resort disk-space measure, not a
                // routine history cap.
                if (chats != null) {
                    if (com.callx.app.utils.DeviceStorageUtils.isDeviceStorageLow(ctx)) {
                        for (ChatEntity chat : chats) {
                            repo.pruneOldMessages(chat.chatId, 2000);
                        }
                        Log.d(TAG, "DB pruned for " + chats.size() + " chats (low storage)");
                    } else {
                        Log.d(TAG, "Skipped DB prune for " + chats.size()
                                + " chats — storage not low");
                    }
                }

                // ── AUTO-DELETE ENFORCEMENT ────────────────────────────────
                // User ne jo setting choose ki hai (24h/7d/30d/90d) use ab
                // actually enforce karo — Room se delete karo aur Firebase se bhi
                SecurityManager secMgr = SecurityManager.get(ctx);
                long autoDeleteMs = secMgr.getAutoDeleteMessagesMs();
                if (autoDeleteMs > 0) {
                    long cutoff = System.currentTimeMillis() - autoDeleteMs;

                    // Step A: Room se purane messages delete karo
                    int deletedCount = db.messageDao().deleteMessagesOlderThan(cutoff);
                    Log.d(TAG, "Auto-delete: removed " + deletedCount
                            + " messages older than " + secMgr.getAutoDeleteLabel());

                    // Step B: Firebase se bhi delete karo (agar online hai)
                    String myUid = FirebaseAuth.getInstance().getCurrentUser() != null
                            ? FirebaseUtils.getCurrentUid() : null;
                    if (myUid != null && chats != null) {
                        for (ChatEntity chat : chats) {
                            // Sirf private chats (not groups) — group messages
                            // sirf admin/server delete kar sakta hai
                            if (!"private".equals(chat.type)) continue;
                            FirebaseUtils.getMessagesRef(chat.chatId)
                                .orderByChild("timestamp")
                                .endAt(cutoff)
                                .addListenerForSingleValueEvent(
                                    new com.google.firebase.database.ValueEventListener() {
                                        @Override
                                        public void onDataChange(
                                            @NonNull com.google.firebase.database.DataSnapshot snap) {
                                            for (com.google.firebase.database.DataSnapshot c
                                                    : snap.getChildren()) {
                                                c.getRef().removeValue();
                                            }
                                        }
                                        @Override
                                        public void onCancelled(
                                            @NonNull com.google.firebase.database.DatabaseError e) {}
                                    });
                        }
                        Log.d(TAG, "Auto-delete: Firebase cleanup triggered for "
                                + chats.size() + " chats");
                    }
                }

                // Full cache cleanup: disk expired files + analytics prune
                cache.runFullCleanup();

                // Prune stale user records older than 7 days
                long cutoff7d = System.currentTimeMillis() - 7L * 24 * 60 * 60 * 1000;
                db.userDao().pruneStale(cutoff7d);

                // FIX #3: Call logs prune — sirf last 500 rakho
                // Bina is fix ke table unbounded grow karta rehta tha
                int prunedLogs = db.callLogDao().pruneOldLogs(500);
                if (prunedLogs > 0)
                    Log.d(TAG, "Call logs pruned: " + prunedLogs + " old entries removed");

                // ── v18 IMPROVEMENT 5: Failed media upload retry ──────────
                // Offline mein image/video/file upload fail hua tha — ab retry karo
                List<com.callx.app.db.entity.MessageEntity> failedUploads =
                        db.messageDao().getFailedMediaUploads();
                if (failedUploads != null && !failedUploads.isEmpty()) {
                    Log.d(TAG, "v18: Retrying " + failedUploads.size() + " failed media uploads");
                    for (com.callx.app.db.entity.MessageEntity fe : failedUploads) {
                        android.net.Uri localUri = android.net.Uri.parse(fe.mediaLocalPath);
                        String folder   = Boolean.TRUE.equals(fe.isGroup) ? "callx/group_media" : "callx/media";
                        String resType  = fe.mediaResourceType != null ? fe.mediaResourceType : "auto";
                        final String fId = fe.id;
                        final String fChatId = fe.chatId;
                        final boolean fIsGroup = Boolean.TRUE.equals(fe.isGroup);
                        com.callx.app.utils.CloudinaryUploader.upload(
                            getApplicationContext(), localUri, folder, resType,
                            new com.callx.app.utils.CloudinaryUploader.UploadCallback() {
                                @Override
                                public void onSuccess(com.callx.app.utils.CloudinaryUploader.Result r) {
                                    // Upload success — mediaUrl update karo + Firebase push karo
                                    new Thread(() -> {
                                        com.callx.app.db.entity.MessageEntity updated =
                                            db.messageDao().getMessageById(fId);
                                        if (updated == null) return;
                                        updated.mediaUrl       = r.secureUrl;
                                        updated.thumbnailUrl   = r.thumbnailUrl;
                                        // WhatsApp-style local-first render: for image/video keep
                                        // mediaLocalPath so the sent bubble + full-screen viewer can
                                        // still render the original full-quality local file for as
                                        // long as it's on the phone (see LocalMediaAvailability).
                                        // Other media types (file/audio/doc) still get cleaned up.
                                        if (!"image".equals(updated.type) && !"video".equals(updated.type)) {
                                            updated.mediaLocalPath = null;
                                        }
                                        updated.status         = "sent";
                                        db.messageDao().updateMessage(updated);

                                        // Firebase push
                                        com.google.firebase.database.DatabaseReference ref = fIsGroup
                                            ? FirebaseUtils.getGroupMessagesRef(fChatId).child(fId)
                                            : FirebaseUtils.getMessagesRef(fChatId).child(fId);
                                        java.util.Map<String, Object> upd = new java.util.HashMap<>();
                                        upd.put("mediaUrl",     r.secureUrl);
                                        upd.put("thumbnailUrl", r.thumbnailUrl != null ? r.thumbnailUrl : "");
                                        upd.put("status",       "sent");
                                        ref.updateChildren(upd);
                                        Log.d(TAG, "v18: Media retry success for " + fId);
                                    }).start();
                                }
                                @Override
                                public void onError(String msg) {
                                    Log.w(TAG, "v18: Media retry failed for " + fId + ": " + msg);
                                    // pending rakho — agli HEAVY sync mein retry
                                }
                            });
                    }
                }

                // ── v18 IMPROVEMENT 6: Unread badge Room se sync ─────────
                // Firebase offline hone par badge wrong/0 ho jata tha.
                // Room.ChatEntity.unread already correct hai — kuch extra nahi karna,
                // ChatsFragment LiveData se automatically Room ka badge read karta hai.
                // Yeh comment ensures developers understand intent.
                Log.d(TAG, "v18: Unread badges Room-sourced — no extra sync needed");

                Log.d(TAG, "Heavy sync cleanup complete");
            }

            Log.d(TAG, "SyncWorker finished — type=" + syncType);
            return Result.success();

        } catch (Exception e) {
            Log.e(TAG, "SyncWorker failed (attempt " + getRunAttemptCount() + "): "
                    + e.getMessage(), e);
            // FIX #2A: EXPONENTIAL backoff configured in schedule() below
            return Result.retry();
        }
    }

    // ─────────────────────────────────────────────────────────────────────
    // SCHEDULE — call once from CallxApp.onCreate()
    // ─────────────────────────────────────────────────────────────────────

    /**
     * Schedules two periodic sync workers:
     *
     *  LIGHT — every 15 min, any network.
     *          Does: delta sync + predictive preload.
     *          Fast, minimal battery impact.
     *
     *  HEAVY — every 30 min, WiFi + charging only.
     *          Does: everything LIGHT does + full DB prune + disk cleanup +
     *          analytics prune + stale user purge.
     *
     * FIX #2A: EXPONENTIAL backoff (initial 1 min, doubles per retry, max 5h).
     * FIX #2C: InputData tells doWork() which path to execute.
     */
    public static void schedule(Context ctx) {
        WorkManager wm = WorkManager.getInstance(ctx);

        // ── LIGHT SYNC ────────────────────────────────────────────────────
        Data lightData = new Data.Builder()
                .putString(KEY_SYNC_TYPE, TYPE_LIGHT)
                .build();

        Constraints lightConstraints = new Constraints.Builder()
                .setRequiredNetworkType(NetworkType.CONNECTED)
                .build();

        PeriodicWorkRequest lightSync = new PeriodicWorkRequest.Builder(
                SyncWorker.class, 15, TimeUnit.MINUTES)
                .setConstraints(lightConstraints)
                .setInputData(lightData)
                // FIX #2A: exponential backoff — 1 min initial, doubles per retry
                .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 1, TimeUnit.MINUTES)
                .build();

        wm.enqueueUniquePeriodicWork(
                WORK_NAME_LIGHT,
                ExistingPeriodicWorkPolicy.KEEP,
                lightSync
        );

        // ── HEAVY SYNC (WiFi + charging) ──────────────────────────────────
        Data heavyData = new Data.Builder()
                .putString(KEY_SYNC_TYPE, TYPE_HEAVY)
                .build();

        Constraints heavyConstraints = new Constraints.Builder()
                .setRequiredNetworkType(NetworkType.UNMETERED)
                .setRequiresCharging(true)
                .build();

        PeriodicWorkRequest heavySync = new PeriodicWorkRequest.Builder(
                SyncWorker.class, 30, TimeUnit.MINUTES)
                .setConstraints(heavyConstraints)
                .setInputData(heavyData)
                // FIX #2A: exponential backoff — 1 min initial
                .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 1, TimeUnit.MINUTES)
                .build();

        wm.enqueueUniquePeriodicWork(
                WORK_NAME_HEAVY,
                ExistingPeriodicWorkPolicy.KEEP,
                heavySync
        );

        Log.d(TAG, "SyncWorker scheduled: LIGHT(15min/any) + HEAVY(30min/WiFi+charging)");
    }

    public static void cancel(Context ctx) {
        WorkManager wm = WorkManager.getInstance(ctx);
        wm.cancelUniqueWork(WORK_NAME_LIGHT);
        wm.cancelUniqueWork(WORK_NAME_HEAVY);
    }
}
