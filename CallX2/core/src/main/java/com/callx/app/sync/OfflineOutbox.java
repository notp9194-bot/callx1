package com.callx.app.sync;

import android.content.Context;

import androidx.work.Constraints;
import androidx.work.ExistingWorkPolicy;
import androidx.work.NetworkType;
import androidx.work.OneTimeWorkRequest;
import androidx.work.WorkManager;

import com.callx.app.db.AppDatabase;
import com.callx.app.db.entity.MessageEntity;
import com.callx.app.db.entity.OutboxOperationEntity;
import com.google.gson.Gson;
import com.google.gson.reflect.TypeToken;

import java.lang.reflect.Type;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.TimeUnit;

/**
 * Public entry point for all durable chat writes.
 *
 * Callers optimistically update Room first, then append the intent here.
 * The deterministic operation id makes retries and reconnect callbacks
 * idempotent: the same message can never be sent twice by the queue.
 */
public final class OfflineOutbox {

    public static final String OP_SEND = "send";
    public static final String OP_MEDIA_UPLOAD = "media_upload";
    public static final String OP_EDIT = "edit";
    public static final String OP_DELETE_EVERYONE = "delete_everyone";
    private static final String UNIQUE_WORK = "callx_chat_outbox";
    private static final Gson GSON = new Gson();

    private OfflineOutbox() {}

    /**
     * v1135: message ids whose media is being uploaded IN-PROCESS by the chat screen (online local-first send).
     * OutboxSyncWorker skips media ops for these ids so a handed-off / safety-net op can never double-upload
     * a file the foreground path is still sending.
     */
    private static final java.util.Set<String> FOREGROUND_UPLOADS =
            java.util.concurrent.ConcurrentHashMap.newKeySet();

    public static void markForegroundUpload(String messageId) {
        if (messageId != null) FOREGROUND_UPLOADS.add(messageId);
    }

    public static void unmarkForegroundUpload(String messageId) {
        if (messageId != null) FOREGROUND_UPLOADS.remove(messageId);
    }

    /** v1698: one push per message, whether the chat screen or the worker gets there first. */
    private static final java.util.Set<String> PUSHED =
            java.util.concurrent.ConcurrentHashMap.newKeySet();

    public static boolean claimPush(String messageId) {
        return messageId != null && PUSHED.add(messageId);
    }

    public static boolean isForegroundUpload(String messageId) {
        return messageId != null && FOREGROUND_UPLOADS.contains(messageId);
    }

    /** Safe from any thread (including main): the WorkManager state lookup runs on the bg executor. */
    public static void schedule(Context context) {
        final Context app = context.getApplicationContext();
        com.callx.app.utils.AppBgExecutor.execute(() -> scheduleNow(app));
    }

    /**
     * Network came back (or the app wants an immediate flush): un-park ops that sit behind a long
     * backoff and start the worker right away instead of waiting for WorkManager's own backoff.
     */
    public static void kick(Context context) {
        final Context app = context.getApplicationContext();
        com.callx.app.utils.AppBgExecutor.execute(() -> {
            try {
                AppDatabase.getInstance(app).outboxOperationDao().resetBackoff(System.currentTimeMillis());
            } catch (Exception ignored) {}
            scheduleNow(app);
        });
    }

    /**
     * Must run on a background thread. Policy:
     *  - worker RUNNING  -> do nothing; it re-checks for newly due ops before it finishes (see OutboxSyncWorker).
     *  - worker ENQUEUED / in retry-backoff / none -> REPLACE with a fresh request, so a new message is
     *    never stuck behind an old exponential backoff (the old ExistingWorkPolicy.KEEP did exactly that).
     */
    private static void scheduleNow(Context app) {
        scheduleNow(app, false);
    }

