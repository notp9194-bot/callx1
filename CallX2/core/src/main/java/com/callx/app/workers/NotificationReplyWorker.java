package com.callx.app.workers;

import android.content.Context;
import androidx.annotation.NonNull;
import androidx.work.Worker;
import androidx.work.WorkerParameters;
import com.callx.app.db.AppDatabase;
import com.callx.app.db.entity.MessageEntity;
import com.callx.app.utils.FirebaseUtils;
import com.callx.app.utils.PushNotify;
import com.google.firebase.database.DatabaseReference;
import java.util.HashMap;
import java.util.Map;

/**
 * NotificationReplyWorker — Fix 3 & 8
 *
 * Pehle reply aur group-reply dono NotificationActionReceiver mein
 * new Thread() se hote the — killed state mein OS thread kill kar deta tha.
 *
 * Ab WorkManager use karo: guaranteed execution even in killed/doze state.
 * Supports both 1-1 chat (isGroup=false) and group (isGroup=true).
 */
public class NotificationReplyWorker extends Worker {

    public NotificationReplyWorker(@NonNull Context context,
                                   @NonNull WorkerParameters params) {
        super(context, params);
    }

    /** Returns the E2E envelope, or null when no key could be set up. */
    private String encrypt(boolean isGroup, String myUid, String partnerUid, String chatId, String text) {
        try {
            final java.util.concurrent.CountDownLatch ready = new java.util.concurrent.CountDownLatch(1);
            if (isGroup) {
                com.callx.app.utils.GroupE2EManager g =
                        com.callx.app.utils.GroupE2EManager.getInstance(getApplicationContext());
                g.ensureGroupCrypto(chatId, myUid, rotated -> ready.countDown());
                // Never encrypt with a key the members may not have (or a pre-rotation one).
                if (!ready.await(8, java.util.concurrent.TimeUnit.SECONDS)) return null;
                return g.encryptGroupMessage(text, chatId);
            }
            com.callx.app.utils.E2EEncryptionManager e =
                    com.callx.app.utils.E2EEncryptionManager.getInstance(getApplicationContext());
            e.ensureSession(myUid, partnerUid, ok -> ready.countDown());
            ready.await(8, java.util.concurrent.TimeUnit.SECONDS);
            return e.encrypt(text, partnerUid);
        } catch (Exception ex) {
            android.util.Log.w("NotificationReplyWorker", "encrypt failed: " + ex.getMessage());
            return null;
        }
    }

