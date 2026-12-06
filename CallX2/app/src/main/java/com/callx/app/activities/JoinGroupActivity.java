package com.callx.app.activities;

import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.net.Uri;
import android.os.Bundle;
import android.view.Gravity;
import android.widget.FrameLayout;
import android.widget.ProgressBar;
import android.widget.Toast;

import androidx.appcompat.app.AppCompatActivity;

import com.callx.app.group.GroupChatActivity;
import com.callx.app.utils.GroupInviteClient;
import com.google.firebase.auth.FirebaseAuth;

/**
 * Group invite-link handler (callx://join/{groupId}?t={token} and
 * https://callx-server.onrender.com/join/{groupId}?t={token}).
 *
 * v1113: the whole join now happens on the server (POST /group/join).
 * Before, this screen read groups/{id} directly — but that node is
 * member-read-only in the Firebase rules, so every new person hit
 * PERMISSION_DENIED and "Error joining group". It also wrote the membership
 * flag to users/{uid}/groups (the chat list reads userGroups/{uid}), and read
 * the WHOLE group node (including every chat message) just to check a token.
 *
 * Server replies: joined | already_member | requested | pending, or an error.
 */
public class JoinGroupActivity extends AppCompatActivity {

    private static final String PREFS = "callx_pending_link";
    private static final String KEY_URI = "join_uri";
    private static final String KEY_TS = "join_ts";
    private static final long PENDING_MAX_AGE_MS = 30L * 60L * 1000L;

    private boolean finishedFlow;

    @Override protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);

        Uri data = getIntent() != null ? getIntent().getData() : null;

        // Not logged in: remember the link, resume it right after login (MainActivity).
        if (FirebaseAuth.getInstance().getCurrentUser() == null) {
            if (data != null) savePendingJoin(this, data);
            startActivity(new Intent(this, AuthActivity.class));
            finish();
            return;
        }

        if (data == null) { finish(); return; }

        // callx://join/{groupId}?t=token  |  https://host/join/{groupId}?t=token
        final String groupId = data.getLastPathSegment();
        if (groupId == null || groupId.isEmpty() || "join".equals(groupId)) {
            Toast.makeText(this, "Invalid invite link", Toast.LENGTH_SHORT).show();
            finish();
            return;
        }
        final String token = data.getQueryParameter("t");

        // Minimal, allocation-light progress UI (no layout inflation).
        FrameLayout root = new FrameLayout(this);
        ProgressBar pb = new ProgressBar(this);
        root.addView(pb, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT, FrameLayout.LayoutParams.WRAP_CONTENT, Gravity.CENTER));
        setContentView(root);

        GroupInviteClient.join(groupId, token, r -> {
            if (finishedFlow || isFinishing() || isDestroyed()) return;
            finishedFlow = true;
            String name = (r.groupName == null || r.groupName.isEmpty()) ? "Group" : r.groupName;
            switch (r.code) {
                case GroupInviteClient.Result.OK:
                    if ("joined".equals(r.status)) {
                        toast("Joined '" + name + "'! 🎉", false);
                        openGroup(groupId, name, r.groupPhoto);
                    } else if ("already_member".equals(r.status)) {
                        openGroup(groupId, name, r.groupPhoto);
                    } else if ("requested".equals(r.status)) {
                        toast("Request sent! Waiting for admin approval to join '" + name + "'", true);
                        finish();
                    } else { // pending
                        toast("Your request to join '" + name + "' is still pending approval", true);
                        finish();
                    }
                    break;
                case GroupInviteClient.Result.INVALID_TOKEN:
                    toast("This invite link has been reset by the group admin", true); finish(); break;
                case GroupInviteClient.Result.NOT_FOUND:
                    toast("Group not found or invite has expired", true); finish(); break;
                case GroupInviteClient.Result.INVALID_LINK:
                    toast("Invalid invite link", false); finish(); break;
                case GroupInviteClient.Result.RATE_LIMITED:
                    toast("Too many attempts. Please try again in a minute", true); finish(); break;
                case GroupInviteClient.Result.AUTH:
                    toast("Please sign in again to join this group", true); finish(); break;
                default: // NETWORK / ERROR
                    toast("Couldn't join right now. Check your connection and open the link again", true);
                    finish();
            }
        });
    }

    private void toast(String msg, boolean lengthLong) {
        Toast.makeText(getApplicationContext(), msg, lengthLong ? Toast.LENGTH_LONG : Toast.LENGTH_SHORT).show();
    }

    private void openGroup(String groupId, String groupName, String groupPhoto) {
        Intent i = new Intent(this, GroupChatActivity.class);
        i.putExtra("groupId", groupId);
        i.putExtra("groupName", groupName != null ? groupName : "Group");
        // Header paints instantly with the icon the server already returned.
        if (groupPhoto != null && !groupPhoto.isEmpty()) i.putExtra("groupPhoto", groupPhoto);
        startActivity(i);
        finish();
    }

    // ── pending join link across login ───────────────────────────────────

    /** Remember an invite link tapped while logged out. */
    public static void savePendingJoin(Context c, Uri uri) {
        if (c == null || uri == null) return;
        c.getApplicationContext().getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
                .putString(KEY_URI, uri.toString())
                .putLong(KEY_TS, System.currentTimeMillis())
                .apply();
    }

    /** Returns (and clears) a still-fresh pending invite link, or null. Call once the user is logged in. */
    public static Uri consumePendingJoin(Context c) {
        if (c == null) return null;
        SharedPreferences sp = c.getApplicationContext().getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        String s = sp.getString(KEY_URI, null);
        long ts = sp.getLong(KEY_TS, 0L);
        if (s == null) return null;
        sp.edit().clear().apply();
        if (System.currentTimeMillis() - ts > PENDING_MAX_AGE_MS) return null;
        try { return Uri.parse(s); } catch (Exception e) { return null; }
    }
}
