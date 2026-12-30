package com.callx.app.activities;

import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.net.Uri;
import android.os.Bundle;
import android.view.View;
import android.widget.Button;
import android.widget.ImageView;
import android.widget.TextView;
import android.widget.Toast;

import androidx.appcompat.app.AppCompatActivity;

import com.callx.app.R;
import com.callx.app.cache.GroupAvatarBinder;
import com.callx.app.group.GroupChatActivity;
import com.callx.app.utils.GroupInviteClient;
import com.google.firebase.auth.FirebaseAuth;

/**
 * Group invite-link handler (callx://join/{groupId}?t={token} and
 * https://callx-server.onrender.com/join/{groupId}?t={token}).
 *
 * v1115 — WhatsApp-style: opening the link only shows a PREVIEW card (icon, name,
 * member count, description). Nothing is joined until the person taps
 * "Join group" / "Request to join". Existing members skip the card and land
 * straight in the chat.
 *
 * v1113: the join itself happens on the server (POST /group/join) because
 * groups/{id} is member-read-only in the Firebase rules; the preview uses
 * POST /group/invite-info (no side effects).
 */
public class JoinGroupActivity extends AppCompatActivity {

    private static final String PREFS = "callx_pending_link";
    private static final String KEY_URI = "join_uri";
    private static final String KEY_TS = "join_ts";
    private static final long PENDING_MAX_AGE_MS = 30L * 60L * 1000L;

    private String groupId;
    private String token;
    private String groupName = "Group";
    private String groupPhoto = "";
    private boolean approvalRequired;
    private boolean joining;

    private View content, progress;
    private Button btnJoin;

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
        groupId = data.getLastPathSegment();
        if (groupId == null || groupId.isEmpty() || "join".equals(groupId)) {
            Toast.makeText(this, "Invalid invite link", Toast.LENGTH_SHORT).show();
            finish();
            return;
        }
        token = data.getQueryParameter("t");

        setContentView(R.layout.activity_join_group);
        content = findViewById(R.id.jg_content);
        progress = findViewById(R.id.jg_progress);
        btnJoin = findViewById(R.id.jg_join);
        findViewById(R.id.jg_cancel).setOnClickListener(v -> finish());
        btnJoin.setOnClickListener(v -> doJoin());

        // v1683: publish our prekey bundle while the preview is on screen, so members can seal their
        // Sender Key to us the moment the join push reaches them.
        com.callx.app.utils.E2EEncryptionManager.getInstance(this).publishBundle();

