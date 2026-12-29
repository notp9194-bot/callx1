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
        info.setText("Text messages aapke password se encrypt hokar aapke Google Drive me save hote hain. "
                + "Photo aur voice abhi shamil nahi hain.\n\nPassword bhool gaye to backup nahi khulega.");
        status = new TextView(this);
        status.setPadding(0, pad, 0, pad);
        backupButton = new Button(this);
        backupButton.setText("Backup now");
        backupButton.setOnClickListener(v -> askPassword(true));
        restoreButton = new Button(this);
        restoreButton.setText("Restore");
        restoreButton.setOnClickListener(v -> askPassword(false));
        root.addView(info); root.addView(status); root.addView(backupButton); root.addView(restoreButton);
        setContentView(root);
        try {
            long last = BackupEngine.prefs(this).getLong("last", 0);
            status.setText(last == 0 ? "Is phone se abhi tak backup nahi hua"
                    : "Last backup: " + DateFormat.getDateTimeInstance().format(new Date(last)));
        } catch (Exception ignored) {}
    }

    private void askPassword(boolean forBackup) {
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        EditText first = field("Password (kam se kam 8 akshar)"), again = field("Password dobara");
        box.addView(first);
        if (forBackup) box.addView(again);
        new AlertDialog.Builder(this)
                .setTitle(forBackup ? "Backup password" : "Backup ka password dalo")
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
            replaceOld = true;
            done("Drive par pehle se backup hai, pehle Restore karo. Password yaad nahi aur naya banana hai "
                    + "to Backup now dobara dabao (purana backup kuch din me hat jayega).");
            return;
        }
        byte[] key = BackupCrypto.deriveKey(password, salt);
        int n = BackupEngine.backup(this, token, key, salt, false);
        BackupEngine.remember(this, key, salt);
        done(n + " messages ka backup ho gaya. Ab roz Wi-Fi par apne aap hoga.");
    }

    private void restore(String token, String password) throws Exception {
        DriveStore drive = new DriveStore(token);
        JSONArray files = drive.list(BackupEngine.fileName());
        if (files.length() == 0) { done("Is Google account me koi backup nahi mila"); return; }
        java.io.File temp = java.io.File.createTempFile("restore", ".cxb", getCacheDir());
        try {
            drive.download(files.getJSONObject(0).getString("id"), temp);
            byte[] salt = BackupCrypto.saltOf(temp);
            byte[] key = BackupCrypto.deriveKey(password, salt);
            int n;
            try (java.io.BufferedReader in = new java.io.BufferedReader(new java.io.InputStreamReader(
                    BackupCrypto.decryptFrom(temp, key), "UTF-8"))) {
                n = BackupEngine.restore(this, in);
            } catch (java.io.IOException e) {
                if (!(e.getCause() instanceof javax.crypto.AEADBadTagException)) throw e;
                done("Password galat hai ya file kharab hai");
                return;
            }
            BackupEngine.remember(this, key, salt);
            done(n + " messages wapas aa gaye");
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
            backupButton.setEnabled(enabled);
            restoreButton.setEnabled(enabled);
        });
    }
}
