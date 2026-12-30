package com.callx.app.backup;

import android.content.Intent;
import android.os.Bundle;
import android.text.InputType;
import android.widget.*;
import androidx.appcompat.widget.SwitchCompat;
import com.callx.app.R;
import androidx.activity.result.ActivityResultLauncher;
import androidx.activity.result.IntentSenderRequest;
import androidx.activity.result.contract.ActivityResultContracts;
import androidx.appcompat.app.AlertDialog;
import androidx.appcompat.app.AppCompatActivity;
import androidx.work.Constraints;
import androidx.work.Data;
import androidx.work.ExistingWorkPolicy;
import androidx.work.NetworkType;
import androidx.work.OneTimeWorkRequest;
import androidx.work.WorkInfo;
import androidx.work.WorkManager;
import com.google.android.gms.auth.api.identity.AuthorizationResult;
import com.google.android.gms.auth.api.identity.Identity;
import com.google.firebase.auth.FirebaseAuth;
import java.text.DateFormat;
import java.util.Date;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import org.json.JSONArray;

/** Settings > Chats: back up to Google Drive, or restore. */
public class CloudBackupActivity extends AppCompatActivity {
    private interface Task { void run(String token) throws Exception; }

    private final ExecutorService io = Executors.newSingleThreadExecutor();
    /** Screen reads only, so the card never waits behind a download. */
    private final ExecutorService reads = Executors.newSingleThreadExecutor();
    private BackupScreen ui;
    private TextView status, backupButton, lastBackup, details, account, storage;
    private ImageView badgeIcon;
    private SwitchCompat auto, media;
    private final TextView[] segments = new TextView[4];
    private static final int[] DAYS = {1, 7, 30, 0};
    private boolean working, binding;
    private volatile boolean hasKeyCached;
    private volatile long usedBytes;
    private org.json.JSONObject chosen;   // picked in Backup History; null = newest
    private Task pending;
    private boolean replaceOld;
    private ProgressBar progress;
    private static final String NOW = "cloud_backup_now";

    private final ActivityResultLauncher<IntentSenderRequest> consent = registerForActivityResult(
            new ActivityResultContracts.StartIntentSenderForResult(), result -> {
                try {
                    start(Identity.getAuthorizationClient(this)
                            .getAuthorizationResultFromIntent(result.getData()).getAccessToken());
                } catch (Exception e) { done("Google permission nahi mili"); }
            });

