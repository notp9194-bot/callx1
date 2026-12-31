package com.callx.app.sync;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.os.Build;
import android.util.Log;

import androidx.annotation.NonNull;
import androidx.work.Constraints;
import androidx.work.Data;
import androidx.work.ExistingWorkPolicy;
import androidx.work.NetworkType;
import androidx.work.OneTimeWorkRequest;
import androidx.work.OutOfQuotaPolicy;
import androidx.work.WorkManager;
import androidx.work.Worker;
import androidx.work.WorkerParameters;

import com.callx.app.db.AppDatabase;
import com.callx.app.utils.FirebaseUtils;
import com.callx.app.utils.GroupMessageStatusSync;
import com.callx.app.utils.SecurityManager;
import com.google.android.gms.tasks.Task;
import com.google.android.gms.tasks.Tasks;
import com.google.firebase.database.DataSnapshot;
import com.google.firebase.database.DatabaseReference;
import com.google.firebase.database.ServerValue;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;

/**
 * "Mark as read" from a notification: unread counter, readState, read receipts and the sender's ticks.
 * Runs when there is a network, also if the app was killed.
 */
public class MarkReadWorker extends Worker {
    private static final String TAG = "MarkReadWorker";

    public MarkReadWorker(@NonNull Context context, @NonNull WorkerParameters params) {
        super(context, params);
    }

