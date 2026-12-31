package com.callx.app.sync;

import android.content.Context;
import android.net.Uri;
import android.os.SystemClock;
import android.util.Log;

import androidx.annotation.NonNull;
import androidx.work.Worker;
import androidx.work.WorkerParameters;

import com.callx.app.db.AppDatabase;
import com.callx.app.db.entity.MessageEntity;
import com.callx.app.db.entity.OutboxOperationEntity;
import com.callx.app.models.Message;
import com.callx.app.utils.CloudinaryUploader;
import com.callx.app.utils.FirebaseUtils;
import com.callx.app.utils.ImageCompressor;
import com.callx.app.utils.MediaCache;
import com.callx.app.utils.MediaItemsJsonUtil;
import com.callx.app.utils.MessageEntityMapper;
import com.callx.app.utils.VideoInlineThumb;
import com.google.firebase.database.DatabaseReference;
import com.google.android.gms.tasks.Task;
import com.google.gson.Gson;
import com.google.gson.reflect.TypeToken;

import java.io.File;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicIntegerArray;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/**
 * Process-death-safe chat outbox.
 *
 * One operation is marked processing before it touches the network. Success
 * deletes the journal row; failure leaves it with exponential nextAttemptAt.
 * Replaying an operation is safe because sends are create-if-absent transactions on the original
 * message id and edits/deletes are deterministic updateChildren calls.
 */
public class OutboxSyncWorker extends Worker {

    private static final String TAG = "OutboxSyncWorker";
    private static final int BATCH_SIZE = 40;
    private static final int MAX_ATTEMPTS = 10;
    /** Upload is aborted when no progress was reported for this long (replaces the old flat 2-minute cap). */
    private static final long UPLOAD_STALL_MS = TimeUnit.SECONDS.toMillis(90);
    /** Hard cap per file; also the cap when the uploader never reports progress (e.g. dedup / unknown size). */
    private static final long UPLOAD_MAX_MS = TimeUnit.MINUTES.toMillis(10);
    private static final long UPLOAD_NO_PROGRESS_MAX_MS = TimeUnit.MINUTES.toMillis(5);
    private static final Gson GSON = new Gson();

    public OutboxSyncWorker(@NonNull Context context, @NonNull WorkerParameters params) {
        super(context, params);
    }

    /** v1708: needed for expedited work below Android 12. */
    @NonNull
    @Override
    public androidx.work.ForegroundInfo getForegroundInfo() {
        return OutboxNotifier.progress(getApplicationContext(), 0, 1);
    }

    @NonNull
    @Override
    public Result doWork() {
        // v1700: drain in one run. Result.retry() waits 30 s or more, which a send queued by an upload
        // should not have to sit through. Stops on failure, or when a pass completes nothing.
        Result result;
        int passes = 0;
        do {
            runAgain = false;
            result = runBatch();
        } while (runAgain && !isStopped() && ++passes < 50);
        return result;
    }

    private boolean runAgain;
    // v1709: more lanes on unmetered networks. CloudinaryUploader itself runs at most 4 uploads at once.

    private Result runBatch() {
        AppDatabase db = AppDatabase.getInstance(getApplicationContext());
        long now = System.currentTimeMillis();
        OutboxAudioE2E.sweepOrphans(getApplicationContext());   // week-old ciphertext nobody will upload
        db.outboxOperationDao().recoverStaleProcessing(
                now - TimeUnit.MINUTES.toMillis(5), now);
        List<OutboxOperationEntity> operations =
                db.outboxOperationDao().getDue(now, BATCH_SIZE);
        if (operations == null || operations.isEmpty()) return Result.success();

        boolean hadFailure = false;
        int completed = 0;
        final java.util.Set<String> handled = new java.util.HashSet<>();
        final boolean unmetered = SharedVideoUpload.isUnmetered(getApplicationContext());
        final ExecutorService pool = Executors.newFixedThreadPool(unmetered ? 4 : 3);
        final ExecutorService videoPool = Executors.newFixedThreadPool(unmetered ? 3 : 2);
        // Both pools report into one queue.
        final java.util.concurrent.BlockingQueue<java.util.concurrent.Future<Boolean>> results =
                new java.util.concurrent.LinkedBlockingQueue<>();
        final java.util.concurrent.CompletionService<Boolean> lanes =
                new java.util.concurrent.ExecutorCompletionService<>(pool, results);
        final java.util.concurrent.CompletionService<Boolean> videoLanes =
                new java.util.concurrent.ExecutorCompletionService<>(videoPool, results);
        try {
            int running = submitUploads(operations, db, lanes, videoLanes, handled);
            int finished = 0;
            if (running > 0) showProgress(0, running);
            while (running > 0) {
                java.util.concurrent.Future<Boolean> f = lanes.poll(300, TimeUnit.MILLISECONDS);
                if (f != null) {
                    running--;
                    finished++;
                    if (running > 0) showProgress(finished, finished + running);
                    if (f.get()) completed++; else hadFailure = true;
                }
                // v1702: the share screen queues file by file; a later file must not wait for this one.
                if (!isStopped()) {
                    running += submitUploads(db.outboxOperationDao()
                            .getDue(System.currentTimeMillis(), BATCH_SIZE), db, lanes, videoLanes, handled);
                }
            }
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
            return Result.retry();
        } catch (java.util.concurrent.ExecutionException ee) {
            Log.w(TAG, "Parallel upload failed", ee);
            hadFailure = true;
        } finally {
            pool.shutdownNow();
            videoPool.shutdownNow();
        }
        // v1702: different chats send side by side; inside one chat the order stays.
        final int[] sent = sendAcrossChats(operations, db, handled);
        completed += sent[0];
        if (sent[1] > 0) hadFailure = true;
        for (OutboxOperationEntity op : operations) {
            if (isStopped()) return Result.retry();
            if (handled.contains(op.id)) continue;
            if (sent[1] > 0 && !OfflineOutbox.OP_MEDIA_UPLOAD.equals(op.operationType)) continue;
            // The foreground send path deletes the journal row once Firebase acked it; re-check so we
            // never replay a send that already succeeded in the meantime.
            if (db.outboxOperationDao().get(op.id) == null) continue;
            // Ordering: an edit / delete-for-everyone must never run before its message has actually been
            // delivered — updateChildren() on a missing node would create a stray partial message.
            if ((OfflineOutbox.OP_EDIT.equals(op.operationType)
                    || OfflineOutbox.OP_DELETE_EVERYONE.equals(op.operationType))
                    && op.messageId != null
                    && db.outboxOperationDao().countPendingSendFor(op.messageId) > 0) {
                continue;   // stays pending; picked up again once the send op is gone
            }
            // v1135: the chat screen is uploading this very file in-process (online local-first send): leave the row
            // untouched, it is only a safety net / hand-off. If the foreground upload fails it releases the mark.
            if (OfflineOutbox.OP_MEDIA_UPLOAD.equals(op.operationType)
                    && OfflineOutbox.isForegroundUpload(op.messageId)) {
                continue;
            }
            // v1704: a video compress + upload can outlast the background time limit.
            if (OfflineOutbox.OP_MEDIA_UPLOAD.equals(op.operationType)) showProgress(0, 1);
            int attempt = op.attemptCount + 1;
            db.outboxOperationDao().updateAttempt(
                    op.id, "processing", attempt, Long.MAX_VALUE,
                    System.currentTimeMillis(), null);
            try {
                boolean success = process(op, db);
                if (success) {
                    db.outboxOperationDao().delete(op.id);
                    completed++;
                } else {
                    fail(op, attempt, "network operation did not complete", db);
                    hadFailure = true;
                    // Firebase write timed out => the connection is bad. Don't burn 45s per remaining op
                    // (head-of-line blocking); stop the batch and retry later. A failed media upload is
                    // file/CDN specific, so later text messages are still allowed to go out.
                    if (!OfflineOutbox.OP_MEDIA_UPLOAD.equals(op.operationType)) break;
                }
            } catch (InterruptedException ie) {
                // Worker cancelled/replaced mid-op: release the row untouched instead of counting an attempt.
                Thread.currentThread().interrupt();
                db.outboxOperationDao().updateAttempt(
                        op.id, "pending", op.attemptCount, System.currentTimeMillis(),
                        System.currentTimeMillis(), null);
                return Result.retry();
            } catch (Exception e) {
                Log.w(TAG, "Operation failed: " + op.id, e);
                fail(op, attempt, e.getMessage(), db);
                hadFailure = true;
            }
        }
        // Ops enqueued while this run was busy were skipped by OfflineOutbox.scheduleNow() (worker RUNNING);
        // pick them up here instead of leaving them parked until the next app start / enqueue.
        boolean moreDue = db.outboxOperationDao().countDue(System.currentTimeMillis()) > 0;
        runAgain = moreDue && !hadFailure && completed > 0;
        return hadFailure || operations.size() == BATCH_SIZE || moreDue
                ? Result.retry() : Result.success();
    }