    /** @param expedited the user just shared media: ask Android to start now (normal job if over quota). */
    private static synchronized void scheduleNow(Context app, boolean expedited) {
        WorkManager wm = WorkManager.getInstance(app);
        try {
            java.util.List<androidx.work.WorkInfo> infos =
                    wm.getWorkInfosForUniqueWork(UNIQUE_WORK).get(5, TimeUnit.SECONDS);
            for (androidx.work.WorkInfo info : infos) {
                if (info.getState() == androidx.work.WorkInfo.State.RUNNING) return;
            }
        } catch (Exception ignored) {
            // can't tell -> fall through and (re)enqueue; the worker itself is idempotent
        }
        Constraints constraints = new Constraints.Builder()
                .setRequiredNetworkType(NetworkType.CONNECTED)
                .build();
        OneTimeWorkRequest.Builder builder = new OneTimeWorkRequest.Builder(OutboxSyncWorker.class)
                .setConstraints(constraints)
                .setBackoffCriteria(androidx.work.BackoffPolicy.EXPONENTIAL, 30, TimeUnit.SECONDS)
                .addTag(UNIQUE_WORK);
        if (expedited) {
            builder.setExpedited(androidx.work.OutOfQuotaPolicy.RUN_AS_NON_EXPEDITED_WORK_REQUEST);
        }
        OneTimeWorkRequest request = builder.build();
        wm.enqueueUniqueWork(UNIQUE_WORK, ExistingWorkPolicy.REPLACE, request);
    }

    /**
     * v1696: share-sheet uploads cut off by a process death have no journal row (online sends upload from the
     * chat screen). Hand them to the worker. {@code processStart} keeps this run's own uploads out, so nothing
     * is uploaded twice. 1:1 video is left to tap-to-retry (the worker does not do its thumbnail E2E).
     */
    public static void recoverSharedUploads(Context context, String myUid, long processStart) {
        if (myUid == null || myUid.isEmpty()) return;
        final Context app = context.getApplicationContext();
        com.callx.app.utils.AppBgExecutor.execute(() -> {
            try {
                for (MessageEntity m : AppDatabase.getInstance(app).messageDao().getInterruptedShares(
                        myUid, processStart - TimeUnit.DAYS.toMillis(1), processStart)) {
                    if (isForegroundUpload(m.id)) continue;
                    // HD is never used by share-sheet sends, so the default tier is correct.
                    enqueueMediaUpload(app, m);
                }
            } catch (Exception e) {
                android.util.Log.w("OfflineOutbox", "share recovery failed", e);
            }
        });
    }

    public static void enqueueSend(Context context, MessageEntity message) {
        if (message == null || message.id == null || message.chatId == null) return;
        OutboxOperationEntity op = base(
                "send:" + message.chatId + ":" + message.id,
                message, OP_SEND);
        upsertAndSchedule(context, op);
    }

    /** v1711: how long the chat screen's own write gets before the worker looks at the journal. */
    private static final long BACKUP_DELAY_SECS = 10;

    /**
     * v1711: journal for a message the chat screen is writing right now. The row is stored at once (survives a
     * process death); the worker starts later, so it does not race that write with a transaction of its own.
     */
    public static void enqueueSendBackup(Context context, MessageEntity message) {
        if (message == null || message.id == null || message.chatId == null) return;
        final Context app = context.getApplicationContext();
        final OutboxOperationEntity op = base("send:" + message.chatId + ":" + message.id, message, OP_SEND);
        com.callx.app.utils.AppBgExecutor.execute(() -> {
            AppDatabase.getInstance(app).outboxOperationDao().upsert(op);
            scheduleBackup(app);
        });
    }

    private static synchronized void scheduleBackup(Context app) {
        WorkManager wm = WorkManager.getInstance(app);
        try {
            for (androidx.work.WorkInfo info : wm.getWorkInfosForUniqueWork(UNIQUE_WORK).get(5, TimeUnit.SECONDS)) {
                final androidx.work.WorkInfo.State s = info.getState();
                // A run that is active or fresh in the queue will see this row; one in backoff is replaced.
                if (s == androidx.work.WorkInfo.State.RUNNING
                        || (s == androidx.work.WorkInfo.State.ENQUEUED && info.getRunAttemptCount() == 0)) return;
            }
        } catch (Exception ignored) { }
        wm.enqueueUniqueWork(UNIQUE_WORK, ExistingWorkPolicy.REPLACE,
                new OneTimeWorkRequest.Builder(OutboxSyncWorker.class)
                        .setConstraints(new Constraints.Builder()
                                .setRequiredNetworkType(NetworkType.CONNECTED).build())
                        .setInitialDelay(BACKUP_DELAY_SECS, TimeUnit.SECONDS)
                        .setBackoffCriteria(androidx.work.BackoffPolicy.EXPONENTIAL, 30, TimeUnit.SECONDS)
                        .addTag(UNIQUE_WORK)
                        .build());
    }

