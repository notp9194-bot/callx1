package com.callx.app.conversation.workers;

import android.content.Context;

import androidx.annotation.NonNull;
import androidx.work.BackoffPolicy;
import androidx.work.Constraints;
import androidx.work.Data;
import androidx.work.ExistingWorkPolicy;
import androidx.work.NetworkType;
import androidx.work.OneTimeWorkRequest;
import androidx.work.WorkManager;
import androidx.work.Worker;
import androidx.work.WorkerParameters;

import com.callx.app.db.AppDatabase;
import com.callx.app.db.entity.MessageEntity;
import com.callx.app.db.entity.ScheduledMessageEntity;
import com.callx.app.models.Message;
import com.callx.app.models.ScheduledMessage;
import com.callx.app.utils.FirebaseUtils;
import com.callx.app.conversation.controllers.ScheduledPendingIndex;
import com.callx.app.utils.PushNotify;
import com.google.firebase.database.DataSnapshot;
import com.google.firebase.database.DatabaseError;
import com.google.firebase.database.DatabaseReference;
import com.google.firebase.database.ValueEventListener;

import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/**
 * ChatScheduledMessageWorker — WorkManager worker that fires at the
 * scheduled time and publishes a previously queued chat message.
 *
 * Mirrors XScheduledPostWorker's shape exactly (fetch the queued draft →
 * write it to the live location → clean up the queue entry → done), just
 * pointed at a 1:1 chat thread instead of the X feed:
 *
 *   scheduledMessages/{chatId}/{scheduleId}  →  messages/{chatId}/{newMsgId}
 *
 * Runs even if the app/ChatActivity isn't open — WorkManager survives
 * process death, which is the whole point of scheduling instead of just
 * using a Handler.postDelayed() inside the Activity.
 *
 * Usage:
 *   ChatScheduledMessageWorker.schedule(context, chatId, scheduleId, sendAt);
 */
public class ChatScheduledMessageWorker extends Worker {

    private static final String KEY_CHAT_ID     = "chat_id";
    private static final String KEY_SCHEDULE_ID = "schedule_id";
    private static final String KEY_IS_GROUP    = "is_group";

    public ChatScheduledMessageWorker(@NonNull Context ctx, @NonNull WorkerParameters params) {
        super(ctx, params);
    }