    @NonNull
    @Override
    public Result doWork() {
        String myUid      = getInputData().getString("myUid");
        String myName     = getInputData().getString("myName");
        String chatId     = getInputData().getString("chatId");   // groupId for group
        String partnerUid = getInputData().getString("partnerUid"); // null for group
        String groupName  = getInputData().getString("groupName");  // Fix 11: group name
        String text       = getInputData().getString("text");
        boolean isGroup   = getInputData().getBoolean("isGroup", false);

        if (myUid == null || chatId == null || text == null || text.isEmpty()) {
            return Result.failure();
        }

        try {
            AppDatabase db = AppDatabase.getInstance(getApplicationContext());

            // v1588: one message key per reply, kept across retries (no duplicate messages).
            android.content.SharedPreferences pending = getApplicationContext()
                    .getSharedPreferences("notif_reply_pending", Context.MODE_PRIVATE);
            final String job = getId().toString();
            final DatabaseReference parent = isGroup
                ? FirebaseUtils.getGroupMessagesRef(chatId)
                : FirebaseUtils.getMessagesRef(chatId);
            String msgKey = pending.getString(job + ":key", null);
            if (msgKey == null) {
                msgKey = parent.push().getKey();
                if (msgKey == null) return Result.retry();
                pending.edit().putString(job + ":key", msgKey).apply();
            }
            final DatabaseReference msgRef = parent.child(msgKey);

            // v1588: E2E, same as a send from the chat screen. The envelope is kept for retries.
            String wire = pending.getString(job + ":wire", null);
            if (wire == null) {
                wire = encrypt(isGroup, myUid, partnerUid, chatId, text);
                if (wire != null) {
                    pending.edit().putString(job + ":wire", wire).apply();
                } else if (isGroup || getRunAttemptCount() < 3) { // v1686: a group reply is never sent in clear
                    return Result.retry();
                }
                // Still no key after 3 tries: send as the chat screen does when encryption fails.
            }
            if (wire != null) {
                if (isGroup) {
                    com.callx.app.utils.GroupE2EManager.getInstance(getApplicationContext())
                            .cacheOwnPlaintext(msgKey, text);
                } else {
                    com.callx.app.utils.E2EEncryptionManager.getInstance(getApplicationContext())
                            .cacheOwnPlaintext(msgKey, text);
                }
            }
            final String preview = wire != null ? "🔒 Message" : text;

            // Step 2: Room mein pending status ke saath save karo (offline-first)
            MessageEntity entity = new MessageEntity();
            entity.id         = msgKey;
            entity.chatId     = chatId;
            entity.senderId   = myUid;
            entity.senderName = myName;
            entity.text       = text;
            entity.type       = "text";
            entity.timestamp  = System.currentTimeMillis();
            entity.status     = "pending";
            entity.isGroup    = isGroup;
            entity.syncedAt   = System.currentTimeMillis();
            db.messageDao().insertMessage(entity);

            // Step 3: Firebase push karo
            Map<String, Object> m = new HashMap<>();
            m.put("id",         msgKey);
            m.put("senderId",   myUid);
            m.put("senderName", myName);
            m.put("text",       wire != null ? wire : text);
            m.put("type",       "text");
            m.put("timestamp",  entity.timestamp);

            // Synchronous set via CountDownLatch (Worker thread pe safe hai)
            final boolean[] success = {false};
            final java.util.concurrent.CountDownLatch latch =
                new java.util.concurrent.CountDownLatch(1);

            msgRef.setValue(m)
                .addOnSuccessListener(unused -> { success[0] = true; latch.countDown(); })
                .addOnFailureListener(e -> latch.countDown());

            latch.await(10, java.util.concurrent.TimeUnit.SECONDS);

            if (success[0]) {
                // Room mein status update karo
                db.messageDao().updateStatus(msgKey, "sent");
                pending.edit().remove(job + ":key").remove(job + ":wire").apply();

                if (isGroup) {
                    // Group meta update
                    Map<String, Object> meta = new HashMap<>();
                    meta.put("lastMessage",     preview);
                    meta.put("lastSenderName",  myName);
                    meta.put("lastMessageAt",   entity.timestamp);
                    meta.put("unread/" + myUid, 0);
                    FirebaseUtils.db().getReference("groups").child(chatId)
                        .updateChildren(meta);

                    // Fanout — baaki members ko notify karo
                    PushNotify.notifyGroupRich(chatId, myUid, myName, "",
                        msgKey, "group_message", preview, "");
                } else {
                    // 1-1 chat: last message + unread counters update
                    // v1144: one multi-path update (my row unread=0, partner row unread +1).
                    Map<String, Object> rowUpd = new HashMap<>(4);
                    rowUpd.put("lastMessage",   preview);
                    rowUpd.put("lastMessageAt", entity.timestamp);
                    rowUpd.put("lastMessageType", "text");
                    rowUpd.put("lastMessageSenderUid", myUid);
                    rowUpd.put("lastMessageStatus", "sent");
                    rowUpd.put("lastMessageId", msgKey);
                    FirebaseUtils.pushContactRows(myUid, partnerUid, rowUpd, true, true);

                    // Partner ko notify karo
                    PushNotify.notifyMessage(partnerUid, myUid, myName, chatId,
                        msgKey, wire != null ? wire : text, "message", "");
                }
                return Result.success();
            } else {
                // Firebase fail — message Room mein pending hai, SyncWorker retry karega
                return Result.retry();
            }
        } catch (Exception e) {
            android.util.Log.e("NotificationReplyWorker", "doWork failed", e);
            return Result.retry();
        }
    }
}