    /** Keeps the upload alive as a foreground job. If Android refuses, it simply stays a normal job. */
    private void showProgress(int done, int total) {
        try {
            setForegroundAsync(OutboxNotifier.progress(getApplicationContext(), done, total));
        } catch (Exception e) {
            Log.w(TAG, "No foreground for upload", e);
        }
    }

    /**
     * Media uploads not yet taken. The first op of each shared file goes ahead of its copies.
     * @return number of jobs submitted.
     */
    private int submitUploads(List<OutboxOperationEntity> due, AppDatabase db,
                              java.util.concurrent.CompletionService<Boolean> lanes,
                              java.util.concurrent.CompletionService<Boolean> videoLanes,
                              java.util.Set<String> handled) {
        if (due == null) return 0;
        final List<OutboxOperationEntity> first = new ArrayList<>();
        final List<OutboxOperationEntity> copies = new ArrayList<>();
        final java.util.Set<String> files = new java.util.HashSet<>();
        // Copies of one shared video / group file run as one job, after the op that uploads it.
        final Map<String, List<OutboxOperationEntity>> jobs = new java.util.LinkedHashMap<>();
        final java.util.Set<String> videoJobs = new java.util.HashSet<>();
        for (OutboxOperationEntity op : due) {
            if (!OfflineOutbox.OP_MEDIA_UPLOAD.equals(op.operationType) || handled.contains(op.id)
                    || OfflineOutbox.isForegroundUpload(op.messageId)) continue;
            MessageEntity m = db.messageDao().getMessageById(op.messageId);
            if (m == null) continue;
            final boolean video = "video".equals(m.type);
            final boolean album = "multi_media".equals(m.type) && Boolean.TRUE.equals(op.isGroup);
            if (!(video || album || "image".equals(m.type) || "file".equals(m.type)
                    || "audio".equals(m.type))) continue;
            handled.add(op.id);
            // Ops of one shared file carry the same payload.
            final boolean reuse = op.payloadJson != null && (op.payloadJson.contains("\"shareVideo\"")
                    || op.payloadJson.contains("\"shareRaw\""));
            if (video || reuse) {
                final String key = reuse ? op.payloadJson : op.id;
                List<OutboxOperationEntity> list = jobs.get(key);
                if (list == null) jobs.put(key, list = new ArrayList<>());
                list.add(op);
                if (video) videoJobs.add(key);
                continue;
            }
            boolean copy = op.payloadJson != null && op.payloadJson.contains("\"shareEnc\"")
                    && !files.add(op.payloadJson);
            (copy ? copies : first).add(op);
        }
        first.addAll(copies);
        for (OutboxOperationEntity op : first) lanes.submit(() -> runUpload(op, db) && sendNow(op, db));
        for (Map.Entry<String, List<OutboxOperationEntity>> job : jobs.entrySet()) {
            final String key = job.getKey();
            final List<OutboxOperationEntity> ops = job.getValue();
            (videoJobs.contains(key) ? videoLanes : lanes).submit(() -> {
                Object fresh = new Object();
                Object lock = SHARE_LOCKS.putIfAbsent(key, fresh);
                if (lock == null) lock = fresh;
                // A batch limit can split the copies over two jobs: the second waits, then reuses the URL.
                synchronized (lock) {
                    for (OutboxOperationEntity op : ops) {
                        // Failed: the other copies stay pending for the retry.
                        if (!runUpload(op, db) || !sendNow(op, db)) return false;
                    }
                }
                return true;
            });
        }
        return first.size() + jobs.size();
    }

    /** v1706: the other groups sharing this file take the finished upload; their own ops then only send. */
    private void fillSharedRaw(OutboxOperationEntity op, MessageEntity done, AppDatabase db) {
        if (op.payloadJson == null || !op.payloadJson.contains("\"shareRaw\"")) return;
        try {
            final org.json.JSONArray ids = new org.json.JSONObject(op.payloadJson).getJSONArray("ids");
            for (int i = 0; i < ids.length(); i++) {
                final MessageEntity other = db.messageDao().getMessageById(ids.getString(i));
                if (other == null || other.id.equals(done.id)
                        || (other.mediaUrl != null && !other.mediaUrl.isEmpty())
                        || db.outboxOperationDao().get("media:" + other.chatId + ":" + other.id) == null) continue;
                other.mediaUrl = done.mediaUrl;
                other.thumbnailUrl = done.thumbnailUrl;
                other.mediaItemsJson = done.mediaItemsJson;
                other.mediaWidth = done.mediaWidth;
                other.mediaHeight = done.mediaHeight;
                other.duration = done.duration;
                other.fileSize = done.fileSize;
                db.messageDao().insertMessage(other);
            }
        } catch (org.json.JSONException e) {
            Log.w(TAG, "Bad shared file info", e);   // each group then uploads its own copy
        }
    }

    private static final java.util.concurrent.ConcurrentHashMap<String, Object> CHAT_LOCKS =
            new java.util.concurrent.ConcurrentHashMap<>();

    /**
     * v1703: send a message as soon as its own upload is done, without waiting for the other uploads.
     * Arrival order may differ from pick order; chats sort by timestamp, so it shows in the right place.
     * One send at a time per chat, so the chat-list row is not overwritten by an older message.
     * false = the send failed and stays queued for the retry.
     */
    private boolean sendNow(OutboxOperationEntity upload, AppDatabase db) {
        if (isStopped() || upload.chatId == null) return true;   // the next pass picks it up
        Object fresh = new Object();
        Object lock = CHAT_LOCKS.putIfAbsent(upload.chatId, fresh);
        if (lock == null) lock = fresh;
        synchronized (lock) {
            OutboxOperationEntity send = db.outboxOperationDao()
                    .get("send:" + upload.chatId + ":" + upload.messageId);
            if (send == null || !"pending".equals(send.state)
                    || send.nextAttemptAt > System.currentTimeMillis()) return true;
            return runUpload(send, db);
        }
    }

