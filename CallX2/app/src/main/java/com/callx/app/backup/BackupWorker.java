package com.callx.app.backup;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.ServiceInfo;
import android.os.Build;
import android.util.Base64;
import androidx.annotation.NonNull;
import androidx.core.app.NotificationCompat;
import androidx.work.Constraints;
import androidx.work.Data;
import androidx.work.ExistingWorkPolicy;
import androidx.work.ForegroundInfo;
import androidx.work.NetworkType;
import androidx.work.OneTimeWorkRequest;
import androidx.work.WorkManager;
import androidx.work.Worker;
import androidx.work.WorkerParameters;
import com.callx.app.R;
import com.google.android.gms.auth.api.identity.AuthorizationResult;
import com.google.android.gms.auth.api.identity.Identity;
import com.google.android.gms.tasks.Tasks;
import com.google.firebase.auth.FirebaseAuth;
import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.io.Writer;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.TimeUnit;

/**
 * Runs the daily backup, "Backup now" and restore in the background with a progress notification.
 * No password or token travels in the work data: keys are read from the encrypted preferences.
 */
public class BackupWorker extends Worker {
    static final String MODE = "mode", AUTO = "auto", BACKUP = "backup", RESTORE = "restore", MEDIA = "media";
    static final String MEDIA_WORK = "cloud_backup_media";
    private static final String CHANNEL = "chat_backup";
    private static final int PROGRESS_ID = 41001, RESULT_ID = 41002, MEDIA_ID = 41003;

    private long shownAt;

    public BackupWorker(@NonNull Context c, @NonNull WorkerParameters p) { super(c, p); }

    /** The downloaded backup waiting to be restored. */
    static File restoreFile(Context c) { return new File(c.getFilesDir(), "restore.cxb"); }

    /** Media still to be downloaded after a restore, one URL per line. */
    private static File mediaList(Context c) { return new File(c.getFilesDir(), "restore_media.txt"); }

    static File changeFile(Context c, int n) { return new File(c.getFilesDir(), "restore.cxb.d" + n); }

    @NonNull @Override public Result doWork() {
        Context c = getApplicationContext();
        String mode = getInputData().getString(MODE);
        if (mode == null) mode = AUTO;   // periodic work, including the one scheduled by older builds
        try {
            SharedPreferences p = BackupEngine.prefs(c);
            if (MEDIA.equals(mode)) return media(c, p);
            boolean restoring = RESTORE.equals(mode);
            String owner = p.getString(restoring ? "ruid" : "uid", "");
            if (FirebaseAuth.getInstance().getCurrentUser() == null || !BackupEngine.uid().equals(owner)) {
                return AUTO.equals(mode) ? Result.success() : fail(c, mode, "Account badal gaya hai");
            }
            foreground(c, restoring ? "Restore chal raha hai" : "Backup chal raha hai", 0, 0);

            String token = null;
            try {
                AuthorizationResult auth = Tasks.await(Identity.getAuthorizationClient(c)
                        .authorize(BackupEngine.authRequest(c)), 30, TimeUnit.SECONDS);
                if (!auth.hasResolution()) token = auth.getAccessToken();
            } catch (Exception e) {
                if (!restoring) throw e;   // messages can be restored without Drive
            }
            if (token == null && !restoring)
                return fail(c, mode, "Google permission khatam ho gayi. Kholkar Backup now dabao.");

            BackupEngine.Progress progress = (what, done, total) -> report(c, what, done, total);
            return restoring ? restore(c, p, progress) : backup(c, p, token, progress);
        } catch (IllegalStateException e) {   // nothing to back up, or the wrong account
            return AUTO.equals(mode) ? Result.success() : fail(c, mode, e.getMessage());
        } catch (Exception e) {
            StepTimer.note(c, mode + " | ERROR " + e.getClass().getSimpleName() + ": " + e.getMessage());
            if (getRunAttemptCount() < 3) return Result.retry();
            return fail(c, mode, e.getMessage());
        }
    }

