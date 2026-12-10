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
        OneTimeWorkRequest request = new OneTimeWorkRequest.Builder(OutboxSyncWorker.class)
                .setConstraints(constraints)
                .setBackoffCriteria(androidx.work.BackoffPolicy.EXPONENTIAL, 30, TimeUnit.SECONDS)
                .addTag(UNIQUE_WORK)
                .build();
        wm.enqueueUniqueWork(UNIQUE_WORK, ExistingWorkPolicy.REPLACE, request);
    }

    public static void enqueueSend(Context context, MessageEntity message) {
        if (message == null || message.id == null || message.chatId == null) return;
        OutboxOperationEntity op = base(
                "send:" + message.chatId + ":" + message.id,
                message, OP_SEND);
        upsertAndSchedule(context, op);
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
            AppDatabase.getInstance(context.getApplicationContext())
                    .outboxOperationDao().upsert(op);
            scheduleNow(context.getApplicationContext());
        });
    }
}