    /**
     * v1700: for the worker itself. Writes the send row before returning, so the same run sees it.
     * The async version could land after the run had finished, leaving the message unsent until a later trigger.
     */
    static void enqueueSendFromWorker(Context context, MessageEntity message) {
        if (message == null || message.id == null || message.chatId == null) return;
        AppDatabase.getInstance(context.getApplicationContext()).outboxOperationDao()
                .upsert(base("send:" + message.chatId + ":" + message.id, message, OP_SEND));
    }

    public static void enqueueMediaUpload(Context context, MessageEntity message) {
        enqueueMediaUpload(context, message, false);
    }

    /** @param hd group images are compressed by the worker; true = HD tier. */
    public static void enqueueMediaUpload(Context context, MessageEntity message, boolean hd) {
        if (message == null || message.id == null || message.chatId == null
                || message.mediaLocalPath == null || message.mediaLocalPath.isEmpty()) return;
        OutboxOperationEntity op = base(
                "media:" + message.chatId + ":" + message.id,
                message, OP_MEDIA_UPLOAD);
        op.mediaLocalPath = message.mediaLocalPath;
        op.mediaResourceType = message.mediaResourceType;
        op.mediaFileName = message.fileName;
        if (hd) op.payloadJson = "{\"hd\":true}";
        upsertAndSchedule(context, op);
    }

    /**
     * v1701: several chats sharing one encrypted file. Call off the main thread. Rows and journal entries
     * are written in one transaction, then the worker is scheduled once.
     */
    public static void enqueueSharedUploads(Context context, java.util.List<MessageEntity> messages,
                                            java.util.List<String> payloads) {
        final Context app = context.getApplicationContext();
        final AppDatabase db = AppDatabase.getInstance(app);
        db.runInTransaction(() -> {
            for (int i = 0; i < messages.size(); i++) {
                MessageEntity m = messages.get(i);
                OutboxOperationEntity op = base("media:" + m.chatId + ":" + m.id, m, OP_MEDIA_UPLOAD);
                op.mediaLocalPath = m.mediaLocalPath;
                op.mediaResourceType = m.mediaResourceType;
                op.mediaFileName = m.fileName;
                op.payloadJson = payloads.get(i);
                db.messageDao().insertMessage(m);
                db.outboxOperationDao().upsert(op);
            }
        });
        scheduleNow(app, true);
    }

    /** Share to several chats: already-encrypted text messages, written in one transaction. Off main thread. */
    public static void enqueueSharedSends(Context context, java.util.List<MessageEntity> messages) {
        final Context app = context.getApplicationContext();
        final AppDatabase db = AppDatabase.getInstance(app);
        db.runInTransaction(() -> {
            for (MessageEntity m : messages) {
                db.messageDao().insertMessage(m);
                db.outboxOperationDao().upsert(base("send:" + m.chatId + ":" + m.id, m, OP_SEND));
            }
        });
        scheduleNow(app, true);
    }

    public static void enqueueEdit(Context context, String chatId, String messageId,
                                   String text, long editedAt, String historyJson,
                                   boolean isGroup) {
        if (chatId == null || messageId == null) return;
        Map<String, Object> payload = new HashMap<>();
        payload.put("text", text);
        payload.put("edited", true);
        payload.put("editedAt", editedAt);
        Type listType = new TypeToken<java.util.List<Map<String, Object>>>() {}.getType();
        if (historyJson != null) {
            payload.put("editHistory", GSON.fromJson(historyJson, listType));
        }
        OutboxOperationEntity op = new OutboxOperationEntity();
        op.id = "edit:" + chatId + ":" + messageId;
        op.chatId = chatId;
        op.messageId = messageId;
        op.operationType = OP_EDIT;
        op.payloadJson = GSON.toJson(payload);
        op.isGroup = isGroup;
        op.state = "pending";
        op.nextAttemptAt = 0L;
        op.createdAt = System.currentTimeMillis();
        op.updatedAt = op.createdAt;
        upsertAndSchedule(context, op);
    }