    /** @return {sent, failed}. Does nothing unless sends for 2+ chats are waiting. */
    private int[] sendAcrossChats(List<OutboxOperationEntity> operations, AppDatabase db,
                                  java.util.Set<String> handled) {
        final Map<String, List<OutboxOperationEntity>> chats = new java.util.LinkedHashMap<>();
        for (OutboxOperationEntity op : operations) {
            if (!OfflineOutbox.OP_SEND.equals(op.operationType) || op.chatId == null) continue;
            List<OutboxOperationEntity> list = chats.get(op.chatId);
            if (list == null) chats.put(op.chatId, list = new ArrayList<>());
            list.add(op);
        }
        if (chats.size() < 2) return new int[]{0, 0};
        final java.util.concurrent.atomic.AtomicInteger ok = new java.util.concurrent.atomic.AtomicInteger();
        final java.util.concurrent.atomic.AtomicInteger bad = new java.util.concurrent.atomic.AtomicInteger();
        final List<Callable<Void>> jobs = new ArrayList<>();
        for (List<OutboxOperationEntity> list : chats.values()) {
            for (OutboxOperationEntity op : list) handled.add(op.id);
            jobs.add(() -> {
                for (OutboxOperationEntity op : list) {
                    // One timeout means a bad connection: the rest stay pending for the retry.
                    if (isStopped() || bad.get() > 0) break;
                    if (db.outboxOperationDao().get(op.id) == null) continue;
                    if (runUpload(op, db)) ok.incrementAndGet(); else bad.incrementAndGet();
                }
                return null;
            });
        }
        final ExecutorService pool = Executors.newFixedThreadPool(Math.min(5, jobs.size()));
        try {
            pool.invokeAll(jobs);
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
        } finally {
            pool.shutdownNow();
        }
        return new int[]{ok.get(), bad.get()};
    }

    /** One media or send op on a lane; same bookkeeping as the serial loop. false = failed. */
    private boolean runUpload(OutboxOperationEntity op, AppDatabase db) {
        if (db.outboxOperationDao().get(op.id) == null) return true;
        final int attempt = op.attemptCount + 1;
        db.outboxOperationDao().updateAttempt(
                op.id, "processing", attempt, Long.MAX_VALUE, System.currentTimeMillis(), null);
        try {
            if (process(op, db)) {
                db.outboxOperationDao().delete(op.id);
                return true;
            }
            fail(op, attempt, "network operation did not complete", db);
        } catch (InterruptedException ie) {
            db.outboxOperationDao().updateAttempt(op.id, "pending", op.attemptCount,
                    System.currentTimeMillis(), System.currentTimeMillis(), null);
        } catch (Exception e) {
            Log.w(TAG, "Operation failed: " + op.id, e);
            fail(op, attempt, e.getMessage(), db);
        }
        return false;
    }

    private boolean process(OutboxOperationEntity op, AppDatabase db) throws Exception {
        if (OfflineOutbox.OP_MEDIA_UPLOAD.equals(op.operationType)) {
            final long from = android.os.SystemClock.elapsedRealtime();
            final boolean ok = uploadMedia(op, db);
            if (op.mediaLocalPath != null && op.mediaLocalPath.contains("/shared_in/")) {
                Log.i("ShareTiming", "compress + upload + send=" + (android.os.SystemClock.elapsedRealtime() - from)
                        + "ms ok=" + ok);
            }
            return ok;
        }
        MessageEntity entity = db.messageDao().getMessageById(op.messageId);
        if (OfflineOutbox.OP_SEND.equals(op.operationType)) {
            if (entity == null) return true;
            return sendMessage(op, entity, db);
        }
        DatabaseReference ref = messageRef(op);
        if (OfflineOutbox.OP_EDIT.equals(op.operationType)) {
            Map<String, Object> payload = GSON.fromJson(
                    op.payloadJson, new TypeToken<Map<String, Object>>() {}.getType());
            return await(ref.updateChildren(payload));
        }
        if (OfflineOutbox.OP_DELETE_EVERYONE.equals(op.operationType)) {
            Map<String, Object> payload = new HashMap<>();
            payload.put("deleted", true);
            payload.put("text", "");
            payload.put("deletedAt", System.currentTimeMillis());
            return await(ref.updateChildren(payload));
        }
        return true;
    }

    private boolean sendMessage(OutboxOperationEntity op, MessageEntity entity,
                                AppDatabase db) throws Exception {
        // Re-read: the foreground path may have delivered it (and the recipient may already have
        // delivered/read it) between getDue() and now.
        MessageEntity fresh = db.messageDao().getMessageById(entity.id);
        if (fresh == null) return true;
        if (isDelivered(fresh.status)) return true;

        Message message = MessageEntityMapper.toModel(entity);
        if (message == null) return true;
        String wireText = entity.wireText;
        String plainText = message.text;
        // Message.e2eWireText is @Exclude, so temporarily swapping text is the
        // only way to preserve the existing encrypted wire format here.
        if (wireText != null && !wireText.isEmpty()) message.text = wireText;
        boolean success;
        final boolean[] created = {false};   // v1698: true only if this run wrote the node
        // v873: same wire hygiene as ChatMessageSender#firebasePushMessage.
        final String[] thumbBackup = VideoInlineThumb.stripForWire(message);
        // The reply-quote thumbnail is encrypted per-send by ChatMessageSender (needs the partner
        // session). This background path can't, so it never writes it in clear: dropped here.
        final String replyThumb = message.replyToThumbBase64;
        if (replyThumb != null && !com.callx.app.utils.E2EEncryptionManager.isEncrypted(replyThumb)) {
            message.replyToThumbBase64 = null;
        }
        try {
            success = createIfAbsent(messageRef(op), message, created);
        } finally {
            message.replyToThumbBase64 = replyThumb;
            message.text = plainText;
            VideoInlineThumb.restoreAfterWire(message, thumbBackup);
        }
        if (success) {
            db.messageDao().updateStatus(entity.id, "sent");
            final boolean group = op.isGroup != null && op.isGroup;
            if (!group) updateContactRows(entity);
            if (created[0]) notifyRecipients(entity, message, wireText, group);
        }
        return success;
    }

    /**
     * 1:1 chat-list row (preview + tick) for a message this worker delivered. Skipped when the row
     * already holds this message or a newer one, so the foreground send is never counted twice.
     * Best effort: a failure here must not re-send the message.
     */
    private static void updateContactRows(MessageEntity e) throws InterruptedException {
        if (e.chatId == null || e.senderId == null || e.timestamp == null) return;
        String[] ids = e.chatId.split("_", 2);
        if (ids.length != 2) return;
        String partner = e.senderId.equals(ids[0]) ? ids[1] : ids[0];
        try {
            com.google.firebase.database.DataSnapshot at = com.google.android.gms.tasks.Tasks.await(
                    FirebaseUtils.getContactsRef(e.senderId).child(partner).get(),
                    15, TimeUnit.SECONDS);
            Long last = at.child("lastMessageAt").getValue(Long.class);
            final String state = at.child("lastMessageStatus").getValue(String.class);
            // Same time + clock/failed = the placeholder row of this very message: replace it.
            final boolean placeholder = com.callx.app.utils.ShareRowState.PENDING.equals(state)
                    || com.callx.app.utils.ShareRowState.FAILED.equals(state);
            if (last != null && (last > e.timestamp || (last.equals(e.timestamp) && !placeholder))) return;
            Map<String, Object> row = new HashMap<>();
            row.put("lastMessage", rowPreview(e));
            row.put("lastMessageAt", e.timestamp);
            row.put("lastMessageType", e.type != null ? e.type : "text");
            row.put("lastMessageSenderUid", e.senderId);
            row.put("lastMessageStatus", "sent");
            row.put("lastMessageId", e.id);
            FirebaseUtils.pushContactRows(e.senderId, partner, row, true);
        } catch (java.util.concurrent.ExecutionException
                | java.util.concurrent.TimeoutException ex) {
            Log.w(TAG, "Chat row update skipped: " + e.id, ex);
        }
    }

