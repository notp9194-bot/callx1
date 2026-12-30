package com.callx.app.activities;

import android.app.Activity;
import android.app.ActivityManager;
import android.content.ClipData;
import android.content.Context;
import android.content.Intent;
import android.net.Uri;
import android.os.Bundle;
import android.widget.Toast;

import com.callx.app.conversation.ChatActivity;
import com.callx.app.db.AppDatabase;
import com.callx.app.group.GroupChatActivity;
import com.callx.app.utils.ShareDispatch;
import com.google.firebase.auth.FirebaseAuth;

import java.util.ArrayList;
import java.util.UUID;

/**
 * Entry point for the system share sheet (SEND / SEND_MULTIPLE, any type). Does no file work:
 * it passes the streams (with read grant) straight to the chat picker, which copies them while
 * the user is choosing.
 */
public class ShareReceiverActivity extends Activity {

    @Override
    protected void onCreate(Bundle state) {
        super.onCreate(state);
        if (forward()) finish();
    }

    /** false = still looking up the chat; it finishes itself. */
    private boolean forward() {
        if (FirebaseAuth.getInstance().getCurrentUser() == null) {
            toast("Pehle CallX me login karo");
            startActivity(new Intent(this, MainActivity.class).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
            return true;
        }
        final Intent in = getIntent();
        final ArrayList<Uri> sources = new ArrayList<>();
        for (Uri u : streams(in)) if (ShareStaging.allowed(this, u)) sources.add(u);
        final CharSequence cs = in.getCharSequenceExtra(Intent.EXTRA_TEXT);
        String text = cs != null ? cs.toString().trim() : "";
        if (text.length() > ShareDispatch.MAX_TEXT) text = text.substring(0, ShareDispatch.MAX_TEXT);
        if (sources.isEmpty() && text.isEmpty()) { toast("Share karne ke liye kuch nahi mila"); return true; }

        final String preselect = preselect(in.getStringExtra("android.intent.extra.shortcut.ID"));
        // Text / link to a chat tapped in the share sheet: open that chat, no picker in between.
        if (sources.isEmpty() && preselect != null) {
            openDraft(preselect, text);
            return false;
        }
        openPicker(sources, text, preselect);
        return true;
    }

    private void openPicker(ArrayList<Uri> sources, String text, String preselect) {
        final Intent in = getIntent();
        Intent i = new Intent(this, ContactsActivity.class)
                .setAction("com.callx.app.SHARE." + UUID.randomUUID())
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        if (!sources.isEmpty()) {
            i.putParcelableArrayListExtra(ShareDispatch.EXTRA_SOURCES, sources);
            i.putExtra(ShareDispatch.EXTRA_TYPE, in.getType());
            ClipData clip = ClipData.newRawUri(null, sources.get(0));
            for (int k = 1; k < sources.size(); k++) clip.addItem(new ClipData.Item(sources.get(k)));
            i.setClipData(clip);
            i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
        }
        if (!text.isEmpty()) i.putExtra(ShareDispatch.EXTRA_TEXT, text);
        if (preselect != null) i.putExtra(ShareDispatch.EXTRA_PRESELECT, preselect);
        try {
            startActivity(i);
        } catch (SecurityException e) {
            toast("Is app ne file padhne ki permission nahi di");
        }
    }

    /** Reads the chat from Room off the main thread. Not stored locally -> picker. */
    private void openDraft(String key, String text) {
        final Context app = getApplicationContext();
        new Thread(() -> {
            Intent found = null;
            try {
                final String id = key.substring(2);
                if (key.startsWith("u:")) {
                    com.callx.app.db.entity.UserEntity u = AppDatabase.getInstance(app).userDao().getUser(id);
                    if (u != null) found = new Intent(app, ChatActivity.class)
                            .putExtra("partnerUid",   id)
                            .putExtra("partnerName",  u.name     != null ? u.name     : "")
                            .putExtra("partnerPhoto", u.photoUrl != null ? u.photoUrl : "")
                            .putExtra("partnerThumb", u.thumbUrl != null ? u.thumbUrl : "");
                } else {
                    com.callx.app.db.entity.GroupEntity g = AppDatabase.getInstance(app).groupDao().getGroup(id);
                    if (g != null) found = new Intent(app, GroupChatActivity.class)
                            .putExtra("groupId",    id)
                            .putExtra("groupName",  g.name    != null ? g.name    : "")
                            .putExtra("groupPhoto", g.iconUrl != null ? g.iconUrl : "");
                }
            } catch (Exception e) {
                android.util.Log.w("ShareReceiver", "chat lookup failed", e);
            }
            final Intent chat = found;
            runOnUiThread(() -> {
                if (isFinishing() || isDestroyed()) return;
                if (chat == null) {
                    openPicker(new ArrayList<>(), text, key);
                } else {
                    chat.putExtra(ShareDispatch.EXTRA_DRAFT, text).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                    if (hasMainTask()) startActivity(chat);
                    else startActivities(new Intent[]{   // cold start: Back lands on the chat list
                            new Intent(this, MainActivity.class).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK), chat});
                }
                finish();
            });
        }, "share-draft").start();
    }

    private boolean hasMainTask() {
        final ActivityManager am = (ActivityManager) getSystemService(ACTIVITY_SERVICE);
        for (ActivityManager.AppTask task : am.getAppTasks()) {
            try {
                final Intent base = task.getTaskInfo().baseIntent;
                if (base.getComponent() != null
                        && MainActivity.class.getName().equals(base.getComponent().getClassName())) return true;
            } catch (IllegalArgumentException ignored) { }   // task just went away
        }
        return false;
    }

    private void toast(String msg) {
        Toast.makeText(getApplicationContext(), msg, Toast.LENGTH_LONG).show();
    }

    @SuppressWarnings("deprecation")
    private static ArrayList<Uri> streams(Intent in) {
        ArrayList<Uri> out = new ArrayList<>();
        if (Intent.ACTION_SEND_MULTIPLE.equals(in.getAction())) {
            ArrayList<Uri> list = in.getParcelableArrayListExtra(Intent.EXTRA_STREAM);
            if (list != null) for (Uri u : list) if (u != null) out.add(u);
        } else if (Intent.ACTION_SEND.equals(in.getAction())) {
            Uri u = in.getParcelableExtra(Intent.EXTRA_STREAM);
            if (u != null) out.add(u);
        }
        return out;
    }

    /** Shortcut ids are "chat_<uidA>_<uidB>" or "group_<groupId>". */
    private static String preselect(String shortcutId) {
        if (shortcutId == null) return null;
        if (shortcutId.startsWith("group_")) return "g:" + shortcutId.substring(6);
        if (shortcutId.startsWith("chat_")) {
            String me = FirebaseAuth.getInstance().getCurrentUser().getUid();
            String pair = shortcutId.substring(5);
            if (pair.startsWith(me + "_")) return "u:" + pair.substring(me.length() + 1);
            if (pair.endsWith("_" + me)) return "u:" + pair.substring(0, pair.length() - me.length() - 1);
        }
        return null;
    }
}