    private Result backup(Context c, SharedPreferences p, String token, BackupEngine.Progress progress)
            throws Exception {
        BackupEngine.Outcome out = BackupEngine.backup(c, token,
                Base64.decode(p.getString("key", ""), Base64.NO_WRAP),
                Base64.decode(p.getString("salt", ""), Base64.NO_WRAP), progress);
        if (out.mediaFailed > 0) {
            String why = out.mediaFailed + " media files upload nahi hui. Messages ka backup ho gaya.";
            p.edit().putString("error", why).apply();
            notifyResult(c, "Backup adhoora", why);
        } else {
            p.edit().remove("error").apply();
            ((NotificationManager) c.getSystemService(Context.NOTIFICATION_SERVICE)).cancel(RESULT_ID);
        }
        return Result.success(new Data.Builder()
                .putString("msg", out.messages + " messages ka backup ho gaya."
                        + (out.mediaFailed > 0 ? " " + out.mediaFailed + " media files reh gayi." : "")).build());
    }

    private Result restore(Context c, SharedPreferences p, BackupEngine.Progress progress)
            throws Exception {
        File file = restoreFile(c);
        if (!file.exists()) return fail(c, RESTORE, "Backup file nahi mili, dobara Restore dabao");
        byte[] key = Base64.decode(p.getString("rkey", ""), Base64.NO_WRAP);
        byte[] salt = BackupCrypto.saltOf(file);
        List<File> files = new ArrayList<>();
        for (int i = p.getInt("rchanges", 0); i > 0; i--) files.add(changeFile(c, i));
        files.add(file);
        BackupEngine.Outcome out = BackupEngine.restore(c, files, key, progress);
        BackupEngine.remember(c, key, salt);
        boolean newKey = p.getString("recovery", null) == null;
        if (newKey) p.edit().putString("recovery", RecoveryKey.create()).apply();
        cleanRestore(c, p);
        String msg = out.messages + " messages wapas aa gaye."
                + (out.media.isEmpty() ? "" : " Media files peeche aa rahi hain.");
        if (!out.media.isEmpty()) startMedia(c, p, out.media);
        notifyResult(c, "Restore ho gaya", msg);
        return Result.success(new Data.Builder().putString("msg", msg)
                .putBoolean("restored", true).putBoolean("newKey", newKey).build());
    }

    private static void startMedia(Context c, SharedPreferences p, Set<String> urls) throws Exception {
        try (Writer w = new OutputStreamWriter(new FileOutputStream(mediaList(c)), "UTF-8")) {
            for (String url : urls) w.write(url + "\n");
        }
        p.edit().putString("muid", BackupEngine.uid()).apply();
        WorkManager.getInstance(c).enqueueUniqueWork(MEDIA_WORK, ExistingWorkPolicy.REPLACE,
                new OneTimeWorkRequest.Builder(BackupWorker.class)
                        .setInputData(new Data.Builder().putString(MODE, MEDIA).build())
                        .setConstraints(new Constraints.Builder()
                                .setRequiredNetworkType(NetworkType.CONNECTED).build())
                        .build());
    }

