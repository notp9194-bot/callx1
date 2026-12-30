package com.callx.app.sync;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;

import androidx.core.app.NotificationManagerCompat;

import com.callx.app.db.AppDatabase;
import com.callx.app.db.entity.OutboxOperationEntity;

/** v1704: "Sab rokein" and "Retry" of the outbox notifications. */
public class OutboxActionReceiver extends BroadcastReceiver {
    static final String ACTION_CANCEL = "com.callx.app.outbox.CANCEL";
    static final String ACTION_RETRY = "com.callx.app.outbox.RETRY";
    static final String EXTRA_MESSAGE_ID = "messageId";

    @Override
    public void onReceive(Context context, Intent intent) {
        final Context app = context.getApplicationContext();
        final String action = intent.getAction();
        final String messageId = intent.getStringExtra(EXTRA_MESSAGE_ID);
        final PendingResult pending = goAsync();
        com.callx.app.utils.AppBgExecutor.execute(() -> {
            try {
                AppDatabase db = AppDatabase.getInstance(app);
                if (ACTION_CANCEL.equals(action)) {
                    for (OutboxOperationEntity op : db.outboxOperationDao().getMediaUploads()) {
                        if ("failed".equals(op.state)) continue;
                        db.outboxOperationDao().deleteForMessage(op.messageId, OfflineOutbox.OP_MEDIA_UPLOAD);
                        db.messageDao().updateStatus(op.messageId, "failed");
                    }
                } else if (ACTION_RETRY.equals(action) && messageId != null) {
                    NotificationManagerCompat.from(app).cancel(messageId, 0);
                    db.outboxOperationDao().reviveFailed(messageId);
                    db.messageDao().updateStatus(messageId, "pending");
                    OfflineOutbox.kick(app);
                }
            } finally {
                pending.finish();
            }
        });
    }
}