    /**
     * v1698: a message sent from here used to reach the chat with no push (and, for groups, no list row).
     * The push carries only the wire envelope or the same lock label as the row, never plaintext of an
     * encrypted message. Best effort: a failure must not re-send the message.
     */
    private void notifyRecipients(MessageEntity e, Message message, String wireText, boolean group) {
        try {
            if (e.chatId == null || e.senderId == null || !OfflineOutbox.claimPush(e.id)) return;
            final String type = e.type != null ? e.type : "text";
            final String name = FirebaseUtils.getCurrentName();
            final boolean encrypted = wireText != null && !wireText.isEmpty();
            final String preview = rowPreview(e);
            if (group) {
                if (e.timestamp != null) {
                    Map<String, Object> row = new HashMap<>();
                    row.put("lastMessage", preview);
                    row.put("lastMessageAt", e.timestamp);
                    row.put("lastMessageType", type);
                    row.put("lastMessageSenderUid", e.senderId);
                    row.put("lastMessageStatus", "sent");
                    row.put("lastMessageId", e.id);
                    com.google.firebase.database.DataSnapshot at = com.google.android.gms.tasks.Tasks.await(
                            FirebaseUtils.getGroupsRef().child(e.chatId).child("lastMessageAt").get(),
                            15, TimeUnit.SECONDS);
                    Long last = at.getValue(Long.class);
                    if (last == null || last < e.timestamp) {
                        FirebaseUtils.getGroupsRef().child(e.chatId).updateChildren(row);
                    }
                }
                com.callx.app.utils.PushNotify.notifyGroupRich(e.chatId, e.senderId, name, "", e.id,
                        type, preview, "", com.callx.app.utils.PushNotify.cardFields(message, encrypted));
                return;
            }
            String[] ids = e.chatId.split("_", 2);
            if (ids.length != 2) return;
            String partner = e.senderId.equals(ids[0]) ? ids[1] : ids[0];
            com.callx.app.utils.PushNotify.notifyMessage(partner, e.senderId, name, e.chatId, e.id,
                    encrypted ? wireText : preview, type, e.mediaUrl != null ? e.mediaUrl : "", false,
                    com.callx.app.utils.PushNotify.cardFields(message, encrypted));
        } catch (Exception ex) {
            Log.w(TAG, "Push after background send skipped: " + e.id, ex);
        }
    }

    private static String rowPreview(MessageEntity e) {
        if (e.wireText != null && !e.wireText.isEmpty()) return "\uD83D\uDD12 Message";
        if (Boolean.TRUE.equals(e.viewOnce)) return "View once message";
        String type = e.type != null ? e.type : "text";
        switch (type) {
            case "text":  return e.text != null ? e.text : "";
            case "image": return "\uD83D\uDCF7 Photo";
            case "video": return "\uD83C\uDFAC Video";
            case "multi_media": return "\uD83D\uDCF7 Photos";
            case "contact": return "\uD83D\uDCC7 " + (e.contactName != null ? e.contactName : "");
            case "invite_share": return com.callx.app.utils.InviteShare.preview(e.text);
            case "audio": return "\uD83C\uDFA4 Voice message";
            default:      return "Attachment";
        }
    }

    private static boolean isDelivered(String status) {
        return "sent".equals(status) || "delivered".equals(status)
                || "read".equals(status) || "seen".equals(status);
    }

    /**
     * Writes the message only if the node does not exist yet. A plain setValue() would overwrite
     * fields the recipient already wrote (delivered/read ticks, reactions) when the foreground send
     * and this worker both go out for the same message id. If the node exists, the send already
     * happened, which counts as success.
     */
    private static boolean createIfAbsent(DatabaseReference ref, Message message, boolean[] created)
            throws InterruptedException {
        final CountDownLatch latch = new CountDownLatch(1);
        final boolean[] exists = {false};
        final boolean[] ok = {false};
        ref.runTransaction(new com.google.firebase.database.Transaction.Handler() {
            @NonNull @Override
            public com.google.firebase.database.Transaction.Result doTransaction(
                    @NonNull com.google.firebase.database.MutableData data) {
                exists[0] = data.getValue() != null;
                if (exists[0]) return com.google.firebase.database.Transaction.abort();
                data.setValue(message);
                return com.google.firebase.database.Transaction.success(data);
            }
            @Override
            public void onComplete(com.google.firebase.database.DatabaseError error,
                                   boolean committed,
                                   com.google.firebase.database.DataSnapshot snapshot) {
                ok[0] = error == null && (committed || exists[0]);
                latch.countDown();
            }
        }, false);
        latch.await(45, TimeUnit.SECONDS);
        created[0] = ok[0] && !exists[0];
        return ok[0];
    }