    @NonNull
    @Override
    public Result doWork() {
        String chatId     = getInputData().getString(KEY_CHAT_ID);
        String scheduleId = getInputData().getString(KEY_SCHEDULE_ID);
        boolean isGroup   = getInputData().getBoolean(KEY_IS_GROUP, false);
        if (chatId == null || chatId.isEmpty() || scheduleId == null || scheduleId.isEmpty()) {
            return Result.failure();
        }

        CountDownLatch latch = new CountDownLatch(1);
        final Result[] outcome = {Result.failure()};
        final Fired[] fired = {null};          // set by fire() on success; bookkeeping runs on this worker thread
        final boolean[] gone = {false};        // queue entry already gone (cancelled / fired elsewhere)

        // 1:1: Room-first — the queue row already holds everything needed to fire, so skip the
        // Firebase single-value read (one network round-trip). Groups always read Firebase because
        // the reply-to linkage lives only there (the Room row has no reply columns).
        ScheduledMessage local = isGroup ? null : loadFromRoom(scheduleId);
        if (local != null) {
            fire(chatId, scheduleId, local, false, null, outcome, fired, latch);
        } else if (isGroup) {
            ScheduledMessage sm = readEntryBlocking(chatId, scheduleId);
            if (sm == READ_FAILED) return Result.retry();
            if (sm == null) {
                gone[0] = true;
                outcome[0] = Result.success();
                latch.countDown();
            } else {
                // GROUP E2EE: same Sender Key envelope a live group send uses (see GroupChatActivity#sendText).
                // Done here on the worker thread. v1686: no plaintext fallback, retry instead.
                String wire = null;
                try {
                    com.callx.app.utils.GroupE2EManager gm =
                            com.callx.app.utils.GroupE2EManager.getInstance(getApplicationContext());
                    wire = gm.encryptGroupMessage(sm.text, chatId);
                    if (wire != null) gm.cacheOwnPlaintext(scheduleId, sm.text);
                } catch (Exception ignored) { wire = null; }
                if (wire == null) {
                    outcome[0] = Result.retry(); // stays scheduled
                    latch.countDown();
                } else {
                    fire(chatId, scheduleId, sm, true, wire, outcome, fired, latch);
                }
            }
        } else {
            FirebaseUtils.getScheduledMessagesRef(chatId).child(scheduleId)
                .addListenerForSingleValueEvent(new ValueEventListener() {
                    @Override public void onDataChange(@NonNull DataSnapshot snap) {
                        ScheduledMessage sm = snap.getValue(ScheduledMessage.class);
                        if (sm == null) {
                            // Already fired/cancelled by another path (e.g. user
                            // cancelled right as this worker started) — not an error.
                            gone[0] = true;   // Room row cleaned up on the worker thread below
                            outcome[0] = Result.success();
                            latch.countDown();
                            return;
                        }
                        fire(chatId, scheduleId, sm, false, null, outcome, fired, latch);
                    }
                    @Override public void onCancelled(@NonNull DatabaseError e) {
                        outcome[0] = Result.retry();
                        latch.countDown();
                    }
                });
        }

        try {
            latch.await(30, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            return Result.retry();
        }

        // DB + contacts/push bookkeeping runs here on the worker thread — the Firebase success
        // callback is delivered on the main thread, where Room access would throw / block the UI.
        Fired f = fired[0];
        if (f != null) {
            if (isGroup) updateGroupAndNotify(chatId, f);
            else updateContactsAndNotify(chatId, f.sm, f.preview, f.msgId);
            cacheLocally(chatId, f.msgId, f.sm, f.timestamp);
        } else if (gone[0]) {
            try {
                AppDatabase db = AppDatabase.getInstance(getApplicationContext());
                db.scheduledMessageDao().deleteById(scheduleId);
                refreshPendingIndex(db, chatId, null);
            } catch (Exception ignored) {}
        }
        return outcome[0];
    }

    /** Sentinel: the blocking Firebase read itself failed (retry), as opposed to "entry not there" (null). */
    private static final ScheduledMessage READ_FAILED = new ScheduledMessage();

    /** Worker-thread Firebase read of the queue entry (callbacks arrive on main, we wait here). */
    private ScheduledMessage readEntryBlocking(String chatId, String scheduleId) {
        final CountDownLatch rl = new CountDownLatch(1);
        final ScheduledMessage[] holder = {READ_FAILED};
        FirebaseUtils.getScheduledMessagesRef(chatId).child(scheduleId)
            .addListenerForSingleValueEvent(new ValueEventListener() {
                @Override public void onDataChange(@NonNull DataSnapshot snap) {
                    holder[0] = snap.getValue(ScheduledMessage.class);   // null = already gone
                    rl.countDown();
                }
                @Override public void onCancelled(@NonNull DatabaseError e) { rl.countDown(); }
            });
        try {
            if (!rl.await(20, TimeUnit.SECONDS)) return READ_FAILED;
        } catch (InterruptedException e) {
            return READ_FAILED;
        }
        return holder[0];
    }

    /** Keeps the in-memory "chats with pending scheduled sends" index in sync after a row is removed. */
    private void refreshPendingIndex(AppDatabase db, String chatId, String senderId) {
        try {
            String uid = senderId != null ? senderId : ScheduledPendingIndex.loadedUid();
            if (uid == null) return;
            ScheduledPendingIndex.put(chatId, db.scheduledMessageDao().countPending(chatId, uid) > 0);
        } catch (Exception ignored) {}
    }

    private static final class Fired {
        final ScheduledMessage sm; final String msgId; final String preview; final long timestamp;
        Fired(ScheduledMessage sm, String msgId, String preview, long timestamp) {
            this.sm = sm; this.msgId = msgId; this.preview = preview; this.timestamp = timestamp;
        }
    }

    /** Room row -> ScheduledMessage, or null when there's no local row. */
    private ScheduledMessage loadFromRoom(String scheduleId) {
        try {
            com.callx.app.db.entity.ScheduledMessageEntity e =
                    AppDatabase.getInstance(getApplicationContext())
                            .scheduledMessageDao().getById(scheduleId);
            if (e == null) return null;
            ScheduledMessage sm = new ScheduledMessage();
            sm.id = e.id;
            sm.chatId = e.chatId;
            sm.senderId = e.senderId;
            sm.senderName = e.senderName;
            sm.partnerUid = e.partnerUid;
            sm.text = e.text;
            sm.type = e.type;
            sm.fontStyle = e.fontStyle;
            sm.sendAt = e.sendAt;
            sm.createdAt = e.createdAt;
            return sm;
        } catch (Exception ex) {
            return null;
        }
    }

    /** Publishes the message + removes the queue entry in one multi-path write (non-blocking:
     *  the caller's latch is released from the write's completion listener).
     *  The message id IS the scheduleId, so a duplicate run (alarm + delayed work both firing)
     *  rewrites the same node instead of sending the message twice. */
    private void fire(String chatId, String scheduleId, ScheduledMessage sm, boolean isGroup,
                      String wireText, Result[] outcome, Fired[] fired, CountDownLatch latch) {
        sm.id = scheduleId;
        final String newMsgId = scheduleId;

        Message m       = new Message();
        m.id            = newMsgId;
        m.messageId     = newMsgId;
        m.senderId      = sm.senderId;
        m.senderName    = sm.senderName;
        m.text          = wireText != null ? wireText : sm.text;   // ciphertext on the wire for groups
        m.type          = sm.type != null ? sm.type : "text";
        m.timestamp     = System.currentTimeMillis();
        m.status        = "sent";
        m.fontStyle     = sm.fontStyle;
        if (isGroup && sm.replyToId != null) {
            m.replyToId   = sm.replyToId;
            m.replyToText = sm.replyToText;
        }

        final String root = isGroup ? "/groupMessages/" : "/messages/";
        Map<String, Object> updates = new HashMap<>();
        updates.put(root + chatId + "/" + newMsgId, m);
        // Remove the now-fired entry from the scheduled queue.
        updates.put("/scheduledMessages/" + chatId + "/" + scheduleId, null);

        String previewText = (isGroup && wireText != null) ? "🔒 Message"
                : (sm.text != null ? sm.text : "[message]");

        com.google.firebase.database.FirebaseDatabase.getInstance()
            .getReference().updateChildren(updates)
            .addOnSuccessListener(v -> {
                // Same "last message" + unread-count bookkeeping a live send would do
                // (mirrors ChatMessageSender / GroupChatActivity) — run by doWork() after the latch.
                fired[0] = new Fired(sm, newMsgId, previewText, m.timestamp);
                outcome[0] = Result.success();
                latch.countDown();
            })
            .addOnFailureListener(e -> {
                outcome[0] = Result.retry();
                latch.countDown();
            });
    }

    /** Group equivalent of updateContactsAndNotify: same fields GroupChatActivity#dispatchGroupPush writes. */
    private void updateGroupAndNotify(String groupId, Fired f) {
        Map<String, Object> upd = new HashMap<>(8);
        upd.put("lastMessage", f.preview);
        upd.put("lastMessageAt", f.timestamp);
        upd.put("lastMessageType", f.sm.type != null ? f.sm.type : "text");
        upd.put("lastMessageSenderUid", f.sm.senderId);
        upd.put("lastMessageStatus", "sent");
        upd.put("lastMessageId", f.msgId);
        FirebaseUtils.getGroupsRef().child(groupId).updateChildren(upd);
        PushNotify.notifyGroupMessage(groupId, f.sm.senderId, f.sm.senderName,
                null, f.msgId, f.preview, f.sm.type != null ? f.sm.type : "text");
    }

    private void updateContactsAndNotify(String chatId, ScheduledMessage sm, String previewText, String msgId) {
        if (sm.senderId == null || sm.partnerUid == null) return;
        long ts = System.currentTimeMillis();

        // v1144: single multi-path update + atomic unread increment (was 2 writes + read-then-write).
        Map<String, Object> rowUpd = new HashMap<>(4);
        rowUpd.put("lastMessage", previewText);
        rowUpd.put("lastMessageAt", ts);
        FirebaseUtils.pushContactRows(sm.senderId, sm.partnerUid, rowUpd, true);

        PushNotify.notifyMessage(sm.partnerUid, sm.senderId, sm.senderName,
                chatId, msgId, previewText, "text", "");
    }

    /** Best-effort local Room insert + scheduled-row cleanup so the device
     *  that scheduled it sees the message instantly without waiting for the
     *  Firebase ChildEventListener round-trip — same local-first spirit as
     *  ChatMessageSender. Safe to skip on failure; the live listener will
     *  still pick the message up from Firebase shortly after. */
    private void cacheLocally(String chatId, String newMsgId, ScheduledMessage sm, long timestamp) {
        try {
            AppDatabase db = AppDatabase.getInstance(getApplicationContext());
            MessageEntity e = new MessageEntity();
            e.id         = newMsgId;
            e.chatId     = chatId;
            e.senderId   = sm.senderId;
            e.senderName = sm.senderName;
            e.text       = sm.text;
            e.type       = sm.type != null ? sm.type : "text";
            e.timestamp  = timestamp;
            e.status     = "sent";
            e.fontStyle  = sm.fontStyle;
            e.syncedAt   = System.currentTimeMillis();
            db.messageDao().insertMessage(e);
            db.scheduledMessageDao().deleteById(sm.id);
            refreshPendingIndex(db, chatId, sm.senderId);
        } catch (Exception ignored) {
            // Non-fatal — Firebase already has the canonical copy.
        }
    }

    // ── Static schedule / cancel helpers ────────────────────────────────────

    public static void schedule(Context ctx, String chatId, String scheduleId, long sendAtMs) {
        schedule(ctx, chatId, scheduleId, sendAtMs, false);
    }

    /** @param isGroup true for group chats: publishes to groupMessages/{chatId} with group E2EE + group bookkeeping. */
    public static void schedule(Context ctx, String chatId, String scheduleId, long sendAtMs, boolean isGroup) {
        long delay = Math.max(0, sendAtMs - System.currentTimeMillis());

        // Backup: survives reboot / process death. Imprecise under Doze on its own...
        WorkManager.getInstance(ctx).enqueueUniqueWork(
            workTag(chatId, scheduleId),
            ExistingWorkPolicy.REPLACE,
            buildRequest(chatId, scheduleId, isGroup, delay));

        // ...so an allow-while-idle alarm re-enqueues it for "now" exactly at sendAt (no extra permission needed).
        ChatScheduledAlarmReceiver.arm(ctx, chatId, scheduleId, isGroup, sendAtMs);
    }

    /** Immediate (delay 0) run — used by the alarm receiver. Same unique name, so it REPLACEs the delayed backup. */
    public static void runNow(Context ctx, String chatId, String scheduleId, boolean isGroup) {
        WorkManager.getInstance(ctx).enqueueUniqueWork(
            workTag(chatId, scheduleId),
            ExistingWorkPolicy.REPLACE,
            buildRequest(chatId, scheduleId, isGroup, 0));
    }

    private static OneTimeWorkRequest buildRequest(String chatId, String scheduleId, boolean isGroup, long delayMs) {
        Data inputData = new Data.Builder()
            .putString(KEY_CHAT_ID, chatId)
            .putString(KEY_SCHEDULE_ID, scheduleId)
            .putBoolean(KEY_IS_GROUP, isGroup)
            .build();

        return new OneTimeWorkRequest.Builder(ChatScheduledMessageWorker.class)
            .setInputData(inputData)
            .setInitialDelay(delayMs, TimeUnit.MILLISECONDS)
            .addTag(workTag(chatId, scheduleId))
            .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 15, TimeUnit.MINUTES)
            .setConstraints(new Constraints.Builder()
                .setRequiredNetworkType(NetworkType.CONNECTED)
                .build())
            .build();
    }

    /** Cancel a previously scheduled message — removes the queued WorkManager job, the alarm
     *  and the Firebase queue entry. */
    public static void cancel(Context ctx, String chatId, String scheduleId) {
        WorkManager.getInstance(ctx).cancelAllWorkByTag(workTag(chatId, scheduleId));
        ChatScheduledAlarmReceiver.disarm(ctx, chatId, scheduleId);
        FirebaseUtils.getScheduledMessagesRef(chatId).child(scheduleId).removeValue();
    }

    private static String workTag(String chatId, String scheduleId) {
        return "scheduled_msg_" + chatId + "_" + scheduleId;
    }
}