    /** Runs after a restore, so chats are usable while files arrive. A rerun skips what is already there. */
    private Result media(Context c, SharedPreferences p) {
        File list = mediaList(c);
        try {
            if (!list.exists() || FirebaseAuth.getInstance().getCurrentUser() == null
                    || !BackupEngine.uid().equals(p.getString("muid", ""))) return Result.success();
            foreground(c, "Media files wapas aa rahi hain", 0, 0);
            AuthorizationResult auth = Tasks.await(Identity.getAuthorizationClient(c)
                    .authorize(BackupEngine.authRequest(c)), 30, TimeUnit.SECONDS);
            if (auth.hasResolution() || auth.getAccessToken() == null) {
                notifyResult(c, "Media ruk gayi", "Google permission chahiye. Dobara Restore dabao.");
                return Result.success();
            }
            Set<String> urls = new LinkedHashSet<>();
            try (BufferedReader in = new BufferedReader(new InputStreamReader(new FileInputStream(list), "UTF-8"))) {
                for (String line = in.readLine(); line != null; line = in.readLine()) urls.add(line);
            }
            int failed = BackupEngine.restoreMedia(c, auth.getAccessToken(), urls,
                    (what, done, total) -> report(c, what, done, total));
            if (failed > 0 && getRunAttemptCount() < 3) return Result.retry();
            list.delete();
            notifyResult(c, "Media aa gayi", failed > 0 ? failed + " files nahi aa payi." : "Saari files aa gayi.");
        } catch (Exception e) {
            StepTimer.note(c, "restore media | ERROR " + e.getClass().getSimpleName() + ": " + e.getMessage());
            if (getRunAttemptCount() < 3) return Result.retry();
            notifyResult(c, "Media ruk gayi", e.getMessage() + ". Dobara Restore dabao.");
        }
        return Result.success();
    }

    private static void cleanRestore(Context c, SharedPreferences p) {
        restoreFile(c).delete();
        for (int i = p.getInt("rchanges", 0); i > 0; i--) changeFile(c, i).delete();
        p.edit().remove("rkey").remove("ruid").remove("rchanges").apply();
    }

    private Result fail(Context c, String mode, String why) {
        StepTimer.note(c, mode + " | FAILED: " + why);
        try {
            SharedPreferences p = BackupEngine.prefs(c);
            if (RESTORE.equals(mode)) cleanRestore(c, p);
            else p.edit().putString("error", why).apply();
        } catch (Exception ignored) {}
        notifyResult(c, RESTORE.equals(mode) ? "Restore ruk gaya" : "Backup ruk gaya", why);
        return Result.failure(new Data.Builder().putString("msg", "Nahi ho paya: " + why).build());
    }

    private void report(Context c, String what, int done, int total) {
        if (isStopped()) throw new java.util.concurrent.CancellationException();
        long now = System.currentTimeMillis();
        if (now - shownAt < 500 && done != total) return;   // notifications are rate limited
        shownAt = now;
        setProgressAsync(new Data.Builder().putString("what", what)
                .putInt("done", done).putInt("total", total).build());
        foreground(c, what, done, total);
    }

    private static NotificationCompat.Builder builder(Context c, String title, String text) {
        NotificationManager nm = (NotificationManager) c.getSystemService(Context.NOTIFICATION_SERVICE);
        if (Build.VERSION.SDK_INT >= 26) nm.createNotificationChannel(
                new NotificationChannel(CHANNEL, "Chat backup", NotificationManager.IMPORTANCE_LOW));
        PendingIntent open = PendingIntent.getActivity(c, 0, new Intent(c, CloudBackupActivity.class),
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
        return new NotificationCompat.Builder(c, CHANNEL).setSmallIcon(R.drawable.ic_notifications)
                .setContentTitle(title).setContentText(text).setContentIntent(open);
    }

    private void foreground(Context c, String text, int done, int total) {
        Notification n = builder(c, text, total > 0 ? done + " / " + total : "")
                .setProgress(total, done, total == 0).setOngoing(true).setOnlyAlertOnce(true).build();
        try {
            int id = MEDIA.equals(getInputData().getString(MODE)) ? MEDIA_ID : PROGRESS_ID;
            setForegroundAsync(Build.VERSION.SDK_INT >= 29
                    ? new ForegroundInfo(id, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
                    : new ForegroundInfo(id, n)).get(10, TimeUnit.SECONDS);
        } catch (Exception ignored) {}   // Android may refuse from the background: the work still runs
    }

    private static void notifyResult(Context c, String title, String text) {
        try {
            ((NotificationManager) c.getSystemService(Context.NOTIFICATION_SERVICE)).notify(RESULT_ID,
                    builder(c, title, text).setStyle(new NotificationCompat.BigTextStyle().bigText(text))
                            .setAutoCancel(true).build());
        } catch (SecurityException ignored) {}
    }
}