    private boolean uploadMedia(OutboxOperationEntity op, AppDatabase db) throws Exception {
        MessageEntity entity = db.messageDao().getMessageById(op.messageId);
        if (entity == null) return true;
        if ("multi_media".equals(entity.type) && Boolean.TRUE.equals(op.isGroup)) return uploadAlbum(op, entity, db);
        String localPath = entity.mediaLocalPath != null
                ? entity.mediaLocalPath : op.mediaLocalPath;
        if (localPath == null || localPath.isEmpty()) {
            MediaFailureReasons.set(entity.id, MediaFailureReasons.FILE_MISSING);
            db.messageDao().updateStatus(entity.id, "failed");
            return true; // permanent local-file loss; manual send is required
        }
        if (op.mediaLocalPath != null && op.mediaLocalPath.contains("/shared_in/")) {
            android.util.Log.i("ShareTiming", "queued->upload start="
                    + (System.currentTimeMillis() - op.createdAt) + "ms");
        }
        if (op.payloadJson != null && op.payloadJson.contains("\"shareEnc\"")) {
            Boolean shared = uploadShared(op, entity, db);
            if (shared != null) return shared;
            // shared ciphertext is gone: fall through, the normal path encrypts again with a fresh key
        }
        final boolean needMain = entity.mediaUrl == null || entity.mediaUrl.isEmpty();
        final boolean needVoice = entity.voiceLocalPath != null && !entity.voiceLocalPath.isEmpty()
                && (entity.voiceUrl == null || entity.voiceUrl.isEmpty());
        try {
            if (needMain || needVoice) {
                // The bubble shows its own spinner ring while "uploading"; progress comes via OutboxProgressBus.
                db.messageDao().updateStatus(entity.id, "uploading");
                entity.status = "uploading";
            }
            // v1699: video is compressed like on the chat screen (1:1 also sealed). v1706: groups too.
            if (needMain && "video".equals(entity.type)) {
                if (!uploadDirectVideo(op, entity, db, localPath)) return false;
                if (isCancelled(op, db)) return true;
            } else if (needMain) {
                Uri uploadUri = Uri.parse(localPath);
                String uploadName = op.mediaFileName;
                boolean encryptedUpload = false;
                // Voice/audio and documents share one E2E path in 1:1 chats.
                final boolean e2eDoc = "file".equals(entity.type) && !Boolean.TRUE.equals(op.isGroup);
                final boolean e2eAudio = e2eDoc
                        || ("audio".equals(entity.type) && !Boolean.TRUE.equals(op.isGroup));
                if (e2eAudio) {
                    // v1248: 1:1 voice / audio is E2E here too (it used to go out as plaintext). The ciphertext + key were
                    // prepared at tap time (OutboxAudioE2E); only when they are missing (op queued by an older build, or the
                    // .enc file is gone) is it rebuilt here, with a fresh key.
                    if (e2eDoc) {
                        uploadName = entity.fileName != null ? entity.fileName : "document";
                        if (uploadName.lastIndexOf('.') < 0) uploadName = uploadName + ".txt";
                    } else {
                        uploadName = audioFileName(op.mediaFileName, uploadUri);
                    }
                    CloudinaryUploader.prefetchSign(e2eDoc ? "callx/e2e_file" : "callx/audio", op.mediaResourceType != null && !op.mediaResourceType.isEmpty()
                            ? op.mediaResourceType : "auto");   // parallel with the encrypt below
                    File enc = OutboxAudioE2E.encFile(getApplicationContext(), entity.id);
                    boolean haveKey = entity.mediaKeyEnc != null && !entity.mediaKeyEnc.isEmpty();
                    if (!(haveKey && enc.isFile() && enc.length() > 0)) {
                        String partner = OutboxAudioE2E.partnerFromChatId(entity.chatId, entity.senderId);
                        if (partner == null) {
                            Log.w(TAG, "Audio E2E: partner not derivable from chatId, will retry: " + entity.id);
                            return false;   // never guess a partner and never fall back to plaintext on a 1:1 chat
                        }
                        try {
                            OutboxAudioE2E.Prepared prep = OutboxAudioE2E.prepare(
                                    getApplicationContext(), entity.id, uploadUri, partner);
                            entity.mediaKeyEnc = prep.keyEnc;
                            enc = prep.encFile;
                            haveKey = true;
                        } catch (OutboxAudioE2E.NoSessionException noSession) {
                            // v1696: a share-sheet file never goes out in the clear (same rule as the chat screen).
                            if (localPath.contains("/shared_in/")) return false;
                            // Same rule as 1:1 text: no ratchet session yet -> clear (never silently dropped).
                            Log.w(TAG, "Audio E2E: no session yet, uploading plaintext: " + noSession.getMessage());
                            entity.mediaKeyEnc = null;
                            haveKey = false;
                        }
                    }
                    if (haveKey) {
                        uploadUri = Uri.fromFile(enc);
                        encryptedUpload = true;
                    }
                }
                // 1:1 photos sent through this background path are E2E too (same envelope as the chat screen).
                // There is no plaintext fallback: without a partner or a session the op fails and is retried.
                final boolean e2eImage = "image".equals(entity.type) && !Boolean.TRUE.equals(op.isGroup);
                File compressed = null;
                if (e2eImage) {
                    String partner = OutboxAudioE2E.partnerFromChatId(entity.chatId, entity.senderId);
                    if (partner == null) return false;
                    ImageCompressor.Result c = compressImage(uploadUri, isHd(op));
                    if (c != null) {
                        compressed = c.fullFile;
                        uploadUri = Uri.fromFile(compressed);
                        if (c.thumbFile != null) c.thumbFile.delete();
                        if (c.fullWidth > 0 && c.fullHeight > 0) {
                            entity.mediaWidth = c.fullWidth;
                            entity.mediaHeight = c.fullHeight;
                        }
                    }
                    OutboxAudioE2E.Prepared prep = OutboxAudioE2E.prepare(
                            getApplicationContext(), entity.id, uploadUri, partner);
                    entity.mediaKeyEnc = prep.keyEnc;
                    entity.blurHash = null;
                    uploadUri = Uri.fromFile(prep.encFile);
                    uploadName = compressed != null ? compressed.getName() : "photo.jpg";
                    encryptedUpload = true;
                }
                if (Boolean.TRUE.equals(op.isGroup) && "image".equals(entity.type)) {
                    ImageCompressor.Result c = compressImage(uploadUri, isHd(op));
                    if (c != null) {
                        compressed = c.fullFile;
                        uploadUri = Uri.fromFile(compressed);
                        if (c.fullWidth > 0 && c.fullHeight > 0
                                && (entity.mediaWidth == null || entity.mediaWidth <= 0)) {
                            entity.mediaWidth = c.fullWidth;
                            entity.mediaHeight = c.fullHeight;
                        }
                    }
                }
                final String progressId = entity.id;
                CloudinaryUploader.Result result = uploadFile(
                        uploadUri, e2eImage ? "e2e_image" : (e2eDoc && encryptedUpload) ? "e2e_file" : entity.type,
                        e2eImage || (e2eDoc && encryptedUpload) ? "raw" : op.mediaResourceType, uploadName, entity.id, encryptedUpload,
                        percent -> OutboxProgressBus.publish(progressId, percent));
                if (result == null || result.secureUrl == null) return false;
                if (e2eImage) {
                    // The remote file is ciphertext: keep the plaintext as this URL's local copy.
                    final File tmp = compressed;
                    MediaCache.put(getApplicationContext(), result.secureUrl,
                            tmp != null ? Uri.fromFile(tmp) : Uri.parse(localPath),
                            tmp != null ? tmp::delete : null);
                } else if (compressed != null) {
                    final File tmp = compressed;
                    MediaCache.put(getApplicationContext(), result.secureUrl, Uri.fromFile(tmp), tmp::delete);
                }
                if (isCancelled(op, db)) {   // user cancelled while uploading: don't resurrect the message
                    if (e2eAudio) OutboxAudioE2E.delete(getApplicationContext(), entity.id);
                    return true;
                }
                entity.mediaUrl = result.secureUrl;
                if (e2eAudio) {
                    if (result.bytes != null && !e2eDoc) entity.fileSize = result.bytes;   // ciphertext is bigger
                    if (result.durationMs != null && entity.duration == null) entity.duration = result.durationMs;
                    // Our own bubble keeps playing from the plaintext; seed the cache so it also works once the local
                    // file is gone (the adapter never derives the key for our own outgoing messages).
                    if (encryptedUpload) {
                        try {
                            com.callx.app.utils.MediaCache.put(getApplicationContext(), entity.mediaUrl, Uri.parse(localPath));
                        } catch (Exception ignored) {}
                    }
                }
                if (!e2eImage && entity.thumbnailUrl == null && "image".equals(entity.type)) {
                    entity.thumbnailUrl = CloudinaryUploader.deriveThumbUrl(entity.mediaUrl, 480);
                }
                // Stage checkpoint: if the voice part / send fails, the retry resumes there instead of
                // re-uploading the (possibly large) main file.
                db.messageDao().insertMessage(entity);
                // URL + key are persisted now: the ciphertext file has done its job.
                if (e2eAudio || e2eImage) OutboxAudioE2E.delete(getApplicationContext(), entity.id);
            }
            if (needVoice) {
                final String voiceProgressId = entity.id;
                CloudinaryUploader.Result voice = uploadFile(
                        Uri.parse(entity.voiceLocalPath), "audio", "auto", "voice.m4a", entity.id, false,
                        percent -> OutboxProgressBus.publish(voiceProgressId, percent));
                if (voice == null || voice.secureUrl == null) return false;
                if (isCancelled(op, db)) return true;
                entity.voiceUrl = voice.secureUrl;
                db.messageDao().insertMessage(entity);
            }
        } finally {
            OutboxProgressBus.finish(entity.id);
        }
        if (isCancelled(op, db)) return true;
        entity.status = "pending";
        db.messageDao().insertMessage(entity);
        fillSharedRaw(op, entity, db);
        OfflineOutbox.enqueueSendFromWorker(getApplicationContext(), entity);
        return true;
    }

    private static final java.util.concurrent.ConcurrentHashMap<String, Object> SHARE_LOCKS =
            new java.util.concurrent.ConcurrentHashMap<>();

