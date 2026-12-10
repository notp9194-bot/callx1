package com.callx.app.conversation.workers;

import android.content.Context;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.work.Worker;
import androidx.work.WorkerParameters;

import com.callx.app.conversation.controllers.ChatViewOnceController;
import com.callx.app.utils.FirebaseUtils;
import com.google.firebase.database.DataSnapshot;
import com.google.firebase.database.DatabaseError;
import com.google.firebase.database.DatabaseReference;
import com.google.firebase.database.MutableData;
import com.google.firebase.database.Transaction;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/**
 * ViewOnceExpiryWorker — Feature 7: runs after viewOnceExpiresAt to mark message expired.
 *
 * Enqueued by ChatActivity.scheduleViewOnceExpiry() when sender picks an expiry duration.
 *
 * v1374: ONE atomic transaction (was read round-trip + separate write round-trip, with a race
 * where a receiver opening in between got overwritten by "expired"). The message is wiped only if
 * viewOnceState is still "sent" at commit time; if the receiver opened/revoked it the transaction
 * aborts and nothing is written.
 */
public class ViewOnceExpiryWorker extends Worker {

    public ViewOnceExpiryWorker(@NonNull Context context, @NonNull WorkerParameters params) {
        super(context, params);
    }

    @NonNull
    @Override
    public Result doWork() {
        String messageId = getInputData().getString("messageId");
        String chatId    = getInputData().getString("chatId");
        if (messageId == null || chatId == null) return Result.failure();

        DatabaseReference msgRef = FirebaseUtils.db()
                .getReference("chats").child(chatId).child("messages").child(messageId);

        final CountDownLatch latch = new CountDownLatch(1);
        final boolean[] failed = {false};

        msgRef.runTransaction(new Transaction.Handler() {
            @NonNull @Override
            public Transaction.Result doTransaction(@NonNull MutableData d) {
                // First pass may run on an empty local cache: commit unchanged so Firebase re-runs
                // us with the real server value (aborting here would skip the server check).
                if (d.getValue() == null) return Transaction.success(d);
                final String state = d.child(ChatViewOnceController.FIELD_VIEW_ONCE_STATE).getValue(String.class);
                if (!ChatViewOnceController.STATE_SENT.equals(state)) return Transaction.abort(); // opened / revoked / expired
                d.child(ChatViewOnceController.FIELD_VIEW_ONCE_STATE).setValue(ChatViewOnceController.STATE_EXPIRED);
                d.child(ChatViewOnceController.FIELD_DELETED).setValue(true);
                d.child(ChatViewOnceController.FIELD_TEXT).setValue("");
                d.child(ChatViewOnceController.FIELD_MEDIA_URL).setValue(null);
                d.child(ChatViewOnceController.FIELD_THUMBNAIL_URL).setValue(null);
                d.child("fileName").setValue(null);
                d.child(ChatViewOnceController.FIELD_MEDIA_ITEMS).setValue(null); // multi_media wipe
                return Transaction.success(d);
            }

            @Override
            public void onComplete(@Nullable DatabaseError error, boolean committed, @Nullable DataSnapshot snap) {
                failed[0] = (error != null);   // abort (committed=false, error=null) is a normal "skip"
                latch.countDown();
            }
        }, false);   // applyLocally=false: no local event flicker for a background worker

        boolean done = false;
        try { done = latch.await(10, TimeUnit.SECONDS); } catch (InterruptedException ignored) {}
        return (done && !failed[0]) ? Result.success() : Result.retry();
    }
}