    @Override protected void onCreate(Bundle b) {
        super.onCreate(b);
        if (FirebaseAuth.getInstance().getCurrentUser() == null) { finish(); return; }
        build();
        setContentView(ui.root);
        getWindow().setStatusBarColor(ui.bg);
        boolean night = (getResources().getConfiguration().uiMode & 0x30) == 0x20;
        new androidx.core.view.WindowInsetsControllerCompat(getWindow(), ui.root).setAppearanceLightStatusBars(!night);
        showSettings();
        showSavedCard();
        showLastBackup();
        if (android.os.Build.VERSION.SDK_INT >= 33
                && checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS)
                != android.content.pm.PackageManager.PERMISSION_GRANTED)
            requestPermissions(new String[]{android.Manifest.permission.POST_NOTIFICATIONS}, 1);
        WorkManager.getInstance(this).getWorkInfosForUniqueWorkLiveData(NOW).observe(this, list -> {
            if (list != null && !list.isEmpty()) showWork(list.get(0));
        });
    }

    @Override protected void onDestroy() {
        io.shutdown();   // queued work still finishes
        reads.shutdown();
        super.onDestroy();
    }

    private void build() {
        ui = new BackupScreen(this);
        ui.header(this::finish, () -> ui.sheet("Backup Help",
                "1. Back Up Now dabao aur password banao.\n2. Recovery key likh kar rakho.\n"
                + "3. Naye phone par isi account se Restore Chats dabao.", new String[]{"OK"}, new Runnable[]{() -> {}}));
        ui.hero();

        LinearLayout top = ui.card();
        top.setPadding(ui.dp(12), ui.dp(14), ui.dp(12), ui.dp(14));
        LinearLayout first = ui.line();
        badgeIcon = ui.icon(R.drawable.ic_media_edit_check, android.graphics.Color.WHITE, 40, 8, null);
        first.addView(badgeIcon);
        LinearLayout words = ui.column();
        words.setPadding(ui.dp(12), 0, ui.dp(8), 0);
        lastBackup = ui.text("\u2026", 15, ui.ink, true);
        details = ui.text("", 12, ui.sub, false);
        words.addView(ui.text("Last Backup", 13, ui.sub, false));
        words.addView(lastBackup); words.addView(details);
        first.addView(words, BackupScreen.grow());
        backupButton = ui.text("Back Up Now", 14, android.graphics.Color.WHITE, true);
        backupButton.setPadding(ui.dp(14), ui.dp(13), ui.dp(14), ui.dp(13));
        ui.press(backupButton, ui.round(ui.accent, 26), 26, () -> idle(this::backupNow));
        first.addView(backupButton);
        top.addView(first);
        progress = new ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal);
        progress.setProgressTintList(android.content.res.ColorStateList.valueOf(ui.accent));
        progress.setIndeterminateTintList(android.content.res.ColorStateList.valueOf(ui.accent));
        progress.setVisibility(android.view.View.GONE);
        top.addView(progress, new LinearLayout.LayoutParams(-1, -2));
        status = ui.text("", 13, ui.sub, false);
        status.setVisibility(android.view.View.GONE);
        top.addView(status);

        ui.section("AUTO BACKUP");
        LinearLayout schedule = ui.card();
        auto = ui.toggle();
        ui.row(schedule, R.drawable.ic_calendar, ui.accent, "Auto Backup", null,
                "Back up your chats automatically", auto, () -> auto.toggle());
        auto.setOnCheckedChangeListener((v, on) -> {
            if (!binding) setDays(on ? BackupEngine.settings(this).getInt("lastDays", 1) : 0);
        });
        LinearLayout bar = ui.line();
        bar.setBackground(ui.round(ui.tint, 22));
        String[] names = {"Daily", "Weekly", "Monthly", "Off"};
        for (int i = 0; i < 4; i++) {
            final int days = DAYS[i];
            segments[i] = ui.text(names[i], 14, ui.ink, true);
            segments[i].setGravity(android.view.Gravity.CENTER);
            segments[i].setPadding(0, ui.dp(10), 0, ui.dp(10));
            segments[i].setOnClickListener(v -> setDays(days));
            bar.addView(segments[i], BackupScreen.grow());
        }
        LinearLayout.LayoutParams p = new LinearLayout.LayoutParams(-1, -2);
        p.setMargins(ui.dp(14), 0, ui.dp(14), ui.dp(12));
        schedule.addView(bar, p);

        LinearLayout options = ui.card();
        media = ui.toggle();
        ui.row(options, R.drawable.ic_gallery, ui.accent, "Include Media", null, "Photos, videos and files",
                media, () -> media.toggle());
        media.setOnCheckedChangeListener((v, on) -> { if (!binding) saveSettings("media", on); });
        ui.row(options, R.drawable.ic_google, 0, "Backup to Google Drive", null,
                "Store your backup in Google Drive", null, this::driveSheet);
        account = ui.row(options, R.drawable.ic_person, ui.accent, "Google Account", null, "Tap to choose",
                null, () -> idle(this::chooseAccount));
        SwitchCompat lock = ui.toggle();
        lock.setChecked(true);
        lock.setClickable(false);
        lock.setFocusable(false);
        ui.row(options, R.drawable.ic_lock, ui.accent, "Backup Encryption", "Beta", "End-to-end encrypted backup",
                lock, this::securitySheet);

        ui.section("ADVANCED SETTINGS");
        LinearLayout more = ui.card();
        ui.row(more, R.drawable.ic_history, ui.accent, "Backup History", null, "View previous backups",
                null, () -> idle(this::openHistory));
        ui.row(more, R.drawable.ic_media_edit_download, ui.accent, "Restore Chats", null,
                "Get messages back from Drive", null, () -> idle(() -> { chosen = null; askPassword(false); }));
        storage = ui.row(more, R.drawable.ic_backup_storage, ui.accent, "Manage Storage", null, "Tap to check",
                null, () -> idle(this::openStorage));
        ui.row(more, R.drawable.ic_preview_loop, ui.accent, "Reset Backup", null,
                "Clear current backup and start fresh", null, () -> idle(this::confirmReset));

        ui.row(ui.card(), R.drawable.ic_info, ui.accent, "About Backup", null,
                "Your chats are backed up to Google Drive and can be restored when you reinstall the app.",
                null, () -> ui.sheet("About Backup",
                        "Messages aapke password se encrypt hokar Google Drive ke app folder me save hote hain. "
                        + "Password aur recovery key dono kho gaye to backup nahi khulega.",
                        new String[]{"Copy log"}, new Runnable[]{this::copyReport}));
    }

    private void idle(Runnable run) {
        if (working) android.widget.Toast.makeText(this, "Abhi kaam chal raha hai",
                android.widget.Toast.LENGTH_SHORT).show();
        else run.run();
    }

    private void backupNow() {
        if (!replaceOld && hasKeyCached) authorize(token -> enqueue(BackupWorker.BACKUP));
        else askPassword(true);
    }

    private void driveSheet() {
        boolean wifi = BackupEngine.settings(this).getBoolean("wifi", true);
        ui.sheet("Google Drive", wifi ? "Auto backup sirf Wi-Fi par chalta hai."
                        : "Auto backup Wi-Fi ya mobile data par chalta hai.",
                new String[]{wifi ? "Mobile data bhi allow karo" : "Sirf Wi-Fi par chalao", "Back Up Now"},
                new Runnable[]{() -> saveSettings("wifi", !wifi), () -> idle(this::backupNow)});
    }

    private void securitySheet() {
        ui.sheet("Backup Encryption", "Backup hamesha encrypted rehta hai, ise band nahi kiya ja sakta.",
                new String[]{"Password badlo", "Recovery key dekho", "Fingerprint se restore on karo",
                        "Password bhool gaye?"},
                new Runnable[]{() -> idle(() -> askPassword(true)), this::showRecoveryKey,
                        () -> idle(this::fingerprint), () -> idle(this::forgot)});
    }

    private void fingerprint() {
        Passkey.create(this, new Passkey.Done() {
            @Override public void ok(String secret) {
                try {
                    BackupEngine.prefs(CloudBackupActivity.this).edit().putString("pksecret", secret).apply();
                    done("Fingerprint on ho gaya. Ab ek baar Back Up Now dabao.");
                } catch (Exception e) { done("Nahi ho paya: " + e.getMessage()); }
            }
            @Override public void fail(String why) { done(why); }
        });
    }

    private void forgot() {
        new AlertDialog.Builder(this)
                .setTitle("Naya backup banayein?")
                .setMessage("Recovery key likhi ho to Cancel karke Restore me wahi dalo. Nahi to is phone ke messages "
                        + "ka naya backup naye password se banega.")
                .setNegativeButton("Cancel", null)
                .setPositiveButton("Naya banao", (d, w) -> { replaceOld = true; askPassword(true); })
                .show();
    }

    private void confirmReset() {
        new AlertDialog.Builder(this)
                .setTitle("Reset backup?")
                .setMessage("Messages aur media ki saari copies Drive se hat jayengi aur auto backup ruk jayega. "
                        + "Ye wapas nahi hoga. Phone ke chats safe rahenge.")
                .setNegativeButton("Cancel", null)
                .setPositiveButton("Reset", (d, w) -> authorize(this::deleteBackup))
                .show();
    }

    private final ActivityResultLauncher<Intent> picker = registerForActivityResult(
            new ActivityResultContracts.StartActivityForResult(), result -> {
                if (result.getResultCode() != RESULT_OK || result.getData() == null) return;
                String name = result.getData().getStringExtra(android.accounts.AccountManager.KEY_ACCOUNT_NAME);
                if (name != null) switchAccount(name);
            });

    private void chooseAccount() {
        picker.launch(android.accounts.AccountManager.newChooseAccountIntent(
                null, null, new String[]{"com.google"}, null, null, null, null));
    }

    /** What is known about the old account's files does not apply to the new one. */
    private void switchAccount(String name) {
        if (name.equals(BackupEngine.settings(this).getString("account", ""))) return;
        BackupEngine.settings(this).edit().putString("account", name).remove("free").remove(historyKey()).apply();
        io.execute(() -> safely(() -> {
            WorkManager.getInstance(this).cancelUniqueWork(NOW).getResult().get();
            BackupEngine.forgetDrive(this, name);
            runOnUiThread(() -> authorize(token -> done("Account badal gaya. Back Up Now dabao.")));
        }));
    }

    private String historyKey() { return "history_" + BackupEngine.uid(); }

    /** The saved list opens at once and is refreshed behind it. */
    private void openHistory() {
        String saved = BackupEngine.settings(this).getString(historyKey(), null);
        if (saved != null) {
            try {
                showHistory(new JSONArray(saved));
                refreshDrive();
                return;
            } catch (Exception ignored) {}   // unreadable copy: ask Drive
        }
        authorize(this::history);
    }

    private void history(String token) throws Exception {
        JSONArray files = new DriveStore(token).list(BackupEngine.fileName());
        if (files.length() == 0) { done("Is Google account me koi backup nahi mila"); return; }
        BackupEngine.settings(this).edit().putString(historyKey(), files.toString()).apply();
        done("");
        runOnUiThread(() -> safely(() -> showHistory(files)));
    }

    private void showHistory(JSONArray files) throws Exception {
        if (isFinishing()) return;
        java.text.SimpleDateFormat utc = new java.text.SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss", java.util.Locale.ROOT);
        utc.setTimeZone(java.util.TimeZone.getTimeZone("UTC"));
        String[] items = new String[files.length()];
        Runnable[] runs = new Runnable[files.length()];
        for (int i = 0; i < files.length(); i++) {
            org.json.JSONObject f = files.getJSONObject(i);
            items[i] = DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.SHORT)
                    .format(utc.parse(f.getString("createdTime"))) + "  \u2022  " + size(f.optLong("size"));
            runs[i] = () -> idle(() -> { chosen = f; askPassword(false); });
        }
        ui.sheet("Backup History", "Restore karne ke liye backup chuno.", items, runs);
    }

    private String size(long bytes) { return android.text.format.Formatter.formatShortFileSize(this, bytes); }

    /** Reads the Drive quota and keeps the free space for the row. */
    private String readQuota(String token) throws Exception {
        org.json.JSONObject q = new DriveStore(token).quota();
        long limit = q.optLong("limit"), used = q.optLong("usage");
        String free = limit == 0 ? "Unlimited" : size(Math.max(0, limit - used));
        BackupEngine.settings(this).edit().putString("free", free).apply();
        return free;
    }

    private void openStorage() {
        String free = BackupEngine.settings(this).getString("free", null);
        if (free == null) { authorize(this::showStorage); return; }
        storageSheet(free);
        refreshDrive();
    }

    private void showStorage(String token) throws Exception {
        String free = readQuota(token);
        done("");
        runOnUiThread(() -> storageSheet(free));
    }

    private void storageSheet(String free) {
        if (isFinishing()) return;
        ui.sheet("Manage Storage", "Chat backup: " + size(usedBytes) + "\nDrive me khali: " + free,
                new String[]{media.isChecked() ? "Media backup band karo" : "Media bhi backup karo", "Reset Backup"},
                new Runnable[]{() -> media.toggle(), () -> idle(this::confirmReset)});
    }

    private void setDays(int days) {
        if (days != 0) BackupEngine.settings(this).edit().putInt("lastDays", days).apply();
        saveSettings("days", days);
    }

    private void showSettings() {
        int days = BackupEngine.settings(this).getInt("days", 1);
        binding = true;
        auto.setChecked(days != 0);
        media.setChecked(BackupEngine.settings(this).getBoolean("media", false));
        binding = false;
        for (int i = 0; i < 4; i++) {
            boolean on = DAYS[i] == days;
            segments[i].setBackground(on ? ui.round(ui.accent, 22) : null);
            segments[i].setTextColor(on ? android.graphics.Color.WHITE : ui.ink);
        }
    }

    private void copyReport() {
        String report = StepTimer.read(this);
        if (report.isEmpty()) {
            android.widget.Toast.makeText(this, "Pehle backup ya restore chalao",
                    android.widget.Toast.LENGTH_SHORT).show();
            return;
        }
        String head = "CallX2 backup report | " + android.os.Build.MANUFACTURER + " " + android.os.Build.MODEL
                + " | Android " + android.os.Build.VERSION.RELEASE + "\n";
        ((android.content.ClipboardManager) getSystemService(CLIPBOARD_SERVICE))
                .setPrimaryClip(android.content.ClipData.newPlainText("Backup report", head + report));
        android.widget.Toast.makeText(this, "Log copy ho gaya", android.widget.Toast.LENGTH_SHORT).show();
    }

    private void saveSettings(String name, Object value) {
        android.content.SharedPreferences.Editor e = BackupEngine.settings(this).edit();
        if (value instanceof Boolean) e.putBoolean(name, (Boolean) value);
        else e.putInt(name, (Integer) value);
        e.apply();
        showSettings();
        io.execute(() -> safely(() -> {
            if (BackupEngine.prefs(this).contains("key")) BackupEngine.schedule(this, true);
        }));
    }

    private void offerRefresh(String msg) {
        new AlertDialog.Builder(this)
                .setMessage(msg + " Chat sahi dikhane ke liye app refresh karein.")
                .setPositiveButton("Refresh", (d, w) -> startActivity(new Intent(this,
                        com.callx.app.activities.MainActivity.class)
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TASK)))
                .show();
    }

    private final ActivityResultLauncher<Intent> unlock = registerForActivityResult(
            new ActivityResultContracts.StartActivityForResult(), result -> {
                if (result.getResultCode() == RESULT_OK) revealRecoveryKey();
            });

    /** Asks for the phone's fingerprint / PIN first, when one is set up. */
    private void showRecoveryKey() {
        android.app.KeyguardManager guard = (android.app.KeyguardManager) getSystemService(KEYGUARD_SERVICE);
        Intent confirm = guard.isDeviceSecure()
                ? guard.createConfirmDeviceCredentialIntent("Recovery key", "Dekhne ke liye phone unlock karo")
                : null;
        if (confirm == null) revealRecoveryKey();
        else unlock.launch(confirm);
    }

    private void revealRecoveryKey() {
        new Thread(() -> {   // encrypted storage is slow to open
            String saved = null;
            try { saved = BackupEngine.prefs(this).getString("recovery", null); } catch (Exception ignored) {}
            final String key = saved;
            runOnUiThread(() -> recoveryDialog(key));
        }).start();
    }

    private void recoveryDialog(String key) {
        if (isFinishing()) return;
        if (key == null) { done("Pehle ek backup lo, tab recovery key banegi"); return; }
        final String shown = RecoveryKey.grouped(key);
        new AlertDialog.Builder(this)
                .setTitle("Recovery key")
                .setMessage(shown + "\n\nIse likh kar surakshit rakho. Password bhoolne par Restore me yahi dalo. "
                        + "Jiske paas ye key aur aapka Google account ho, wo backup khol sakta hai.")
                .setNeutralButton("Copy", (d, w) -> ((android.content.ClipboardManager)
                        getSystemService(CLIPBOARD_SERVICE))
                        .setPrimaryClip(android.content.ClipData.newPlainText("recovery", shown)))
                .setPositiveButton("Ho gaya", null)
                .show();
    }

    /** Encrypted preferences are slow to open (Keystore), so they are not read on the UI thread here. */
    private void showLastBackup() {
        if (reads.isShutdown()) return;
        reads.execute(() -> {
            try {
                android.content.SharedPreferences p = BackupEngine.prefs(this);
                long last = p.getLong("last", 0), used = p.getLong("used", 0);
                int chats = p.getInt("chats", 0), count = p.getInt("count", 0);
                String email = p.getString("email", ""), error = p.getString("error", null);
                hasKeyCached = hasKey();
                // a plain copy of what the card shows (no key, no email), for the next first frame
                String card = new org.json.JSONObject().put("last", last).put("used", used).put("chats", chats)
                        .put("count", count).put("error", error).put("key", hasKeyCached).toString();
                BackupEngine.settings(this).edit().putString("card_" + BackupEngine.uid(), card).apply();
                runOnUiThread(() -> renderCard(last, used, chats, count, error, email));
            } catch (Exception ignored) {}
        });
    }

    /** Fills the card at once from the saved copy; showLastBackup then confirms it. */
    private void showSavedCard() {
        String saved = BackupEngine.settings(this).getString("card_" + BackupEngine.uid(), null);
        if (saved == null) return;
        try {
            org.json.JSONObject o = new org.json.JSONObject(saved);
            hasKeyCached = o.optBoolean("key");
            renderCard(o.optLong("last"), o.optLong("used"), o.optInt("chats"), o.optInt("count"),
                    o.has("error") ? o.getString("error") : null, "");
        } catch (org.json.JSONException ignored) {}
    }

    private void renderCard(long last, long used, int chats, int count, String error, String email) {
        usedBytes = used;
        String picked = BackupEngine.settings(this).getString("account", "");
        String free = BackupEngine.settings(this).getString("free", null);
        boolean ok = last != 0 && error == null;
        badgeIcon.setImageResource(ok ? R.drawable.ic_media_edit_check : R.drawable.ic_info);
        badgeIcon.setImageTintList(android.content.res.ColorStateList.valueOf(android.graphics.Color.WHITE));
        badgeIcon.setBackground(ui.round(ok ? 0xFF22B14C : 0xFFF59E0B, 20));
        lastBackup.setText(last == 0 ? "No backup yet"
                : android.text.format.DateUtils.isToday(last)
                ? "Today, " + android.text.format.DateFormat.getTimeFormat(this).format(new Date(last))
                : DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.SHORT).format(new Date(last)));
        details.setText(error != null ? error : last == 0 ? "Tap Back Up Now"
                : "Size: " + size(used) + " \u2022 " + (chats > 0 ? "Chats: " + chats : "Messages: " + count));
        account.setText(!email.isEmpty() ? email : !picked.isEmpty() ? picked : "Tap to choose");
        storage.setText(size(used) + " used" + (free == null ? "" : " \u2022 " + free + " available"));
    }

    private void askPassword(boolean forBackup) {
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        EditText first = field(forBackup ? "Password (kam se kam 8 akshar)" : "Password ya recovery key"), again = field("Password dobara");
        box.addView(first);
        if (forBackup) box.addView(again);
        AlertDialog.Builder dialog = new AlertDialog.Builder(this);
        if (!forBackup) dialog.setNeutralButton("Fingerprint se", (d, w) -> Passkey.get(this, new Passkey.Done() {
            @Override public void ok(String secret) { authorize(token -> restore(token, secret)); }
            @Override public void fail(String why) { done(why); }
        }));
        dialog.setTitle(forBackup ? "Backup password" : "Backup ka password dalo")
                .setView(box).setNegativeButton("Cancel", null)
                .setPositiveButton("OK", (d, w) -> {
                    String p = first.getText().toString();
                    if (forBackup && (p.length() < 8 || !p.equals(again.getText().toString()))) {
                        done("Password 8 akshar ka ho aur dono jagah same ho");
                        return;
                    }
                    authorize(forBackup ? token -> backup(token, p) : token -> restore(token, p));
                }).show();
    }

    private EditText field(String hint) {
        EditText e = new EditText(this);
        e.setHint(hint);
        e.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD);
        return e;
    }

    private boolean hasKey() {
        try {
            return BackupEngine.prefs(this).contains("key")
                    && BackupEngine.uid().equals(BackupEngine.prefs(this).getString("uid", ""));
        } catch (Exception e) { return false; }
    }

    private void deleteBackup(String token) throws Exception {
        WorkManager work = WorkManager.getInstance(this);
        work.cancelUniqueWork("cloud_backup").getResult().get();
        work.cancelUniqueWork(NOW).getResult().get();
        work.cancelUniqueWork(BackupWorker.MEDIA_WORK).getResult().get();
        // waits for a run that is still uploading, then removes everything
        BackupEngine.settings(this).edit().remove(historyKey()).apply();
        BackupEngine.delete(this, token, (what, done, total) -> busy(what + " " + done + " / " + total));
        done("Drive se backup delete ho gaya.");
    }

    private void backup(String token, String password) throws Exception {
        DriveStore drive = new DriveStore(token);
        JSONArray files = drive.list(BackupEngine.fileName());
        // A fresh install must not push an existing backup out without restoring it first.
        if (!replaceOld && files.length() > 0 && !BackupEngine.uid().equals(BackupEngine.prefs(this).getString("uid", ""))) {
            done("Drive par pehle se backup hai, pehle Restore karo. Password yaad nahi to "
                    + "\"Password bhool gaye?\" dabao.");
            return;
        }
        byte[] salt = BackupCrypto.newSalt();
        BackupEngine.remember(this, BackupCrypto.deriveKey(password, salt), salt);
        replaceOld = false;
        enqueue(BackupWorker.BACKUP);
    }

    private void enqueue(String mode) {
        WorkManager.getInstance(this).enqueueUniqueWork(NOW, ExistingWorkPolicy.REPLACE,
                new OneTimeWorkRequest.Builder(BackupWorker.class)
                        .setInputData(new Data.Builder().putString(BackupWorker.MODE, mode).build())
                        .setConstraints(new Constraints.Builder()
                                .setRequiredNetworkType(NetworkType.CONNECTED).build())
                        .build());
    }

    private void showWork(WorkInfo info) {
        if (!info.getState().isFinished()) {
            Data p = info.getProgress();
            String what = p.getString("what");
            int done = p.getInt("done", 0), total = p.getInt("total", 0);
            progress.setIndeterminate(total <= 0);
            if (total > 0) progress.setProgress(Math.min(100, (int) (done * 100L / total)));
            busy(info.getState() != WorkInfo.State.RUNNING ? "Network ka intezaar hai…"
                    : what == null ? "Shuru ho raha hai…"
                    : what + (total > 0 ? " " + Math.min(100, done * 100 / total) + "%" : "…")
                    + "\nScreen band kar sakte ho.");
            return;
        }
        WorkManager.getInstance(this).pruneWork();   // so a finished run is reported only once
        Data out = info.getOutputData();
        String msg = out.getString("msg");
        if (msg == null) { done(""); return; }
        done(msg);
        if (info.getState() != WorkInfo.State.SUCCEEDED) return;
        refreshDrive();
        if (!out.getBoolean("restored", false)) {
            if (!BackupEngine.settings(this).getBoolean("keyShown", false)) {
                BackupEngine.settings(this).edit().putBoolean("keyShown", true).apply();
                showRecoveryKey();
            }
        } else if (!out.getBoolean("newKey", false)) {
            offerRefresh(msg);
        } else {
            new AlertDialog.Builder(this)
                    .setTitle("Recovery key badal gayi")
                    .setMessage("Agle backup se purani likhi hui key kaam nahi karegi. Nayi key abhi likh lo.")
                    .setCancelable(false)
                    .setPositiveButton("Nayi key dekho", (d, w) -> {
                        offerRefresh(msg);
                        showRecoveryKey();   // opens above the refresh dialog
                    })
                    .show();
        }
    }

    /** Silent: only when Google permission is already granted. */
    private void refreshDrive() {
        Identity.getAuthorizationClient(this).authorize(BackupEngine.authRequest(this))
                .addOnSuccessListener(this, r -> {
                    if (r.hasResolution() || r.getAccessToken() == null || io.isShutdown()) return;
                    io.execute(() -> {
                        try {
                            BackupEngine.settings(this).edit().putString(historyKey(),
                                    new DriveStore(r.getAccessToken()).list(BackupEngine.fileName()).toString()).apply();
                            readQuota(r.getAccessToken());
                            showLastBackup();
                        }
                        catch (Exception ignored) {}   // only for display
                    });
                });
    }

    private void restore(String token, String password) throws Exception {
        DriveStore drive = new DriveStore(token);
        if (chosen != null) { restoreFile(drive, chosen, password); return; }
        JSONArray files = drive.list(BackupEngine.fileName());
        if (files.length() == 0) { done("Is Google account me koi backup nahi mila"); return; }
        org.json.JSONObject newest = files.getJSONObject(0);
        org.json.JSONObject big = files.getJSONObject(BackupEngine.largest(files));
        if (big.optLong("size") <= newest.optLong("size") * 6 / 5) {
            restoreFile(drive, newest, password);
            return;
        }
        final org.json.JSONObject newestFile = newest, bigFile = big;
        runOnUiThread(() -> new AlertDialog.Builder(this)
                .setTitle("Kaunsa backup?")
                .setMessage("Ek purana backup naye wale se bada hai, usme zyada messages ho sakte hain.")
                .setCancelable(false)
                .setPositiveButton("Bada wala", (d, w) -> io.execute(() -> safely(() -> restoreFile(drive, bigFile, password))))
                .setNegativeButton("Naya wala", (d, w) -> io.execute(() -> safely(() -> restoreFile(drive, newestFile, password))))
                .show());
    }

    private interface Step { void run() throws Exception; }

    private void safely(Step step) {
        try { step.run(); }
        catch (Exception e) { done("Nahi ho paya: " + e.getMessage()); }
    }

    private void restoreFile(DriveStore drive, org.json.JSONObject meta, String password) throws Exception {
        String id = meta.getString("id");
        java.io.File temp = BackupWorker.restoreFile(this);
        boolean handedOver = false;
        try {
            busy("Backup download ho raha hai…");
            StepTimer timer = new StepTimer(this, "restore download");
            java.util.Map<String, String> found = drive.listPrefix(BackupEngine.changePrefix(id));
            java.util.List<String> names = new java.util.ArrayList<>(found.keySet());
            java.util.Collections.sort(names);   // names end in 0001, 0002, ...
            int changes = 0;
            // full backup and change files come down together
            java.util.Map<String, java.io.File> targets = new java.util.LinkedHashMap<>();
            targets.put(id, temp);
            for (String name : names) targets.put(found.get(name), BackupWorker.changeFile(this, ++changes));
            int failed = BackupEngine.parallel(targets.keySet(), "Backup download", (what, n, total) -> {},
                    fileId -> drive.download(fileId, targets.get(fileId)));
            if (failed > 0) {
                for (java.io.File f : targets.values()) f.delete();
                throw new java.io.IOException(failed + " files download nahi hui, dobara try karo");
            }
            timer.step("download", targets.size() + " files, " + temp.length() / 1024 + " KB full backup");
            byte[] salt = BackupCrypto.saltOf(temp);
            byte[] key = null;
            org.json.JSONObject props = meta.optJSONObject("appProperties");
            if (props != null && RecoveryKey.looksLike(password)) {
                // "rk" = typed recovery key, "pk" = fingerprint passkey. Neither: try it as a password.
                for (String[] way : new String[][]{{"rk", "recovery"}, {"pk", "pksecret"}}) {
                    if (key != null || !props.has(way[0])) continue;
                    try {
                        key = RecoveryKey.unwrap(props.getString(way[0]), password);
                        BackupEngine.prefs(this).edit().putString(way[1], RecoveryKey.clean(password)).apply();
                    } catch (java.security.GeneralSecurityException ignored) {}
                }
            }
            if (key == null) key = BackupCrypto.deriveKey(password, salt);
            // reading the first line proves the password before anything goes to the background
            try (java.io.BufferedReader in = new java.io.BufferedReader(new java.io.InputStreamReader(
                    BackupCrypto.decryptFrom(temp, key), "UTF-8"))) {
                in.readLine();
            } catch (java.io.IOException e) {
                if (!(e.getCause() instanceof javax.crypto.AEADBadTagException)) throw e;
                done("Password ya recovery key galat hai, ya file kharab hai");
                return;
            }
            BackupEngine.prefs(this).edit()
                    .putString("rkey", android.util.Base64.encodeToString(key, android.util.Base64.NO_WRAP))
                    .putString("ruid", BackupEngine.uid()).putInt("rchanges", changes).apply();
            handedOver = true;
            enqueue(BackupWorker.RESTORE);
        } finally {
            if (!handedOver) temp.delete();
        }
    }

    private void authorize(Task task) {
        pending = task;
        progress.setIndeterminate(true);
        busy("Google se jud rahe hain…");
        Identity.getAuthorizationClient(this).authorize(BackupEngine.authRequest(this))
                .addOnSuccessListener(this, (AuthorizationResult r) -> {
                    if (r.hasResolution()) {
                        consent.launch(new IntentSenderRequest.Builder(
                                r.getPendingIntent().getIntentSender()).build());
                    } else start(r.getAccessToken());
                })
                .addOnFailureListener(this, e -> done("Google connect nahi hua: " + e.getMessage()));
    }

    private void start(String token) {
        final Task task = pending;
        if (task == null || token == null) { done("Dobara try karo"); return; }
        busy("Ho raha hai…");
        io.execute(() -> {
            try { task.run(token); }
            catch (Exception e) { done("Nahi ho paya: " + e.getMessage()); }
        });
    }

    private void busy(String msg) { show(msg, false); }
    private void done(String msg) { show(msg, true); }

    private void show(String msg, boolean enabled) {
        runOnUiThread(() -> {
            working = !enabled;
            status.setText(msg);
            status.setVisibility(msg.isEmpty() ? android.view.View.GONE : android.view.View.VISIBLE);
            progress.setVisibility(enabled ? android.view.View.GONE : android.view.View.VISIBLE);
            backupButton.setAlpha(enabled ? 1f : 0.5f);
            if (enabled) showLastBackup();   // not on every progress tick
        });
    }
}