    /**
     * v1701: one ciphertext for several chats. The first op uploads it; the others wait on the lock and copy
     * the URL. null = cannot be handled here (ciphertext missing).
     */
    private Boolean uploadShared(OutboxOperationEntity op, MessageEntity entity, AppDatabase db) throws Exception {
        final Context app = getApplicationContext();
        final org.json.JSONObject info = new org.json.JSONObject(op.payloadJson);
        final String sealedId = info.getString("shareEnc");
        final org.json.JSONArray ids = info.getJSONArray("ids");
        Object fresh = new Object();
        Object lock = SHARE_LOCKS.putIfAbsent(sealedId, fresh);
        if (lock == null) lock = fresh;
        synchronized (lock) {
            if (entity.mediaUrl == null || entity.mediaUrl.isEmpty()) {
                String url = null;
                for (int i = 0; i < ids.length() && url == null; i++) {
                    MessageEntity other = db.messageDao().getMessageById(ids.getString(i));
                    if (other != null && other.mediaUrl != null && !other.mediaUrl.isEmpty()) url = other.mediaUrl;
                }
                if (url == null) {
                    final File enc = OutboxAudioE2E.encFile(app, sealedId);
                    if (!enc.isFile() || enc.length() == 0) return null;
                    db.messageDao().updateStatus(entity.id, "uploading");
                    final boolean audio = "audio".equals(entity.type);
                    final String name = "image".equals(entity.type) ? "photo.jpg"
                            : audio ? audioFileName(op.mediaFileName, Uri.parse(entity.mediaLocalPath))
                            : entity.fileName != null && entity.fileName.lastIndexOf('.') >= 0 ? entity.fileName
                            : (entity.fileName != null ? entity.fileName : "document") + ".txt";
                    final String kind = "image".equals(entity.type) ? "e2e_image" : audio ? "audio" : "e2e_file";
                    final String messageId = entity.id;
                    try {
                        CloudinaryUploader.Result r = uploadFile(Uri.fromFile(enc), kind, "raw", name,
                                messageId, true, percent -> OutboxProgressBus.publish(messageId, percent));
                        if (r == null || r.secureUrl == null) return false;
                        url = r.secureUrl;
                    } finally {
                        OutboxProgressBus.finish(messageId);
                    }
                    // Own bubbles read the plaintext under the new URL.
                    try {
                        MediaCache.put(app, url, Uri.parse(entity.mediaLocalPath));
                    } catch (Exception ignored) {}
                }
                if (isCancelled(op, db)) return true;
                entity.mediaUrl = url;
                entity.blurHash = null;
            }
            if (isCancelled(op, db)) return true;
            entity.status = "pending";
            db.messageDao().insertMessage(entity);
            OfflineOutbox.enqueueSendFromWorker(app, entity);
            boolean allDone = true;
            for (int i = 0; i < ids.length(); i++) {
                MessageEntity other = db.messageDao().getMessageById(ids.getString(i));
                if (other != null && (other.mediaUrl == null || other.mediaUrl.isEmpty())) allDone = false;
            }
            if (allDone) OutboxAudioE2E.delete(app, sealedId);
        }
        return true;
    }

    /** Group members need a plain poster; uploaded on first use only. A failure does not fail the video. */
    private String groupPoster(SharedVideoUpload.Video v, String messageId) throws InterruptedException {
        synchronized (v) {
            if (v.groupThumb != null || v.thumbJpeg == null) {
                return v.groupThumb != null ? v.groupThumb : v.cloudThumb;
            }
            final File tmp = new File(getApplicationContext().getCacheDir(), "poster_" + messageId + ".jpg");
            try (java.io.FileOutputStream os = new java.io.FileOutputStream(tmp)) {
                os.write(v.thumbJpeg);
            } catch (java.io.IOException e) {
                return v.cloudThumb;
            }
            final CloudinaryUploader.Result thumb = uploadFile(Uri.fromFile(tmp), "image", "image", null,
                    messageId, false, percent -> { });
            tmp.delete();
            if (thumb != null) v.groupThumb = thumb.secureUrl;
            return v.groupThumb != null ? v.groupThumb : v.cloudThumb;
        }
    }

    /**
     * v1699: 1:1 video from the background path. A circular video note is sealed and has no plaintext fallback
     * (no partner or session = retry later). A normal video stays plaintext (same as the chat screen) and gets
     * the sealed poster. v1706: group videos come here too.
     */
    private boolean uploadDirectVideo(OutboxOperationEntity op, MessageEntity entity, AppDatabase db,
                                      String localPath) throws Exception {
        if (com.callx.app.utils.VideoNote.MARKER.equals(entity.fileName)
                && !Boolean.TRUE.equals(op.isGroup)) {
            return uploadVideoNote(op, entity, db, localPath);
        }
        final boolean group = Boolean.TRUE.equals(op.isGroup);   // group media is not E2E
        final String partner = group ? null : OutboxAudioE2E.partnerFromChatId(entity.chatId, entity.senderId);
        db.messageDao().updateStatus(entity.id, "uploading");
        final String id = entity.id;
        final SharedVideoUpload.Video v = SharedVideoUpload.get(getApplicationContext(), localPath, isHd(op),
                percent -> OutboxProgressBus.publish(id, percent), this::isStopped);
        if (v == null) return false;
        if (isCancelled(op, db)) return true;
        String keyEnc = null;
        if (partner != null && v.poster != null) {
            try {
                keyEnc = sealEnvelope(com.callx.app.utils.MediaE2ECrypto.buildKeyEnvelopeJsonInlineJpeg(
                        com.callx.app.utils.MediaE2ECrypto.generateKey(), null, v.poster), partner);
            } catch (Exception noSession) {
                Log.w(TAG, "Video poster not sealed, sending without it", noSession);
            }
        }
        if (group) entity.thumbnailUrl = groupPoster(v, id);
        entity.mediaUrl = v.url;
        entity.mediaKeyEnc = keyEnc;
        if (!group) entity.blurHash = null;   // group keeps its plain preview hash
        if (v.width > 0 && v.height > 0) {
            entity.mediaWidth = v.width;
            entity.mediaHeight = v.height;
        }
        if (v.durationMs > 0 && entity.duration == null) entity.duration = (long) v.durationMs;
        db.messageDao().insertMessage(entity);
        fillSharedVideo(op, entity, db, v.poster);
        return true;
    }

    private boolean uploadVideoNote(OutboxOperationEntity op, MessageEntity entity, AppDatabase db,
                                    String localPath) throws Exception {
        final android.content.Context app = getApplicationContext();
        final String partner = OutboxAudioE2E.partnerFromChatId(entity.chatId, entity.senderId);
        if (partner == null) return false;
        db.messageDao().updateStatus(entity.id, "uploading");
        // Notes are recorded small already.
        final com.callx.app.utils.VideoCompressor.Result vr = com.callx.app.utils.VideoCompressor.compressSync(
                app, Uri.parse(localPath), com.callx.app.utils.VideoQualityPreferences.Quality.ORIGINAL, null);
        File sealed = null;
        try {
            final String poster = com.callx.app.utils.VideoInlineThumb.buildTinyE2eJpegB64(vr.thumbFile);
            if (poster == null) return false;
            final byte[] master = com.callx.app.utils.MediaE2ECrypto.generateKey();
            sealed = new File(vr.videoFile.getParentFile(), vr.videoFile.getName() + ".e2e");
            com.callx.app.utils.MediaE2ECrypto.encryptFile(vr.videoFile, sealed,
                    com.callx.app.utils.MediaE2ECrypto.deriveKey(
                            master, com.callx.app.utils.MediaE2ECrypto.PURPOSE_FULL));
            final String keyEnc = sealEnvelope(com.callx.app.utils.MediaE2ECrypto.buildKeyEnvelopeJsonInlineJpeg(
                    master, null, poster, com.callx.app.utils.MediaE2ECrypto.sha256File(sealed)), partner);
            if (keyEnc == null) return false;
            final String id = entity.id;
            CloudinaryUploader.Result r = uploadFile(Uri.fromFile(sealed), "e2e_file", "raw", "note.txt", id, true,
                    percent -> OutboxProgressBus.publish(id, percent));
            if (r == null || r.secureUrl == null) return false;
            if (isCancelled(op, db)) return true;
            entity.mediaUrl = r.secureUrl;
            entity.mediaKeyEnc = keyEnc;
            entity.blurHash = null;
            if (vr.width > 0 && vr.height > 0) {
                entity.mediaWidth = vr.width;
                entity.mediaHeight = vr.height;
            }
            if (vr.durationMs > 0 && entity.duration == null) entity.duration = (long) vr.durationMs;
            MediaCache.put(app, r.secureUrl, Uri.fromFile(vr.videoFile),
                    () -> com.callx.app.utils.VideoCompressor.safeDelete(vr.videoFile));
            db.messageDao().insertMessage(entity);
            return true;
        } finally {
            if (sealed != null) sealed.delete();
            com.callx.app.utils.VideoCompressor.safeDelete(vr.thumbFile);
        }
    }

