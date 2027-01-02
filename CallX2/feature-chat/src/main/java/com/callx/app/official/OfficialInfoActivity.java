package com.callx.app.official;

import android.content.Intent;
import android.net.Uri;
import android.os.Bundle;
import android.view.Gravity;
import android.widget.*;
import androidx.appcompat.app.AppCompatActivity;
import androidx.appcompat.widget.SwitchCompat;
import com.callx.app.lock.ChatLockGate;
import com.callx.app.lock.ChatLockManager;
import com.callx.app.utils.FirebaseUtils;
import com.google.firebase.auth.FirebaseAuth;
import com.google.firebase.database.DatabaseReference;

/** "Contact info" screen of the official account. */
public class OfficialInfoActivity extends AppCompatActivity {
    private static final String WEBSITE = "https://callx-server.onrender.com";
    private LinearLayout root;

    @Override protected void onCreate(Bundle state) {
        super.onCreate(state);
        String uid = FirebaseAuth.getInstance().getUid();
        if (uid == null) { finish(); return; }
        setTitle(OfficialAccount.NAME);
        int p = OfficialUi.dp(this, 16);
        ScrollView scroll = new ScrollView(this);
        scroll.setFitsSystemWindows(true);
        scroll.setBackgroundColor(OfficialUi.color(this, android.R.attr.colorBackground));
        root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(p, p, p, p);
        scroll.addView(root);
        setContentView(scroll);

        LinearLayout head = new LinearLayout(this);
        head.setOrientation(LinearLayout.VERTICAL);
        head.setGravity(Gravity.CENTER);
        head.addView(OfficialUi.avatar(this, 88), OfficialUi.dp(this, 88), OfficialUi.dp(this, 88));
        head.addView(OfficialUi.text(this, OfficialAccount.NAME + " ✔", 22, false));
        head.addView(OfficialUi.text(this, "Official CallX Account", 14, true));
        root.addView(head, -1, -2);

        row("This is the official CallX chat. Updates and important news from the CallX team appear here.");
        row("🌐  " + WEBSITE).setOnClickListener(v -> {
            try { startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse(WEBSITE))); }
            catch (android.content.ActivityNotFoundException ignored) { }
        });

        nodeSwitch("🔔  Mute notifications",
                FirebaseUtils.db().getReference("muted").child(uid).child(OfficialAccount.UID));

        String chatId = OfficialAccount.chatId(uid);
        ChatLockManager locks = ChatLockManager.getInstance(this);
        SwitchCompat lock = toggle("🔒  Chat lock");
        lock.setChecked(locks.isLocked(chatId));
        // Click (not checked-change) so that reverting the switch cannot loop.
        lock.setOnClickListener(v -> {
            boolean want = lock.isChecked();
            lock.setChecked(!want);
            ChatLockGate.authenticate(this, () -> {
                locks.setLocked(chatId, want);
                lock.setChecked(want);
            }, () -> { });
        });

        nodeSwitch("🚫  Block CallX",
                FirebaseUtils.getBlocksRef(uid).child(OfficialAccount.UID));
    }

    /** Switch stored in the same database node the chat menu uses. */
    private void nodeSwitch(String label, DatabaseReference ref) {
        SwitchCompat s = toggle(label);
        ref.get().addOnSuccessListener(snap -> {
            Object v = snap.getValue();
            s.setChecked(v != null && !Boolean.FALSE.equals(v));
        });
        s.setOnClickListener(v -> ref.setValue(s.isChecked() ? Boolean.TRUE : null));
    }

    private TextView row(String label) {
        TextView v = OfficialUi.text(this, label, 16, false);
        v.setPadding(0, OfficialUi.dp(this, 18), 0, OfficialUi.dp(this, 18));
        root.addView(v, -1, -2);
        return v;
    }

    private SwitchCompat toggle(String label) {
        SwitchCompat s = new SwitchCompat(this);
        s.setText(label);
        s.setTextSize(16);
        s.setTextColor(OfficialUi.color(this, android.R.attr.textColorPrimary));
        s.setPadding(0, OfficialUi.dp(this, 14), 0, OfficialUi.dp(this, 14));
        root.addView(s, -1, -2);
        return s;
    }
}