    public static void enqueueDeleteForEveryone(Context context, String chatId,
                                                String messageId, boolean isGroup) {
        if (chatId == null || messageId == null) return;
        OutboxOperationEntity op = new OutboxOperationEntity();
        op.id = "delete:" + chatId + ":" + messageId;
        op.chatId = chatId;
        op.messageId = messageId;
        op.operationType = OP_DELETE_EVERYONE;
        op.isGroup = isGroup;
        op.state = "pending";
        op.nextAttemptAt = 0L;
        op.createdAt = System.currentTimeMillis();
        op.updatedAt = op.createdAt;
        upsertAndSchedule(context, op);
    }

    /**
     * v973: bulk delete-for-everyone. One Room transaction for all ops and ONE scheduleNow() — the per-message
     * enqueueDeleteForEveryone() scheduled N times with ExistingWorkPolicy.REPLACE, cancelling the running
     * worker each time.
     */
    public static void enqueueDeleteForEveryoneBatch(Context context, String chatId,
                                                     java.util.List<String> messageIds, boolean isGroup) {
        if (chatId == null || messageIds == null || messageIds.isEmpty()) return;
        final long now = System.currentTimeMillis();
        final java.util.List<OutboxOperationEntity> ops = new java.util.ArrayList<>(messageIds.size());
        for (String messageId : messageIds) {
            if (messageId == null) continue;
            OutboxOperationEntity op = new OutboxOperationEntity();
            op.id = "delete:" + chatId + ":" + messageId;
            op.chatId = chatId;
            op.messageId = messageId;
            op.operationType = OP_DELETE_EVERYONE;
            op.isGroup = isGroup;
            op.state = "pending";
            op.nextAttemptAt = 0L;
            op.createdAt = now;
            op.updatedAt = now;
            ops.add(op);
        }
        if (ops.isEmpty()) return;
        final Context app = context.getApplicationContext();
        com.callx.app.utils.AppBgExecutor.execute(() -> {
            AppDatabase.getInstance(app).outboxOperationDao().upsertAll(ops);
            scheduleNow(app);
        });
    }

    /** Manual retry resets backoff and exposes the row immediately. */
    public static void retry(Context context, MessageEntity message) {
        if (message == null) return;
        com.callx.app.utils.AppBgExecutor.execute(() -> {
            AppDatabase db = AppDatabase.getInstance(context.getApplicationContext());
            db.messageDao().updateStatus(message.id, "pending");
            enqueueSend(context, message);
        });
    }

    private static OutboxOperationEntity base(String id, MessageEntity message,
                                              String type) {
        OutboxOperationEntity op = new OutboxOperationEntity();
        op.id = id;
        op.chatId = message.chatId;
        op.messageId = message.id;
        op.operationType = type;
        op.isGroup = message.isGroup;
        op.state = "pending";
        op.attemptCount = 0;
        op.nextAttemptAt = 0L;
        op.createdAt = System.currentTimeMillis();
        op.updatedAt = op.createdAt;
        return op;
    }

    private static void upsertAndSchedule(Context context, OutboxOperationEntity op) {
        com.callx.app.utils.AppBgExecutor.execute(() -> {
            com.callx.app.db.dao.OutboxOperationDao dao =
                    AppDatabase.getInstance(context.getApplicationContext()).outboxOperationDao();
            // v1701: a re-queue (app restart recovery, chat retry) must not drop the shared-file info,
            // else every chat would upload its own copy again.
            if (OP_MEDIA_UPLOAD.equals(op.operationType) && op.payloadJson == null) {
                OutboxOperationEntity old = dao.get(op.id);
                if (old != null) op.payloadJson = old.payloadJson;
            }
            dao.upsert(op);
            scheduleNow(context.getApplicationContext());
        });
    }
}