    /** v1704: the other chats of a shared video reuse this upload; their own ops then only send. */
    private void fillSharedVideo(OutboxOperationEntity op, MessageEntity done, AppDatabase db, String poster) {
        if (op.payloadJson == null || !op.payloadJson.contains("\"shareVideo\"")) return;
        try {
            final org.json.JSONArray ids = new org.json.JSONObject(op.payloadJson).getJSONArray("ids");
            for (int i = 0; i < ids.length(); i++) {
                final MessageEntity other = db.messageDao().getMessageById(ids.getString(i));
                if (other == null || other.id.equals(done.id)
                        || (other.mediaUrl != null && !other.mediaUrl.isEmpty())
                        || db.outboxOperationDao().get("media:" + other.chatId + ":" + other.id) == null) continue;
                final String partner = OutboxAudioE2E.partnerFromChatId(other.chatId, other.senderId);
                if (partner != null && poster != null) {
                    try {
                        other.mediaKeyEnc = sealEnvelope(com.callx.app.utils.MediaE2ECrypto
                                .buildKeyEnvelopeJsonInlineJpeg(
                                        com.callx.app.utils.MediaE2ECrypto.generateKey(), null, poster), partner);
                    } catch (Exception noSession) {
                        Log.w(TAG, "Video poster not sealed, sending without it", noSession);
                    }
                }
                other.mediaUrl = done.mediaUrl;
                other.mediaWidth = done.mediaWidth;
                other.mediaHeight = done.mediaHeight;
                other.duration = done.duration;
                db.messageDao().insertMessage(other);
            }
        } catch (org.json.JSONException e) {
            Log.w(TAG, "Bad shared video info", e);   // each chat then uploads its own copy
        }
    }

    /** Double Ratchet wrap; null if it does not fit the 4000-char database rule. */
    private String sealEnvelope(String json, String partner) throws Exception {
        String out = com.callx.app.utils.E2EEncryptionManager.getInstance(getApplicationContext())
                .encrypt(json, partner);
        return out != null && out.length() <= com.callx.app.utils.VideoInlineThumb.MAX_E2E_ENVELOPE_CHARS
                ? out : null;
    }

    private interface ProgressSink {
        void onProgress(int percent);
    }

    private static boolean isHd(OutboxOperationEntity op) {
        return op.payloadJson != null && op.payloadJson.contains("\"hd\":true");
    }

    /** Worker thread only. null = upload the original (GIF, or compression failed). */
    private ImageCompressor.Result compressImage(Uri uri, boolean hd) {
        try {
            if ("image/gif".equals(getApplicationContext().getContentResolver().getType(uri))) return null;
            return ImageCompressor.compressSync(getApplicationContext(), uri, hd);
        } catch (Exception e) {
            Log.w(TAG, "Image compress failed, uploading original", e);
            return null;
        }
    }

    private static boolean hasUrl(Map<String, Object> cell) {
        Object url = cell.get("url");
        return url instanceof String && !((String) url).isEmpty();
    }

    /**
     * Album: uploads only the cells that have no url yet (3 at a time) and saves each one as it finishes,
     * so a retry never re-uploads a finished file. The message is sent once every cell has a url.
     */
    private boolean uploadAlbum(OutboxOperationEntity op, MessageEntity entity, AppDatabase db) throws Exception {
        List<Map<String, Object>> items = MediaItemsJsonUtil.mediaItemsFromJson(entity.mediaItemsJson);
        if (items.isEmpty()) {
            MediaFailureReasons.set(entity.id, MediaFailureReasons.FILE_MISSING);
            db.messageDao().updateStatus(entity.id, "failed");
            return true;
        }
        db.messageDao().updateStatus(entity.id, "uploading");
        final int total = items.size();
        final AtomicIntegerArray percents = new AtomicIntegerArray(total);
        final boolean hd = isHd(op);
        final Object lock = new Object();
        ExecutorService pool = Executors.newFixedThreadPool(3);
        try {
            List<Callable<Boolean>> jobs = new ArrayList<>();
            for (int i = 0; i < total; i++) {
                final int slot = i;
                final Map<String, Object> cell = items.get(i);
                if (hasUrl(cell)) { percents.set(i, 100); continue; }
                jobs.add(() -> {
                    Object local = cell.get("localPath");
                    if (!(local instanceof String) || isStopped() || isCancelled(op, db)) return false;
                    boolean video = "video".equals(cell.get("mediaType"));
                    if (video) {
                        final ProgressSink cellProgress = percent -> {
                            percents.set(slot, percent);
                            int sum = 0;
                            for (int k = 0; k < total; k++) sum += percents.get(k);
                            OutboxProgressBus.publish(entity.id, sum / total);
                        };
                        SharedVideoUpload.Video v;
                        try {
                            v = SharedVideoUpload.get(getApplicationContext(), (String) local, hd,
                                    cellProgress::onProgress, this::isStopped);
                        } catch (SharedVideoUpload.CompressFailed e) {
                            // Same as the chat screen: send the original.
                            Log.w(TAG, "Video compress failed, uploading original", e);
                            final CloudinaryUploader.Result raw = uploadFile(Uri.parse((String) local), "video",
                                    "video", null, entity.id, false, cellProgress);
                            if (raw == null || raw.secureUrl == null) return false;
                            v = new SharedVideoUpload.Video();
                            v.url = raw.secureUrl;
                            v.cloudThumb = raw.thumbnailUrl;
                            if (raw.bytes != null) v.bytes = raw.bytes;
                            if (raw.durationMs != null) v.durationMs = (int) raw.durationMs.longValue();
                        }
                        if (v == null) return false;
                        final String poster = groupPoster(v, entity.id + "_" + slot);
                        percents.set(slot, 100);
                        synchronized (lock) {
                            cell.put("url", v.url);
                            cell.remove("thumbUrl");
                            cell.remove("uploading");
                            cell.remove("failed");
                            if (poster != null && !poster.isEmpty()) cell.put("thumbUrl", poster);
                            if (v.bytes > 0) cell.put("fileSize", v.bytes);
                            if (v.durationMs > 0) {
                                cell.put("durationMs", (long) v.durationMs);
                                long sec = v.durationMs / 1000;
                                cell.put("duration", String.format(Locale.US, "%d:%02d", sec / 60, sec % 60));
                            }
                            if (v.width > 0 && v.height > 0) {
                                cell.put("width", v.width);
                                cell.put("height", v.height);
                            }
                            db.messageDao().updateMediaItemsJson(entity.id,
                                    MediaItemsJsonUtil.mediaItemsToJson(items));
                        }
                        return true;
                    }
                    Uri uri = Uri.parse((String) local);
                    ImageCompressor.Result c = compressImage(uri, hd);
                    if (c != null) uri = Uri.fromFile(c.fullFile);
                    CloudinaryUploader.Result r = uploadFile(uri, "image", "image", null, entity.id, false, percent -> {
                        percents.set(slot, percent);
                        int sum = 0;
                        for (int k = 0; k < total; k++) sum += percents.get(k);
                        OutboxProgressBus.publish(entity.id, sum / total);
                    });
                    if (r == null || r.secureUrl == null) return false;
                    if (c != null) {
                        final File tmp = c.fullFile;
                        MediaCache.put(getApplicationContext(), r.secureUrl, Uri.fromFile(tmp), tmp::delete);
                    }
                    synchronized (lock) {
                        cell.put("url", r.secureUrl);
                        cell.remove("thumbUrl");   // local uri placeholder must never reach the wire
                        cell.remove("uploading");
                        cell.remove("failed");
                        if (r.thumbnailUrl != null && !r.thumbnailUrl.isEmpty()) cell.put("thumbUrl", r.thumbnailUrl);
                        if (r.bytes != null) cell.put("fileSize", r.bytes);
                        if (r.durationMs != null) {
                            cell.put("durationMs", r.durationMs);
                            long sec = r.durationMs / 1000;
                            cell.put("duration", String.format(Locale.US, "%d:%02d", sec / 60, sec % 60));
                        }
                        if (c != null && c.fullWidth > 0 && c.fullHeight > 0) {
                            cell.put("width", c.fullWidth);
                            cell.put("height", c.fullHeight);
                        }
                        db.messageDao().updateMediaItemsJson(entity.id, MediaItemsJsonUtil.mediaItemsToJson(items));
                    }
                    return true;
                });
            }
            pool.invokeAll(jobs);
        } finally {
            pool.shutdownNow();
            OutboxProgressBus.finish(entity.id);
        }
        if (isCancelled(op, db)) return true;
        for (Map<String, Object> cell : items) {
            if (!hasUrl(cell)) return false;
        }
        entity.mediaItemsJson = MediaItemsJsonUtil.mediaItemsToJson(items);
        entity.mediaUrl = (String) items.get(0).get("url");
        entity.status = "pending";
        db.messageDao().insertMessage(entity);
        fillSharedRaw(op, entity, db);
        OfflineOutbox.enqueueSendFromWorker(getApplicationContext(), entity);
        return true;
    }

