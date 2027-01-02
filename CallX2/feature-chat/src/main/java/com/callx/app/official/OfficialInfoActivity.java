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
import com.google.firebase.messaging.FirebaseMessaging;

/** "Contact info" screen of the official account. */
public class OfficialInfoActivity extends AppCompatActivity {
    private static final String WEBSITE = "https://callx-server.onrender.com";
    private LinearLayout root;
    private OfficialStore store;
    private OfficialStore.Listener listener;

    @Override protected void onCreate(Bundle state) {
        super.onCreate(state);
        setTitle(OfficialStore.NAME + " ✔");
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
        head.addView(OfficialUi.text(this, OfficialStore.NAME + " ✔", 22, false));
        head.addView(OfficialUi.text(this, "Official CallX Account", 14, true));
        root.addView(head, -1, -2);

        row("🔍  Search", () -> startActivity(new Intent(this, OfficialChatActivity.class)
                .putExtra(OfficialChatActivity.EXTRA_SEARCH, true)
                .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP)));
        note("This is the official CallX chat. Updates and important news from the CallX team appear here.");
        row("🌐  " + WEBSITE, () -> {
            try { startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse(WEBSITE))); }
            catch (android.content.ActivityNotFoundException ignored) { }
        });

        TextView media = row("🖼  Media, links and docs", () ->
                startActivity(new Intent(this, OfficialChatActivity.class).addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP)));
        store = OfficialStore.get();
        listener = list -> {
            int n = 0;
            for (OfficialStore.Msg m : list) if (!m.mediaUrl.isEmpty() || !m.buttonLink.isEmpty()) n++;
            media.setText("🖼  Media, links and docs  (" + n + (store.hasMore() ? "+" : "") + ")");
        };
        store.subscribe(listener);

        SwitchCompat mute = toggle("🔔  Mute notifications", OfficialStore.prefs(this).getBoolean("muted", false));
        mute.setOnCheckedChangeListener((b, on) ->
                OfficialStore.prefs(this).edit().putBoolean("muted", on).apply());

        note("ⓘ  Security: only CallX can post in this chat.");

        ChatLockManager locks = ChatLockManager.getInstance(this);
        SwitchCompat lock = toggle("🔒  Chat lock", locks.isLocked(OfficialStore.CHAT_ID));
        // Click (not checked-change) so that reverting the switch cannot loop.
        lock.setOnClickListener(v -> {
            boolean want = lock.isChecked();
            lock.setChecked(!want);
            ChatLockGate.authenticate(this, () -> {
                locks.setLocked(OfficialStore.CHAT_ID, want);
                lock.setChecked(want);
            }, () -> { });
        });

        TextView block = row("", null);
        block.setTextColor(0xFFD93848);
        renderBlock(block);
        block.setOnClickListener(v -> {
            boolean now = !OfficialStore.prefs(this).getBoolean("blocked", false);
            OfficialStore.prefs(this).edit().putBoolean("blocked", now).apply();
            if (now) FirebaseMessaging.getInstance().unsubscribeFromTopic(OfficialStore.TOPIC);
            else FirebaseMessaging.getInstance().subscribeToTopic(OfficialStore.TOPIC);
            renderBlock(block);
        });
    }

    private void renderBlock(TextView v) {
        boolean blocked = OfficialStore.prefs(this).getBoolean("blocked", false);
        v.setText(blocked ? "🚫  Unblock CallX" : "🚫  Block CallX");
    }

    private TextView row(String label, Runnable click) {
        TextView v = OfficialUi.text(this, label, 16, false);
        v.setPadding(0, OfficialUi.dp(this, 18), 0, OfficialUi.dp(this, 18));
        if (click != null) v.setOnClickListener(x -> click.run());
        root.addView(v, -1, -2);
        return v;
    }

    private void note(String label) {
        row(label, null).setTextSize(14);
    }

    private SwitchCompat toggle(String label, boolean on) {
        SwitchCompat s = new SwitchCompat(this);
        s.setText(label);
        s.setTextSize(16);
        s.setTextColor(OfficialUi.color(this, android.R.attr.textColorPrimary));
        s.setChecked(on);
        s.setPadding(0, OfficialUi.dp(this, 14), 0, OfficialUi.dp(this, 14));
        root.addView(s, -1, -2);
        return s;
    }

    @Override protected void onDestroy() {
        store.unsubscribe(listener);
        super.onDestroy();
    }
}