        // Step 1 — preview only. No membership change happens here.
        GroupInviteClient.preview(groupId, token, r -> {
            if (isFinishing() || isDestroyed()) return;
            if (r.code != GroupInviteClient.Result.OK) { failAndFinish(r.code); return; }

            groupName = (r.groupName == null || r.groupName.isEmpty()) ? "Group" : r.groupName;
            groupPhoto = r.groupPhoto == null ? "" : r.groupPhoto;
            approvalRequired = r.approvalRequired;

            // Already in the group → no card, straight into the chat (same as WhatsApp).
            if (r.alreadyMember) { openGroup(); return; }

            bindCard(r);
        });
    }

    private void bindCard(GroupInviteClient.Result r) {
        ImageView icon = findViewById(R.id.jg_icon);
        if (!groupPhoto.isEmpty()) {
            GroupAvatarBinder.bind(this, icon, groupPhoto, GroupAvatarBinder.TIER_HEADER, R.drawable.ic_group);
        } else {
            icon.setImageResource(R.drawable.ic_group);
        }
        ((TextView) findViewById(R.id.jg_name)).setText(groupName);
        ((TextView) findViewById(R.id.jg_meta)).setText(
                r.memberCount == 1 ? "Group · 1 member" : "Group · " + r.memberCount + " members");

        TextView desc = findViewById(R.id.jg_desc);
        if (r.description != null && !r.description.trim().isEmpty()) {
            desc.setText(r.description.trim());
            desc.setVisibility(View.VISIBLE);
        }

        TextView hint = findViewById(R.id.jg_hint);
        if (approvalRequired) {
            hint.setText("Admins review requests to join this group.");
            hint.setVisibility(View.VISIBLE);
        }

        if (r.requestPending) {
            btnJoin.setText("Request sent · pending approval");
            btnJoin.setEnabled(false);
            btnJoin.setAlpha(0.6f);
        } else {
            btnJoin.setText(approvalRequired ? "Request to join" : "Join group");
        }

        progress.setVisibility(View.GONE);
        content.setVisibility(View.VISIBLE);
    }

    // Step 2 — only on the explicit tap.
    private void doJoin() {
        if (joining) return;
        joining = true;
        btnJoin.setEnabled(false);
        btnJoin.setText(approvalRequired ? "Sending request…" : "Joining…");

        GroupInviteClient.join(groupId, token, r -> {
            if (isFinishing() || isDestroyed()) return;
            if (r.code == GroupInviteClient.Result.OK) {
                if (r.groupName != null && !r.groupName.isEmpty()) groupName = r.groupName;
                if (r.groupPhoto != null && !r.groupPhoto.isEmpty()) groupPhoto = r.groupPhoto;
                if ("joined".equals(r.status)) {
                    // v1687: seed the join time so the first open need not wait for it. 5 minutes early to
                    // be safe against a wrong phone clock; GroupChatActivity replaces it with the server value.
                    getSharedPreferences("group_joined_at", MODE_PRIVATE).edit()
                            .putLong(com.callx.app.utils.FirebaseUtils.getCurrentUid() + "_" + groupId,
                                    System.currentTimeMillis() - 5 * 60_000L)
                            .apply();
                    toast("Joined '" + groupName + "'! 🎉", false);
                    openGroup();
                } else if ("already_member".equals(r.status)) {
                    openGroup();
                } else if ("requested".equals(r.status)) {
                    toast("Request sent! Waiting for admin approval to join '" + groupName + "'", true);
                    finish();
                } else { // pending
                    toast("Your request to join '" + groupName + "' is still pending approval", true);
                    finish();
                }
                return;
            }
            if (r.code == GroupInviteClient.Result.NETWORK || r.code == GroupInviteClient.Result.ERROR) {
                // Let the person retry from the same card.
                joining = false;
                btnJoin.setEnabled(true);
                btnJoin.setText(approvalRequired ? "Request to join" : "Join group");
                toast("Couldn't join right now. Check your connection and try again", true);
                return;
            }
            failAndFinish(r.code);
        });
    }

    private void failAndFinish(int code) {
        switch (code) {
            case GroupInviteClient.Result.INVALID_TOKEN:
                toast("This invite link has been reset by the group admin", true); break;
            case GroupInviteClient.Result.NOT_FOUND:
                toast("Group not found or invite has expired", true); break;
            case GroupInviteClient.Result.INVALID_LINK:
                toast("Invalid invite link", false); break;
            case GroupInviteClient.Result.RATE_LIMITED:
                toast("Too many attempts. Please try again in a minute", true); break;
            case GroupInviteClient.Result.AUTH:
                toast("Please sign in again to join this group", true); break;
            default:
                toast("Couldn't open this invite right now. Check your connection and open the link again", true);
        }
        finish();
    }

    private void toast(String msg, boolean lengthLong) {
        Toast.makeText(getApplicationContext(), msg, lengthLong ? Toast.LENGTH_LONG : Toast.LENGTH_SHORT).show();
    }

    private void openGroup() {
        // v1683: after a join, hand our Sender Key to the others and pick up theirs right away.
        String me = com.callx.app.utils.FirebaseUtils.getCurrentUid();
        if (me != null && groupId != null) {
            com.callx.app.utils.GroupE2EManager.getInstance(this).ensureGroupCrypto(groupId, me, null);
        }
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
