package com.callx.app.sync;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.os.Build;

import androidx.core.app.NotificationCompat;
import androidx.core.app.NotificationManagerCompat;
import androidx.work.ForegroundInfo;

/** v1704: upload progress (with stop) and "not sent" (with retry) notifications of the outbox. */
final class OutboxNotifier {
    private static final String CHANNEL = "callx_outbox";
    private static final int PROGRESS_ID = 0x0B0C;

    private OutboxNotifier() {}

    static ForegroundInfo progress(Context ctx, int done, int total) {
        Notification n = builder(ctx)
                .setSmallIcon(android.R.drawable.stat_sys_upload)
                .setContentTitle("Media bhej rahe hain")
                .setContentText(done + " / " + total)
                .setProgress(total, done, done == 0)
                .setOngoing(true)
                .setOnlyAlertOnce(true)
                .addAction(0, "Sab rokein", action(ctx, OutboxActionReceiver.ACTION_CANCEL, null))
                .build();
        return Build.VERSION.SDK_INT >= 29
                ? new ForegroundInfo(PROGRESS_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
                : new ForegroundInfo(PROGRESS_ID, n);
    }

    static void failed(Context ctx, String messageId) {
        try {
            NotificationManagerCompat.from(ctx).notify(messageId, 0, builder(ctx)
                    .setSmallIcon(android.R.drawable.stat_notify_error)
                    .setContentTitle("Message nahi gaya")
                    .setContentText("Dobara bhejne ke liye Retry dabayein")
                    .setAutoCancel(true)
                    .addAction(0, "Retry", action(ctx, OutboxActionReceiver.ACTION_RETRY, messageId))
                    .build());
        } catch (SecurityException ignored) { }   // notification permission not granted
    }

    private static NotificationCompat.Builder builder(Context ctx) {
        if (Build.VERSION.SDK_INT >= 26) {
            NotificationManager nm = ctx.getSystemService(NotificationManager.class);
            if (nm != null) nm.createNotificationChannel(new NotificationChannel(
                    CHANNEL, "Sending", NotificationManager.IMPORTANCE_LOW));
        }
        return new NotificationCompat.Builder(ctx, CHANNEL);
    }

    private static PendingIntent action(Context ctx, String action, String messageId) {
        Intent i = new Intent(ctx, OutboxActionReceiver.class).setAction(action)
                .putExtra(OutboxActionReceiver.EXTRA_MESSAGE_ID, messageId);
        int request = messageId != null ? messageId.hashCode() : 0;
        return PendingIntent.getBroadcast(ctx, request, i,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
    }
}
