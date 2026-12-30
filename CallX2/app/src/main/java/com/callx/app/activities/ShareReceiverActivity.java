package com.callx.app.activities;

import android.content.ClipData;
import android.content.Intent;
import android.net.Uri;
import android.os.Bundle;
import android.widget.Toast;

import androidx.appcompat.app.AppCompatActivity;

import com.callx.app.utils.ShareDispatch;
import com.google.firebase.auth.FirebaseAuth;

import java.util.ArrayList;
import java.util.UUID;

/**
 * Entry point for the system share sheet (SEND / SEND_MULTIPLE, any type). Does no file work:
 * it passes the streams (with read grant) straight to the chat picker, which copies them while
 * the user is choosing.
 */
public class ShareReceiverActivity extends AppCompatActivity {

    @Override
    protected void onCreate(Bundle state) {
        super.onCreate(state);
        forward();
        finish();
    }

    private void forward() {
        if (FirebaseAuth.getInstance().getCurrentUser() == null) {
            toast("Pehle CallX me login karo");
            startActivity(new Intent(this, MainActivity.class).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
            return;
        }
        final Intent in = getIntent();
        final ArrayList<Uri> sources = new ArrayList<>();
        for (Uri u : streams(in)) if (ShareStaging.allowed(this, u)) sources.add(u);
        final CharSequence cs = in.getCharSequenceExtra(Intent.EXTRA_TEXT);
        String text = cs != null ? cs.toString().trim() : "";
        if (text.length() > ShareDispatch.MAX_TEXT) text = text.substring(0, ShareDispatch.MAX_TEXT);
        if (sources.isEmpty() && text.isEmpty()) { toast("Share karne ke liye kuch nahi mila"); return; }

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
        String preselect = preselect(in.getStringExtra("android.intent.extra.shortcut.ID"));
        if (preselect != null) i.putExtra(ShareDispatch.EXTRA_PRESELECT, preselect);
        try {
            startActivity(i);
        } catch (SecurityException e) {
            toast("Is app ne file padhne ki permission nahi di");
        }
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