    /** Upload file name WITH a real extension (recorded notes are queued with fileName == null): Cloudinary's raw
     *  upload rejects the generic "bin" extension, and the hint must name the ORIGINAL file, not the .enc blob. */
    private String audioFileName(String queuedName, Uri localUri) {
        if (queuedName != null && queuedName.lastIndexOf('.') > 0) return queuedName;
        String n = com.callx.app.utils.FileUtils.fileName(getApplicationContext(), localUri);
        if (n != null && n.lastIndexOf('.') > 0) return n;
        return "voice.m4a";
    }

    /** cancelUpload() deletes the journal row; if it is gone mid-run the upload result must be discarded. */
    private static boolean isCancelled(OutboxOperationEntity op, AppDatabase db) {
        return db.outboxOperationDao().get(op.id) == null;
    }

    /**
     * Uploads one file and waits for the result. Instead of a flat 2-minute cap, the wait is
     * stall-based: it keeps going while progress advances and gives up only after UPLOAD_STALL_MS
     * without any progress (or UPLOAD_MAX_MS overall). If the uploader never reports progress the
     * wait falls back to a flat UPLOAD_NO_PROGRESS_MAX_MS, so this is never stricter than before.
     * (The HTTP call itself cannot be cancelled from here; a timed-out upload is simply abandoned and retried.)
     */
    private CloudinaryUploader.Result uploadFile(Uri uri, String type,
                                                  String resourceType,
                                                  String fileName,
                                                  String messageId,
                                                  boolean skipDedup,
                                                  ProgressSink sink) throws InterruptedException {
        final CloudinaryUploader.Result[] result = {null};
        final long[] lastProgressAt = {SystemClock.elapsedRealtime()};
        final int[] lastPercent = {-1};
        CountDownLatch latch = new CountDownLatch(1);
        String resource = resourceType != null && !resourceType.isEmpty()
                ? resourceType : "auto";
        CloudinaryUploader.upload(
                getApplicationContext(), uri,
                "callx/" + (type != null ? type : "media"),
                resource, fileName, false, skipDedup,
                new CloudinaryUploader.UploadCallback() {
                    @Override public void onSuccess(CloudinaryUploader.Result value) {
                        result[0] = value; latch.countDown();
                    }
                    @Override public void onError(String value) {
                        Log.w(TAG, "Media upload: " + value); latch.countDown();
                    }
                    @Override public void onProgress(int percent) {
                        if (percent != lastPercent[0]) {
                            lastPercent[0] = percent;
                            lastProgressAt[0] = SystemClock.elapsedRealtime();
                        }
                        sink.onProgress(percent);
                    }
                });
        final long start = SystemClock.elapsedRealtime();
        while (!latch.await(5, TimeUnit.SECONDS)) {
            if (isStopped()) break;
            long now = SystemClock.elapsedRealtime();
            boolean reportsProgress = lastPercent[0] >= 0;
            boolean stalled = reportsProgress
                    ? now - lastProgressAt[0] > UPLOAD_STALL_MS
                    : now - start > UPLOAD_NO_PROGRESS_MAX_MS;
            if (stalled || now - start > UPLOAD_MAX_MS) {
                Log.w(TAG, "Media upload abandoned (stalled/timeout) for " + messageId);
                break;
            }
        }
        return result[0];
    }

    private DatabaseReference messageRef(OutboxOperationEntity op) {
        DatabaseReference root = op.isGroup != null && op.isGroup
                ? FirebaseUtils.getGroupMessagesRef(op.chatId)
                : FirebaseUtils.getMessagesRef(op.chatId);
        return root.child(op.messageId);
    }

    private static boolean await(Task<Void> task) throws InterruptedException {
        CountDownLatch latch = new CountDownLatch(1);
        final boolean[] ok = {false};
        task.addOnSuccessListener(value -> { ok[0] = true; latch.countDown(); })
                .addOnFailureListener(error -> latch.countDown());
        latch.await(45, TimeUnit.SECONDS);
        return ok[0];
    }

    private static void markRowFailed(Context context, OutboxOperationEntity op, AppDatabase db) {
        if (Boolean.TRUE.equals(op.isGroup)) {
            com.callx.app.utils.PendingGroupShares.failed(context, op.chatId);
            return;
        }
        final MessageEntity m = db.messageDao().getMessageById(op.messageId);
        if (m == null || m.chatId == null || m.senderId == null) return;
        final String[] ids = m.chatId.split("_", 2);
        if (ids.length != 2) return;
        com.callx.app.utils.ShareRowState.failed(m.senderId, m.senderId.equals(ids[0]) ? ids[1] : ids[0]);
    }

    private void fail(OutboxOperationEntity op, int attempt, String error,
                             AppDatabase db) {
        long exponent = Math.min(8, Math.max(0, attempt - 1));
        long delay = Math.min(TimeUnit.HOURS.toMillis(6),
                TimeUnit.SECONDS.toMillis(30) * (1L << exponent));
        String state = attempt >= MAX_ATTEMPTS ? "failed" : "pending";
        db.outboxOperationDao().updateAttempt(
                op.id, state, attempt, System.currentTimeMillis() + delay,
                System.currentTimeMillis(), error != null ? error : "unknown error");
        // Only flip the bubble to the ⚠ tap-to-retry state once the queue has given up. While the op is
        // still "pending" (auto-retry scheduled) the bubble keeps its clock/uploading state.
        if (op.messageId != null && "failed".equals(state)) {
            MediaFailureReasons.set(op.messageId, MediaFailureReasons.classify(error));
            db.messageDao().updateStatus(op.messageId, "failed");
            OutboxNotifier.failed(getApplicationContext(), op.messageId);
            markRowFailed(getApplicationContext(), op, db);
        }
    }
}