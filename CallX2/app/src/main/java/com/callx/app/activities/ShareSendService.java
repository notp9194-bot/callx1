package com.callx.app.activities;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.Service;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;

import androidx.core.app.NotificationCompat;

import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/** Keeps the process (and the shared files' read permission) alive while a share is copied and queued. */
public class ShareSendService extends Service {
    static final String EXTRA_JOB = "job";
    private static final String CHANNEL = "share_send";
    private static final int NOTIFICATION = 71010;

    /** Network is back: do not wait for the WorkManager backoff. */
    public static void retryPending(android.content.Context context) {
        final android.content.Context app = context.getApplicationContext();
        new Thread(() -> ShareJobs.retryPending(app), "share-retry").start();
    }

    private final ExecutorService pool = Executors.newCachedThreadPool();
    private final Handler main = new Handler(Looper.getMainLooper());
    private int active;
    private int lastStartId;

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            getSystemService(NotificationManager.class).createNotificationChannel(
                    new NotificationChannel(CHANNEL, "Sending", NotificationManager.IMPORTANCE_LOW));
        }
        final Notification n = new NotificationCompat.Builder(this, CHANNEL)
                .setSmallIcon(android.R.drawable.stat_sys_upload)
                .setContentTitle("Sending messages\u2026")
                .setProgress(0, 0, true)
                .setOngoing(true)
                .build();
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(NOTIFICATION, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC);
        } else {
            startForeground(NOTIFICATION, n);
        }
        lastStartId = startId;
        final String id = intent == null ? null : intent.getStringExtra(EXTRA_JOB);
        if (id == null) {
            if (active == 0) stopSelf(startId);
            return START_NOT_STICKY;
        }
        active++;
        pool.execute(() -> {
            try {
                ShareJobs.run(getApplicationContext(), id);
            } finally {
                main.post(() -> {
                    if (--active == 0) stopSelf(lastStartId);
                });
            }
        });
        return START_NOT_STICKY;   // ShareJobWorker resumes after a kill
    }

    @Override
    public void onDestroy() {
        pool.shutdown();
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }
}