    /** From the receiver: clears the local badge at once and queues the server part. {@code id} = partner or group. */
    public static void start(Context context, boolean group, String id, String chatId,
                             BroadcastReceiver.PendingResult pending) {
        final Context app = context.getApplicationContext();
        final long clickedAt = System.currentTimeMillis();
        new Thread(() -> {
            try {
                final String me = FirebaseUtils.getCurrentUid();
                final String chat = group ? id
                        : chatId != null && !chatId.isEmpty() ? chatId : FirebaseUtils.getChatId(me, id);
                if (group) AppDatabase.getInstance(app).groupDao().clearUnread(id);
                else AppDatabase.getInstance(app).chatDao().updateUnread(chat, 0);
                final OneTimeWorkRequest.Builder b = new OneTimeWorkRequest.Builder(MarkReadWorker.class)
                        .setInputData(new Data.Builder().putBoolean("group", group).putString("id", id)
                                .putString("chat", chat).putString("me", me).putLong("at", clickedAt).build())
                        .setConstraints(new Constraints.Builder()
                                .setRequiredNetworkType(NetworkType.CONNECTED).build());
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                    b.setExpedited(OutOfQuotaPolicy.RUN_AS_NON_EXPEDITED_WORK_REQUEST);
                }
                WorkManager.getInstance(app)
                        .enqueueUniqueWork("mark_read_" + chat, ExistingWorkPolicy.REPLACE, b.build())
                        .getResult().get(5, TimeUnit.SECONDS);
            } catch (Exception e) {
                Log.w(TAG, "could not queue mark-read", e);
            } finally {
                pending.finish();
            }
        }, "mark-read").start();
    }

    @NonNull @Override public Result doWork() {
        final String id = getInputData().getString("id");
        final String chat = getInputData().getString("chat");
        final String me = getInputData().getString("me");
        // Another account signed in since the tap: not ours to mark.
        if (id == null || chat == null || me == null || !me.equals(FirebaseUtils.getCurrentUid())) {
            return Result.success();
        }
        final long cutoff = getInputData().getLong("at", 0L) + 5_000L;
        try {
            if (getInputData().getBoolean("group", false)) markGroup(id, me, cutoff);
            else markContact(chat, me, id, cutoff);
            return Result.success();
        } catch (Exception e) {
            Log.w(TAG, "mark-read failed", e);
            return getRunAttemptCount() < 5 ? Result.retry() : Result.failure();
        }
    }

    private static <T> T await(Task<T> task) throws Exception {
        return Tasks.await(task, 15, TimeUnit.SECONDS);
    }

    private int window(Long unread) {
        if (getRunAttemptCount() > 0) return 200;   // the counter may already be cleared
        return (int) Math.max(30, Math.min(200, (unread != null ? unread : 0) + 20));
    }

    private static long time(DataSnapshot msg) {
        final Long t = msg.child("timestamp").getValue(Long.class);
        return t != null ? t : 0L;
    }

    private void markContact(String chat, String me, String partner, long cutoff) throws Exception {
        final DatabaseReference mine = FirebaseUtils.getContactsRef(me).child(partner);
        final DataSnapshot row = await(mine.get());
        final DatabaseReference messages = FirebaseUtils.db().getReference("messages").child(chat);
        final Task<DataSnapshot> fetch = messages.orderByChild("timestamp")
                .limitToLast(window(row.child("unread").getValue(Long.class))).get();
        final Long lastAt = row.child("lastMessageAt").getValue(Long.class);
        final boolean early = lastAt != null && lastAt <= cutoff;
        if (early) {
            await(mine.child("unread").setValue(0));
            FirebaseUtils.markChatRead(chat, me);
        }
        final DataSnapshot recent = await(fetch);
        final boolean receipts = SecurityManager.get(getApplicationContext()).isReadReceiptsEnabled();

        final Map<String, Object> updates = new HashMap<>();
        final Set<String> acked = new HashSet<>();
        int newer = 0;   // arrived after the tap: stays unread
        for (DataSnapshot m : recent.getChildren()) {
            if (!partner.equals(m.child("senderId").getValue(String.class))) continue;
            if (time(m) > cutoff) { newer++; continue; }
            final String status = m.child("status").getValue(String.class);
            if ("read".equals(status)) continue;
            final boolean delivered = "delivered".equals(status);
            if (!receipts && delivered) continue;
            final String key = m.getKey();
            updates.put(key + "/status", receipts ? "read" : "delivered");
            if (!delivered) updates.put(key + "/deliveredAt", ServerValue.TIMESTAMP);
            if (receipts) updates.put(key + "/readAt", ServerValue.TIMESTAMP);
            acked.add(key);
        }
        if (!early) {
            await(mine.child("unread").setValue(newer));
            FirebaseUtils.markChatRead(chat, me);
        }
        if (updates.isEmpty()) return;
        await(messages.updateChildren(updates));

        for (String key : acked) {
            FirebaseUtils.getDeliveryPendingRef().child(key).removeValue();
            if (receipts) AppDatabase.getInstance(getApplicationContext()).messageDao().updateStatus(key, "read");
        }
        final String last = row.child("lastMessageId").getValue(String.class);
        if (last != null && acked.contains(last)) {
            await(FirebaseUtils.getContactsRef(partner).child(me).child("lastMessageStatus")
                    .setValue(receipts ? "read" : "delivered"));
        }
    }

    private void resetGroupCounter(String groupId, String me, int newer) throws Exception {
        final Map<String, Object> counters = new HashMap<>();
        counters.put("groups/" + groupId + "/unread/" + me, newer);
        counters.put("userGroupMeta/" + me + "/" + groupId + "/unread", newer > 0 ? newer : null);
        await(FirebaseUtils.db().getReference().updateChildren(counters));
        FirebaseUtils.markChatRead(groupId, me);
    }

    /** Same receipts as opening the group screen. */
    private void markGroup(String groupId, String me, long cutoff) throws Exception {
        final DatabaseReference group = FirebaseUtils.db().getReference("groups").child(groupId);
        final Task<DataSnapshot> unreadRead = group.child("unread").child(me).get();
        final Task<DataSnapshot> lastRead = group.child("lastMessageAt").get();
        final Long unread = await(unreadRead).getValue(Long.class);
        final DatabaseReference messages = FirebaseUtils.getGroupMessagesRef(groupId);
        final Task<DataSnapshot> fetch = messages.orderByChild("timestamp").limitToLast(window(unread)).get();
        final Long lastAt = await(lastRead).getValue(Long.class);
        final boolean early = lastAt != null && lastAt <= cutoff;
        if (early) resetGroupCounter(groupId, me, 0);
        final DataSnapshot recent = await(fetch);

        final Map<String, Object> stamps = new HashMap<>();
        final List<GroupMessageStatusSync.Ack> delivered = new ArrayList<>();
        final List<GroupMessageStatusSync.Ack> read = new ArrayList<>();
        int newer = 0;
        for (DataSnapshot m : recent.getChildren()) {
            final String sender = m.child("senderId").getValue(String.class);
            if (sender == null || me.equals(sender) || "system".equals(sender)) continue;
            if (time(m) > cutoff) { newer++; continue; }
            if (m.child("readBy").hasChild(me)) continue;
            final String key = m.getKey();
            if (!m.child("deliveredBy").hasChild(me)) {
                stamps.put(key + "/deliveredBy/" + me, ServerValue.TIMESTAMP);
                delivered.add(new GroupMessageStatusSync.Ack(key, sender, false, true));
            }
            stamps.put(key + "/readBy/" + me, ServerValue.TIMESTAMP);
            read.add(new GroupMessageStatusSync.Ack(key, sender, false, true));
        }

        if (!early) resetGroupCounter(groupId, me, newer);
        if (stamps.isEmpty()) return;
        await(messages.updateChildren(stamps));

        final Set<String> members = new HashSet<>();
        for (DataSnapshot member : await(group.child("members").get()).getChildren()) members.add(member.getKey());
        GroupMessageStatusSync.ackDeliveredBatch(messages, delivered, me, members, groupId);
        GroupMessageStatusSync.ackReadBatch(messages, read, me, members, groupId);
    }
}
