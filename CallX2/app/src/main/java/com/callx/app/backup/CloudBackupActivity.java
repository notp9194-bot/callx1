package com.callx.app.backup;

import android.content.Intent;
import android.os.Bundle;
import android.text.InputType;
import android.widget.*;
import androidx.activity.result.ActivityResultLauncher;
import androidx.activity.result.IntentSenderRequest;
import androidx.activity.result.contract.ActivityResultContracts;
import androidx.appcompat.app.AlertDialog;
import androidx.appcompat.app.AppCompatActivity;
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
    private TextView status;
    private Button backupButton, restoreButton;
    private Task pending;
    private boolean replaceOld;
    private ProgressBar progress;
    private TextView lastBackup;
    private Button forgotButton;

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
        setTitle("Chat backup");
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        int pad = Math.round(24 * getResources().getDisplayMetrics().density);
        root.setPadding(pad, pad * 2, pad, pad);
        root.setFitsSystemWindows(true);
        TextView info = new TextView(this);
        info.setText("Messages, photo, voice aur video ki keys aapke password se encrypt hokar aapke Google Drive me save hote hain. "
                + "Media files server se dobara download hoti hain.\n\nPassword bhool gaye to backup nahi khulega.");
        status = new TextView(this);
        status.setPadding(0, pad, 0, pad);
        backupButton = new Button(this);
        backupButton.setText("Backup now");
        backupButton.setOnClickListener(v -> askPassword(true));
        restoreButton = new Button(this);
        restoreButton.setText("Restore");
        restoreButton.setOnClickListener(v -> askPassword(false));
        forgotButton = new Button(this);
        forgotButton.setText("Password bhool gaye?");
        forgotButton.setOnClickListener(v -> new AlertDialog.Builder(this)
                .setTitle("Naya backup banayein?")
                .setMessage("Recovery key likhi ho to Cancel karke Restore me wahi dalo. Nahi to is phone ke messages "
                        + "ka naya backup naye password se banega.")
                .setNegativeButton("Cancel", null)
                .setPositiveButton("Naya banao", (d, w) -> { replaceOld = true; askPassword(true); })
                .show());
        progress = new ProgressBar(this);
        progress.setVisibility(android.view.View.GONE);
        lastBackup = new TextView(this);
        root.addView(info); root.addView(header("Backup")); root.addView(lastBackup); root.addView(progress); root.addView(status);
        root.addView(backupButton); root.addView(restoreButton);
        addSettings(root);
        ScrollView scroll = new ScrollView(this);
        scroll.addView(root);
        setContentView(scroll);
        showLastBackup();
    }

    private TextView header(String title) {
        TextView t = new TextView(this);
        t.setText(title);
        t.setTextSize(18);
        t.setTypeface(null, android.graphics.Typeface.BOLD);
        t.setPadding(0, Math.round(24 * getResources().getDisplayMetrics().density), 0, 0);
        return t;
    }

    private void addSettings(LinearLayout root) {
        TextView label = new TextView(this);
        label.setText("Pehle backup ya restore ke baad chalta hai");
        RadioGroup how = new RadioGroup(this);
        final int[] days = {1, 7, 0};
        final String[] names = {"Roz", "Har hafte", "Band"};
        int current = BackupEngine.settings(this).getInt("days", 1);
        for (int i = 0; i < days.length; i++) {
            RadioButton r = new RadioButton(this);
            r.setId(android.view.View.generateViewId());
            r.setText(names[i]);
            r.setTag(days[i]);
            how.addView(r);
            if (days[i] == current) how.check(r.getId());
        }
        how.setOnCheckedChangeListener((g, id) -> saveSettings("days", (Integer) g.findViewById(id).getTag()));
        CheckBox wifi = new CheckBox(this);
        wifi.setText("Sirf Wi-Fi par");
        wifi.setChecked(BackupEngine.settings(this).getBoolean("wifi", true));
        wifi.setOnCheckedChangeListener((v, on) -> saveSettings("wifi", on));
        Button showKey = new Button(this);
        showKey.setText("Recovery key dekho");
        showKey.setOnClickListener(v -> showRecoveryKey());
        root.addView(header("Auto backup")); root.addView(label); root.addView(how); root.addView(wifi);
        Button finger = new Button(this);
        finger.setText("Fingerprint se restore on karo");
        finger.setOnClickListener(v -> Passkey.create(this, new Passkey.Done() {
            @Override public void ok(String secret) {
                try {
                    BackupEngine.prefs(CloudBackupActivity.this).edit().putString("pksecret", secret).apply();
                    done("Fingerprint on ho gaya. Ab ek baar Backup now dabao.");
                } catch (Exception e) { done("Nahi ho paya: " + e.getMessage()); }
            }
            @Override public void fail(String why) { done(why); }
        }));
        root.addView(header("Recovery")); root.addView(finger); root.addView(showKey); root.addView(forgotButton);
    }

    private void saveSettings(String name, Object value) {
        android.content.SharedPreferences.Editor e = BackupEngine.settings(this).edit();
        if (value instanceof Boolean) e.putBoolean(name, (Boolean) value);
        else e.putInt(name, (Integer) value);
        e.apply();
        try {
            if (BackupEngine.prefs(this).contains("key")) BackupEngine.schedule(this, true);
        } catch (Exception ex) { done("Setting lag nahi payi: " + ex.getMessage()); }
    }

    private void offerRefresh(int n) {
        new AlertDialog.Builder(this)
                .setMessage(n + " messages wapas aa gaye. Chat sahi dikhane ke liye app refresh karein.")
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
        String key = null;
        try { key = BackupEngine.prefs(this).getString("recovery", null); } catch (Exception ignored) {}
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

    private void showLastBackup() {
        try {
            long last = BackupEngine.prefs(this).getLong("last", 0);
            lastBackup.setText(last == 0 ? "Is phone se abhi tak backup nahi hua"
                    : "Last backup: " + DateFormat.getDateTimeInstance().format(new Date(last))
                    + "\nAccount: " + BackupEngine.prefs(this).getString("email", "")
                    + "\n" + BackupEngine.prefs(this).getInt("count", 0) + " messages, "
                    + android.text.format.Formatter.formatShortFileSize(this,
                            BackupEngine.prefs(this).getLong("size", 0)));
        } catch (Exception ignored) {}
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

    private void backup(String token, String password) throws Exception {
        DriveStore drive = new DriveStore(token);
        JSONArray files = drive.list(BackupEngine.fileName());
        byte[] salt = BackupCrypto.newSalt();
        // A fresh install must not push an existing backup out without restoring it first.
        if (!replaceOld && files.length() > 0 && !BackupEngine.uid().equals(BackupEngine.prefs(this).getString("uid", ""))) {
            done("Drive par pehle se backup hai, pehle Restore karo. Password yaad nahi to "
                    + "\"Password bhool gaye?\" dabao.");
            return;
        }
        byte[] key = BackupCrypto.deriveKey(password, salt);
        int n = BackupEngine.backup(this, token, key, salt, false);
        BackupEngine.remember(this, key, salt);
        done(n + " messages ka backup ho gaya.");
        runOnUiThread(this::showRecoveryKey);
    }

    private void restore(String token, String password) throws Exception {
        DriveStore drive = new DriveStore(token);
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
        java.io.File temp = java.io.File.createTempFile("restore", ".cxb", getCacheDir());
        try {
            drive.download(id, temp);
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
            int n;
            try (java.io.BufferedReader in = new java.io.BufferedReader(new java.io.InputStreamReader(
                    BackupCrypto.decryptFrom(temp, key), "UTF-8"))) {
                n = BackupEngine.restore(this, in);
            } catch (java.io.IOException e) {
                if (!(e.getCause() instanceof javax.crypto.AEADBadTagException)) throw e;
                done("Password ya recovery key galat hai, ya file kharab hai");
                return;
            }
            BackupEngine.remember(this, key, salt);
            final boolean newKey = BackupEngine.prefs(this).getString("recovery", null) == null;
            if (newKey) BackupEngine.prefs(this).edit().putString("recovery", RecoveryKey.create()).apply();
            done(n + " messages wapas aa gaye");
            runOnUiThread(() -> {
                if (!newKey) { offerRefresh(n); return; }
                new AlertDialog.Builder(this)
                        .setTitle("Recovery key badal gayi")
                        .setMessage("Agle backup se purani likhi hui key kaam nahi karegi. Nayi key abhi likh lo.")
                        .setCancelable(false)
                        .setPositiveButton("Nayi key dekho", (d, w) -> {
                            offerRefresh(n);
                            showRecoveryKey();   // opens above the refresh dialog
                        })
                        .show();
            });
        } finally {
            temp.delete();
        }
    }

    private void authorize(Task task) {
        pending = task;
        busy("Google se jud rahe hain…");
        Identity.getAuthorizationClient(this).authorize(BackupEngine.authRequest())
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
        busy("Ho raha hai, screen band mat karo…");
        io.execute(() -> {
            try { task.run(token); }
            catch (Exception e) { done("Nahi ho paya: " + e.getMessage()); }
        });
    }

    private void busy(String msg) { show(msg, false); }
    private void done(String msg) { show(msg, true); }

    private void show(String msg, boolean enabled) {
        runOnUiThread(() -> {
            status.setText(msg);
            progress.setVisibility(enabled ? android.view.View.GONE : android.view.View.VISIBLE);
            forgotButton.setEnabled(enabled);
            showLastBackup();
            backupButton.setEnabled(enabled);
            restoreButton.setEnabled(enabled);
        });
    }
}
