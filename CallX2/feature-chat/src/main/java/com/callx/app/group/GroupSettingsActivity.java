package com.callx.app.group;

import android.content.Intent;
import android.content.SharedPreferences;
import android.media.RingtoneManager;
import android.net.Uri;
import android.os.Bundle;
import android.view.View;
import android.widget.TextView;
import android.widget.Toast;
import androidx.activity.result.ActivityResultLauncher;
import androidx.activity.result.contract.ActivityResultContracts;
import androidx.appcompat.app.AlertDialog;
import androidx.appcompat.app.AppCompatActivity;
import androidx.appcompat.widget.SwitchCompat;
import androidx.appcompat.widget.Toolbar;
import com.callx.app.chat.R;
import com.callx.app.utils.FirebaseUtils;
import com.google.firebase.auth.FirebaseAuth;
import com.google.firebase.database.*;
import java.util.HashMap;
import java.util.Map;

/**
 * GroupSettingsActivity — Ultra-advanced comprehensive group settings.
 *
 * Features:
 *  1.  Mute notifications: off / 1 hour / 8 hours / 1 week / always
 *  2.  Custom notification tone (system ringtone picker)
 *  3.  Notification preview toggle
 *  4.  @Mention alert priority bypass (always notify even if muted)
 *  5.  DND schedule for this group (set quiet hours)
 *  6.  Auto-download images & videos (Wi-Fi only / always / off)
 *  7.  Save to gallery toggle
 *  8.  Disappearing messages timer (admin only)
 *  9.  Screenshot lock for this chat
 * 10.  Encryption info dialog
 * 11.  Admin permissions: who can send, who can edit info
 * 12.  Admin approval required to join
 * 13.  Only admins can add members toggle
 *
 * Settings are stored in:
 *  - Firebase:  groups/{groupId}/settings/{uid}/...  (per-user settings)
 *  - Firebase:  groups/{groupId}/groupSettings/...   (group-level, admin-controlled)
 *  - SharedPrefs: "group_settings_{groupId}"         (offline cache)
 */
public class GroupSettingsActivity extends AppCompatActivity {

    public static final String EXTRA_GROUP_ID   = "groupId";
    public static final String EXTRA_GROUP_NAME = "groupName";

    private static final String PREF_PREFIX = "group_settings_";

    private String groupId, groupName, currentUid;
    private boolean isAdmin = false;

    // Prefs
    private SharedPreferences prefs;

    // Views — Notifications
    private TextView    tvMuteStatus, tvNotifTone, tvDNDStatus;
    private SwitchCompat swNotifPreview, swMentionAlert;

    // Views — Media
    private SwitchCompat swAutoDlImages, swAutoDlVideos, swSaveGallery;

    // Views — Permissions (admin)
    private View    labelPermissions, cardPermissions;
    private TextView tvSendPerm, tvEditPerm;
    private SwitchCompat swApprovalRequired, swAdminAddOnly;

    // Views — Slow Mode (admin)
    private View    labelSlowMode, cardSlowMode;
    private TextView tvSlowModeStatus;

    // Views — Anonymous Posting (admin)
    private View    labelAnonymous, cardAnonymous;
    private SwitchCompat swAnonymousPosting;

    // Views — Topics (admin)
    private View    labelTopics, cardTopics;
    private SwitchCompat swTopicsEnabled;

    // ── Local state ───────────────────────────────────────────────────────
    private int currentSlowModeSecs = 0;

    // WHATSAPP-LEVEL FIX (false-fire guard): setupSwitchListeners() runs
    // BEFORE loadFirebaseSettings() in onCreate(), so the switches already
    // have listeners attached when loadFirebaseSettings() calls
    // setChecked(...) to reflect the value it just read from Firebase. That
    // programmatic setChecked() fires the listener exactly like a real user
    // tap would — without this guard, every future "post an audit log /
    // system message on settings change" hook would fire once on every
    // single Settings screen open, even when nothing actually changed.
    // Two separate flags because groupSettings (approvalRequired,
    // adminAddOnly, anonymousPostingEnabled) and topicsEnabled load via two
    // independent async Firebase reads — one finishing doesn't mean the
    // other has.
    private boolean firebaseSettingsLoaded = false;
    private boolean topicsLoaded = false;

    // Views — Privacy
    private TextView    tvDisappearing;
    private TextView    tvMsgTimer;
    private TextView    tvAutoDeleteOld;
    private SwitchCompat swScreenshotLock;

    // Ringtone picker
    private ActivityResultLauncher<Intent> ringtonePicker;
    private String selectedToneUri = null;

    // ── Lifecycle ─────────────────────────────────────────────────────────
    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_group_settings);

        groupId   = getIntent().getStringExtra(EXTRA_GROUP_ID);
        groupName = getIntent().getStringExtra(EXTRA_GROUP_NAME);

        if (groupId == null || FirebaseAuth.getInstance().getCurrentUser() == null) {
            finish();
            return;
        }
        currentUid = FirebaseUtils.getCurrentUid();
        prefs = getSharedPreferences(PREF_PREFIX + groupId, MODE_PRIVATE);

        bindViews();
        setupToolbar();
        setupRingtonePicker();
        loadSavedSettings();
        setupClickListeners();
        setupSwitchListeners();
        loadFirebaseSettings();
        checkAdminStatus();
    }

    // ── View Binding ──────────────────────────────────────────────────────
    private void bindViews() {
        tvMuteStatus        = findViewById(R.id.tv_mute_status);
        tvNotifTone         = findViewById(R.id.tv_notif_tone);
        tvDNDStatus         = findViewById(R.id.tv_dnd_status);
        swNotifPreview      = findViewById(R.id.sw_notif_preview);
        swMentionAlert      = findViewById(R.id.sw_mention_alert);
        swAutoDlImages      = findViewById(R.id.sw_auto_dl_images);
        swAutoDlVideos      = findViewById(R.id.sw_auto_dl_videos);
        swSaveGallery       = findViewById(R.id.sw_save_gallery);
        labelPermissions    = findViewById(R.id.label_permissions);
        cardPermissions     = findViewById(R.id.card_permissions);
        tvSendPerm          = findViewById(R.id.tv_send_perm);
        tvEditPerm          = findViewById(R.id.tv_edit_perm);
        swApprovalRequired  = findViewById(R.id.sw_approval_required);
        swAdminAddOnly      = findViewById(R.id.sw_admin_add_only);

        // Slow Mode views
        labelSlowMode       = findViewById(R.id.label_slow_mode);
        cardSlowMode        = findViewById(R.id.card_slow_mode);
        tvSlowModeStatus    = findViewById(R.id.tv_slow_mode_status);

        // Anonymous Posting views
        labelAnonymous      = findViewById(R.id.label_anonymous);
        cardAnonymous       = findViewById(R.id.card_anonymous);
        swAnonymousPosting  = findViewById(R.id.sw_anonymous_posting);

        // Topics views
        labelTopics         = findViewById(R.id.label_topics);
        cardTopics          = findViewById(R.id.card_topics);
        swTopicsEnabled     = findViewById(R.id.sw_topics_enabled);
        tvDisappearing      = findViewById(R.id.tv_disappearing);
        tvMsgTimer          = findViewById(R.id.tv_msg_timer);
        tvAutoDeleteOld     = findViewById(R.id.tv_auto_delete_old);
        swScreenshotLock    = findViewById(R.id.sw_screenshot_lock);
    }

    // ── Toolbar ───────────────────────────────────────────────────────────
    private void setupToolbar() {
        Toolbar toolbar = findViewById(R.id.toolbar);
        setSupportActionBar(toolbar);
        if (getSupportActionBar() != null) {
            getSupportActionBar().setDisplayHomeAsUpEnabled(true);
            getSupportActionBar().setTitle(groupName != null ? groupName + " Settings" : "Group Settings");
        }
        toolbar.setNavigationOnClickListener(v -> finish());
    }

    // ── Ringtone Picker ───────────────────────────────────────────────────
    private void setupRingtonePicker() {
        // We use Intent for ringtone picking (ACTION_RINGTONE_PICKER)
        ringtonePicker = registerForActivityResult(
                new ActivityResultContracts.StartActivityForResult(),
                result -> {
                    if (result.getResultCode() == RESULT_OK && result.getData() != null) {
                        Uri uri = result.getData().getParcelableExtra(
                                RingtoneManager.EXTRA_RINGTONE_PICKED_URI);
                        if (uri != null) {
                            selectedToneUri = uri.toString();
                            String name = RingtoneManager.getRingtone(this, uri)
                                    .getTitle(this);
                            tvNotifTone.setText(name != null ? name : "Custom");
                            prefs.edit().putString("notif_tone", selectedToneUri).apply();
                            saveUserSetting("notifTone", selectedToneUri);
                        } else {
                            // "None" selected
                            tvNotifTone.setText("None");
                            prefs.edit().remove("notif_tone").apply();
                            saveUserSetting("notifTone", "none");
                        }
                    }
                }
        );
    }

    // ── Load saved settings from SharedPreferences ─────────────────────────
    private void loadSavedSettings() {
        // Mute status
        long muteUntil = prefs.getLong("mute_until", 0);
        updateMuteStatusView(muteUntil);

        // Tone
        String tone = prefs.getString("notif_tone", null);
        tvNotifTone.setText(tone == null ? "Default" : getToneNameFromUri(tone));

        // DND
        String dndFrom = prefs.getString("dnd_from", null);
        String dndTo   = prefs.getString("dnd_to", null);
        if (dndFrom != null && dndTo != null)
            tvDNDStatus.setText(dndFrom + " – " + dndTo);
        else
            tvDNDStatus.setText("Off");

        // Switches
        swNotifPreview.setChecked(prefs.getBoolean("notif_preview", true));
        swMentionAlert.setChecked(prefs.getBoolean("mention_alert", true));
        swAutoDlImages.setChecked(prefs.getBoolean("auto_dl_images", true));
        swAutoDlVideos.setChecked(prefs.getBoolean("auto_dl_videos", false));
        swSaveGallery.setChecked(prefs.getBoolean("save_gallery", false));
        swScreenshotLock.setChecked(prefs.getBoolean("screenshot_lock", false));
    }

    // ── Click listeners ───────────────────────────────────────────────────
    private void setupClickListeners() {
        // Mute
        findViewById(R.id.row_mute).setOnClickListener(v -> showMuteDialog());

        // Notification tone
        findViewById(R.id.row_notif_tone).setOnClickListener(v -> openRingtonePicker());

        // DND schedule
        findViewById(R.id.row_dnd_schedule).setOnClickListener(v -> showDNDDialog());

        // Disappearing messages
        findViewById(R.id.row_disappearing).setOnClickListener(v -> showDisappearingDialog());

        // Message timer
        findViewById(R.id.row_msg_timer).setOnClickListener(v -> showMsgTimerDialog());

        // Auto-delete old messages
        findViewById(R.id.row_auto_delete_old).setOnClickListener(v -> showAutoDeleteOldDialog());

        // Encryption info
        findViewById(R.id.row_encryption).setOnClickListener(v -> showEncryptionInfo());

        // Slow Mode (admin only)
        if (cardSlowMode != null) {
            View rowSlowMode = cardSlowMode.findViewById(R.id.row_slow_mode);
            if (rowSlowMode != null) rowSlowMode.setOnClickListener(v -> {
                if (!isAdmin) {
                    Toast.makeText(this, "Only admins can change slow mode", Toast.LENGTH_SHORT).show();
                    return;
                }
                showSlowModeDialog();
            });
        }

        // Permissions (admin only)
        if (cardPermissions != null) {
            View rowSend = cardPermissions.findViewById(R.id.row_send_messages);
            View rowEdit = cardPermissions.findViewById(R.id.row_edit_info);
            if (rowSend != null) rowSend.setOnClickListener(v -> showSendPermDialog());
            if (rowEdit != null) rowEdit.setOnClickListener(v -> showEditPermDialog());
        }
    }

    // ── Switch listeners ──────────────────────────────────────────────────
    private void setupSwitchListeners() {
        swNotifPreview.setOnCheckedChangeListener((btn, checked) -> {
            prefs.edit().putBoolean("notif_preview", checked).apply();
            saveUserSetting("notifPreview", checked ? "1" : "0");
        });

        swMentionAlert.setOnCheckedChangeListener((btn, checked) -> {
            prefs.edit().putBoolean("mention_alert", checked).apply();
            saveUserSetting("mentionAlert", checked ? "1" : "0");
        });

        swAutoDlImages.setOnCheckedChangeListener((btn, checked) -> {
            prefs.edit().putBoolean("auto_dl_images", checked).apply();
            saveUserSetting("autoDlImages", checked ? "1" : "0");
        });

        swAutoDlVideos.setOnCheckedChangeListener((btn, checked) -> {
            prefs.edit().putBoolean("auto_dl_videos", checked).apply();
            saveUserSetting("autoDlVideos", checked ? "1" : "0");
        });

        swSaveGallery.setOnCheckedChangeListener((btn, checked) -> {
            prefs.edit().putBoolean("save_gallery", checked).apply();
            saveUserSetting("saveGallery", checked ? "1" : "0");
        });

        swScreenshotLock.setOnCheckedChangeListener((btn, checked) -> {
            prefs.edit().putBoolean("screenshot_lock", checked).apply();
            saveUserSetting("screenshotLock", checked ? "1" : "0");
            if (checked)
                Toast.makeText(this, "Screenshots disabled for this group", Toast.LENGTH_SHORT).show();
        });

        // Admin-only switches
        swAnonymousPosting.setOnCheckedChangeListener((btn, checked) -> {
            if (!isAdmin) { swAnonymousPosting.setChecked(!checked); return; }
            saveGroupSetting("anonymousPostingEnabled", checked ? "true" : "false");
            Toast.makeText(this, checked ? "Anonymous posting enabled" : "Anonymous posting disabled", Toast.LENGTH_SHORT).show();
            if (firebaseSettingsLoaded) postSettingsAudit("Anonymous posting: " + (checked ? "On" : "Off"), checked ? "turned on anonymous posting in this group" : "turned off anonymous posting in this group");
        });

        swTopicsEnabled.setOnCheckedChangeListener((btn, checked) -> {
            if (!isAdmin) { swTopicsEnabled.setChecked(!checked); return; }
            // BUG FIX: topicsEnabled is a top-level Group field
            // (groups/{groupId}/topicsEnabled per Group.java + upgrade notes),
            // NOT nested under groupSettings like anonymousPostingEnabled/
            // slowModeSecs. Writing it under groupSettings meant GroupInfoActivity's
            // top-level read (and the Group model's own topicsEnabled field) never
            // saw the real value — Topics button visibility never updated.
            FirebaseUtils.getGroupsRef().child(groupId).child("topicsEnabled").setValue(checked);
            Toast.makeText(this, checked ? "Topics enabled" : "Topics disabled", Toast.LENGTH_SHORT).show();
            if (topicsLoaded) postSettingsAudit("Topics: " + (checked ? "On" : "Off"), checked ? "turned on topics in this group" : "turned off topics in this group");
        });

        swApprovalRequired.setOnCheckedChangeListener((btn, checked) -> {
            if (!isAdmin) { swApprovalRequired.setChecked(!checked); return; }
            saveGroupSetting("approvalRequired", checked ? "1" : "0");
            if (firebaseSettingsLoaded) postSettingsAudit("Approval required to join: " + (checked ? "On" : "Off"), checked ? "turned on admin approval to join this group" : "turned off admin approval to join this group");
        });

        swAdminAddOnly.setOnCheckedChangeListener((btn, checked) -> {
            if (!isAdmin) { swAdminAddOnly.setChecked(!checked); return; }
            saveGroupSetting("adminAddOnly", checked ? "1" : "0");
            if (firebaseSettingsLoaded) postSettingsAudit("Only admins can add members: " + (checked ? "On" : "Off"), checked ? "changed this group's settings to allow only admins to add members" : "changed this group's settings to allow all members to add members");
        });
    }

    // ── Mute Dialog ───────────────────────────────────────────────────────
    private void showMuteDialog() {
        String[] options = {"Not muted", "1 hour", "8 hours", "1 week", "Always"};
        long[] durMs = {0, 3_600_000L, 28_800_000L, 604_800_000L, Long.MAX_VALUE};

        // Current state
        long muteUntil = prefs.getLong("mute_until", 0);
        int currentSel = 0;
        if (muteUntil == Long.MAX_VALUE) currentSel = 4;
        else if (muteUntil > System.currentTimeMillis()) {
            long remaining = muteUntil - System.currentTimeMillis();
            if (remaining > 300_000_000L) currentSel = 3;
            else if (remaining > 20_000_000L) currentSel = 2;
            else currentSel = 1;
        }

        com.callx.app.utils.AlertDialogStyler.showRounded(
            new AlertDialog.Builder(this)
                .setTitle("Mute Notifications")
                .setSingleChoiceItems(options, currentSel, null)
                .setPositiveButton("OK", (d, w) -> {
                    int sel = ((AlertDialog) d).getListView().getCheckedItemPosition();
                    if (sel < 0) sel = 0;
                    long until;
                    if (sel == 0) {
                        until = 0; // unmute
                    } else if (sel == 4) {
                        until = Long.MAX_VALUE;
                    } else {
                        until = System.currentTimeMillis() + durMs[sel];
                    }
                    prefs.edit().putLong("mute_until", until).apply();
                    updateMuteStatusView(until);
                    saveUserSetting("muteUntil", String.valueOf(until));
                    // Also update Firebase group mutedBy
                    if (until > 0) {
                        FirebaseUtils.getGroupsRef().child(groupId)
                                .child("mutedBy").child(currentUid).setValue(true);
                    } else {
                        FirebaseUtils.getGroupsRef().child(groupId)
                                .child("mutedBy").child(currentUid).removeValue();
                    }
                    Toast.makeText(this, sel == 0 ? "Unmuted" : "Muted: " + options[sel],
                            Toast.LENGTH_SHORT).show();
                })
                .setNegativeButton("Cancel", null)
        .create());
    }

    private void updateMuteStatusView(long muteUntil) {
        if (muteUntil == 0) {
            tvMuteStatus.setText("Not muted");
        } else if (muteUntil == Long.MAX_VALUE) {
            tvMuteStatus.setText("Always muted");
        } else {
            long remaining = muteUntil - System.currentTimeMillis();
            if (remaining <= 0) {
                tvMuteStatus.setText("Not muted");
                prefs.edit().putLong("mute_until", 0).apply();
            } else {
                long hours = remaining / 3_600_000L;
                if (hours >= 24) {
                    tvMuteStatus.setText("Muted for " + (hours / 24) + " day(s)");
                } else if (hours >= 1) {
                    tvMuteStatus.setText("Muted for " + hours + " hour(s)");
                } else {
                    tvMuteStatus.setText("Muted for " + (remaining / 60_000L) + " min(s)");
                }
            }
        }
    }

    // ── Ringtone picker ───────────────────────────────────────────────────
    private void openRingtonePicker() {
        android.content.Intent intent = new android.content.Intent(
                RingtoneManager.ACTION_RINGTONE_PICKER);
        intent.putExtra(RingtoneManager.EXTRA_RINGTONE_TYPE, RingtoneManager.TYPE_NOTIFICATION);
        intent.putExtra(RingtoneManager.EXTRA_RINGTONE_TITLE, "Select Notification Tone");
        intent.putExtra(RingtoneManager.EXTRA_RINGTONE_SHOW_SILENT, true);
        intent.putExtra(RingtoneManager.EXTRA_RINGTONE_SHOW_DEFAULT, true);
        String savedUri = prefs.getString("notif_tone", null);
        if (savedUri != null)
            intent.putExtra(RingtoneManager.EXTRA_RINGTONE_EXISTING_URI,
                    Uri.parse(savedUri));
        ringtonePicker.launch(null);
    }

    private String getToneNameFromUri(String uriStr) {
        if ("none".equals(uriStr)) return "None";
        try {
            android.media.Ringtone r = RingtoneManager.getRingtone(this, Uri.parse(uriStr));
            if (r != null) return r.getTitle(this);
        } catch (Exception ignored) {}
        return "Custom";
    }

    // ── DND Schedule Dialog ───────────────────────────────────────────────
    private void showDNDDialog() {
        String[] opts = {"Off", "10pm – 7am", "11pm – 8am", "Custom…"};
        com.callx.app.utils.AlertDialogStyler.showRounded(
            new AlertDialog.Builder(this)
                .setTitle("DND Schedule (this group)")
                .setItems(opts, (d, which) -> {
                    switch (which) {
                        case 0:
                            tvDNDStatus.setText("Off");
                            prefs.edit().remove("dnd_from").remove("dnd_to").apply();
                            saveUserSetting("dndFrom", "");
                            saveUserSetting("dndTo", "");
                            break;
                        case 1:
                            setDND("22:00", "07:00");
                            break;
                        case 2:
                            setDND("23:00", "08:00");
                            break;
                        case 3:
                            showCustomDNDDialog();
                            break;
                    }
                })
        .create());
    }

    private void setDND(String from, String to) {
        tvDNDStatus.setText(from + " – " + to);
        prefs.edit().putString("dnd_from", from).putString("dnd_to", to).apply();
        saveUserSetting("dndFrom", from);
        saveUserSetting("dndTo", to);
        Toast.makeText(this, "DND set: " + from + " – " + to, Toast.LENGTH_SHORT).show();
    }

    private void showCustomDNDDialog() {
        android.app.TimePickerDialog fromPicker = new android.app.TimePickerDialog(this,
                (view, hour, min) -> {
                    final String from = String.format(java.util.Locale.getDefault(),
                            "%02d:%02d", hour, min);
                    android.app.TimePickerDialog toPicker = new android.app.TimePickerDialog(this,
                            (v2, h2, m2) -> {
                                String to = String.format(java.util.Locale.getDefault(),
                                        "%02d:%02d", h2, m2);
                                setDND(from, to);
                            }, 7, 0, true);
                    toPicker.setTitle("DND End Time");
                    toPicker.show();
                }, 22, 0, true);
        fromPicker.setTitle("DND Start Time");
        fromPicker.show();
    }

    // ── Disappearing Messages Dialog ──────────────────────────────────────
    private void showDisappearingDialog() {
        String[] opts = {"Off", "24 hours", "7 days", "30 days", "90 days"};
        long[] msOpts = {0, 86_400_000L, 604_800_000L, 2_592_000_000L, 7_776_000_000L};

        long currentMs = prefs.getLong("disappearing_ms", 0);
        int currentSel = 0;
        for (int i = 0; i < msOpts.length; i++)
            if (msOpts[i] == currentMs) { currentSel = i; break; }

        com.callx.app.utils.AlertDialogStyler.showRounded(
            new AlertDialog.Builder(this)
                .setTitle("Disappearing Messages")
                .setSingleChoiceItems(opts, currentSel, null)
                .setPositiveButton("Set", (d, w) -> {
                    int sel = ((AlertDialog) d).getListView().getCheckedItemPosition();
                    if (sel < 0) sel = 0;
                    long ms = msOpts[sel];
                    prefs.edit().putLong("disappearing_ms", ms).apply();
                    tvDisappearing.setText(opts[sel]);
                    // Persist to Firebase (group-level, admin controlled or per-user)
                    if (isAdmin) {
                        FirebaseUtils.getGroupsRef().child(groupId)
                                .child("disappearingMs").setValue(ms == 0 ? null : ms);
                    }
                    saveUserSetting("disappearingMs", String.valueOf(ms));
                    Toast.makeText(this,
                            ms == 0 ? "Disappearing messages off"
                                    : "Messages disappear after " + opts[sel],
                            Toast.LENGTH_SHORT).show();
                })
                .setNegativeButton("Cancel", null)
        .create());
    }

    // ── Encryption Info ───────────────────────────────────────────────────
    // ── Message Timer Dialog ──────────────────────────────────────────────
    private void showMsgTimerDialog() {
        String[] labels = {"Off", "10 seconds", "30 seconds", "1 minute", "5 minutes", "1 hour"};
        long[]   values = {0, 10_000L, 30_000L, 60_000L, 300_000L, 3_600_000L};
        long current = prefs.getLong("msg_timer_ms", 0);
        int checkedIdx = 0;
        for (int i = 0; i < values.length; i++) { if (values[i] == current) { checkedIdx = i; break; } }
        final int[] sel = {checkedIdx};
        com.callx.app.utils.AlertDialogStyler.showRounded(
            new AlertDialog.Builder(this)
            .setTitle("⏱ Message Timer")
            .setMessage("Messages in this group will auto-delete after this time once seen.")
            .setSingleChoiceItems(labels, checkedIdx, (d, which) -> sel[0] = which)
            .setPositiveButton("Set", (d, w) -> {
                prefs.edit().putLong("msg_timer_ms", values[sel[0]]).apply();
                tvMsgTimer.setText(labels[sel[0]]);
                saveGroupSetting("msgTimerMs", String.valueOf(values[sel[0]]));
                Toast.makeText(this, "Message timer: " + labels[sel[0]], Toast.LENGTH_SHORT).show();
            })
            .setNegativeButton("Cancel", null)
        .create());
    }

    // ── Auto-Delete Old Messages Dialog ───────────────────────────────────
    private void showAutoDeleteOldDialog() {
        String[] labels = {"Never", "After 7 days", "After 30 days", "After 90 days", "After 6 months"};
        long[]   days   = {0, 7, 30, 90, 180};
        long current = prefs.getLong("auto_delete_days", 0);
        int checkedIdx = 0;
        for (int i = 0; i < days.length; i++) { if (days[i] == current) { checkedIdx = i; break; } }
        final int[] sel = {checkedIdx};
        com.callx.app.utils.AlertDialogStyler.showRounded(
            new AlertDialog.Builder(this)
            .setTitle("🗑 Auto-Delete Old Messages")
            .setMessage("Messages older than the selected period will be removed from this group on your device.")
            .setSingleChoiceItems(labels, checkedIdx, (d, which) -> sel[0] = which)
            .setPositiveButton("Set", (d, w) -> {
                prefs.edit().putLong("auto_delete_days", days[sel[0]]).apply();
                tvAutoDeleteOld.setText(labels[sel[0]]);
                saveGroupSetting("autoDeleteDays", String.valueOf(days[sel[0]]));
                Toast.makeText(this, "Auto-delete: " + labels[sel[0]], Toast.LENGTH_SHORT).show();
            })
            .setNegativeButton("Cancel", null)
        .create());
    }

    private void showEncryptionInfo() {
        com.callx.app.utils.AlertDialogStyler.showRounded(
            new AlertDialog.Builder(this)
                .setTitle("End-to-End Encryption")
                .setMessage("Messages and calls in this group are secured with end-to-end encryption. "
                        + "Only members of this group can read or hear them. "
                        + "Not even CallX can access your messages.\n\n"
                        + "Group ID: " + groupId)
                .setPositiveButton("OK", null)
        .create(), com.callx.app.utils.AlertDialogStyler.DialogSize.WIDE);
    }

    // ── Permission dialogs (admin) ─────────────────────────────────────────
    private void showSendPermDialog() {
        if (!isAdmin) {
            Toast.makeText(this, "Admin permissions required", Toast.LENGTH_SHORT).show();
            return;
        }
        String[] opts = {"All Members", "Admins Only"};
        String current = tvSendPerm.getText().toString();
        int sel = "Admins Only".equals(current) ? 1 : 0;
        com.callx.app.utils.AlertDialogStyler.showRounded(
            new AlertDialog.Builder(this)
                .setTitle("Who Can Send Messages")
                .setSingleChoiceItems(opts, sel, null)
                .setPositiveButton("OK", (d, w) -> {
                    int s = ((AlertDialog) d).getListView().getCheckedItemPosition();
                    if (s < 0) s = 0;
                    tvSendPerm.setText(opts[s]);
                    saveGroupSetting("sendPermission", s == 1 ? "admins" : "all");
                    postSettingsAudit("Who can send messages: " + opts[s], s == 1 ? "changed this group's settings to allow only admins to send messages" : "changed this group's settings to allow all members to send messages");
                    Toast.makeText(this, "Permission updated", Toast.LENGTH_SHORT).show();
                })
                .setNegativeButton("Cancel", null)
        .create());
    }

    private void showEditPermDialog() {
        if (!isAdmin) {
            Toast.makeText(this, "Admin permissions required", Toast.LENGTH_SHORT).show();
            return;
        }
        String[] opts = {"All Members", "Admins Only"};
        String current = tvEditPerm.getText().toString();
        int sel = "All Members".equals(current) ? 0 : 1;
        com.callx.app.utils.AlertDialogStyler.showRounded(
            new AlertDialog.Builder(this)
                .setTitle("Who Can Edit Group Info")
                .setSingleChoiceItems(opts, sel, null)
                .setPositiveButton("OK", (d, w) -> {
                    int s = ((AlertDialog) d).getListView().getCheckedItemPosition();
                    if (s < 0) s = 1;
                    tvEditPerm.setText(opts[s]);
                    saveGroupSetting("editPermission", s == 0 ? "all" : "admins");
                    postSettingsAudit("Who can edit group info: " + opts[s], s == 1 ? "changed this group's settings to allow only admins to edit group info" : "changed this group's settings to allow all members to edit group info");
                    Toast.makeText(this, "Permission updated", Toast.LENGTH_SHORT).show();
                })
                .setNegativeButton("Cancel", null)
        .create());
    }

    // ── Firebase helpers ──────────────────────────────────────────────────
    /**
     * Save per-user setting to Firebase:
     * groups/{groupId}/userSettings/{uid}/{key} = value
     */
    private void saveUserSetting(String key, Object value) {
        FirebaseUtils.getGroupsRef()
                .child(groupId)
                .child("userSettings")
                .child(currentUid)
                .child(key)
                .setValue(value);
    }

    /**
     * Save group-level setting (admin only) to Firebase:
     * groups/{groupId}/groupSettings/{key} = value
     */
    private void saveGroupSetting(String key, Object value) {
        FirebaseUtils.getGroupsRef()
                .child(groupId)
                .child("groupSettings")
                .child(key)
                .setValue(value);
    }

    /**
     * Load settings from Firebase on startup.
     */
    private void loadFirebaseSettings() {
        // Load user-specific settings from Firebase
        FirebaseUtils.getGroupsRef()
                .child(groupId)
                .child("userSettings")
                .child(currentUid)
                .addListenerForSingleValueEvent(new ValueEventListener() {
                    @Override
                    public void onDataChange(DataSnapshot snap) {
                        // Mute
                        String muteStr = snap.child("muteUntil").getValue(String.class);
                        if (muteStr != null) {
                            try {
                                long until = Long.parseLong(muteStr);
                                prefs.edit().putLong("mute_until", until).apply();
                                updateMuteStatusView(until);
                            } catch (NumberFormatException ignored) {}
                        }
                        // Disappearing
                        String dispStr = snap.child("disappearingMs").getValue(String.class);
                        if (dispStr != null) {
                            try {
                                long ms = Long.parseLong(dispStr);
                                prefs.edit().putLong("disappearing_ms", ms).apply();
                                String[] labels = {"Off","24 hours","7 days","30 days","90 days"};
                                long[] vals = {0,86400000L,604800000L,2592000000L,7776000000L};
                                for (int i = 0; i < vals.length; i++)
                                    if (vals[i] == ms) { tvDisappearing.setText(labels[i]); break; }
                            } catch (NumberFormatException ignored) {}
                        }
                    }
                    @Override public void onCancelled(DatabaseError e) {}
                });

        // Load group-level settings
        FirebaseUtils.getGroupsRef()
                .child(groupId)
                .child("groupSettings")
                .addListenerForSingleValueEvent(new ValueEventListener() {
                    @Override
                    public void onDataChange(DataSnapshot snap) {
                        String sendPerm = snap.child("sendPermission").getValue(String.class);
                        if ("admins".equals(sendPerm)) tvSendPerm.setText("Admins Only");
                        else tvSendPerm.setText("All Members");

                        String editPerm = snap.child("editPermission").getValue(String.class);
                        if ("all".equals(editPerm)) tvEditPerm.setText("All Members");
                        else tvEditPerm.setText("Admins Only");

                        String approvalStr = snap.child("approvalRequired").getValue(String.class);
                        swApprovalRequired.setChecked("1".equals(approvalStr));

                        String adminAddStr = snap.child("adminAddOnly").getValue(String.class);
                        swAdminAddOnly.setChecked("1".equals(adminAddStr));

                        // Slow Mode
                        Long slowModeLong = snap.child("slowModeSecs").getValue(Long.class);
                        currentSlowModeSecs = slowModeLong != null ? slowModeLong.intValue() : 0;
                        updateSlowModeStatus();

                        // Anonymous Posting
                        Boolean anonEnabled = snap.child("anonymousPostingEnabled").getValue(Boolean.class);
                        if (swAnonymousPosting != null)
                            swAnonymousPosting.setChecked(Boolean.TRUE.equals(anonEnabled));

                        // Guard set LAST — after every setChecked() above has
                        // already had its chance to fire the (currently
                        // harmless) listener while this flag was still false.
                        firebaseSettingsLoaded = true;
                    }
                    @Override public void onCancelled(DatabaseError e) {}
                });

        // Topics: BUG FIX — read from the top-level Group node (matches
        // where the toggle now saves + where Group.java/GroupInfoActivity
        // read it), not from groupSettings.
        FirebaseUtils.getGroupsRef().child(groupId).child("topicsEnabled")
                .addListenerForSingleValueEvent(new ValueEventListener() {
                    @Override public void onDataChange(DataSnapshot snap) {
                        Object raw = snap.getValue();
                        boolean topicsOn = (raw instanceof Boolean) && (Boolean) raw;
                        if (swTopicsEnabled != null) swTopicsEnabled.setChecked(topicsOn);
                        topicsLoaded = true;
                    }
                    @Override public void onCancelled(DatabaseError e) {}
                });
    }

    private void checkAdminStatus() {
        FirebaseUtils.getGroupMembersRef(groupId).child(currentUid).child("role")
                .addListenerForSingleValueEvent(new ValueEventListener() {
                    @Override
                    public void onDataChange(DataSnapshot snap) {
                        isAdmin = "admin".equals(snap.getValue(String.class));
                        if (isAdmin) {
                            labelPermissions.setVisibility(View.VISIBLE);
                            cardPermissions.setVisibility(View.VISIBLE);
                        }
                    }
                    @Override public void onCancelled(DatabaseError e) {}
                });
        // Also check admins map
        FirebaseUtils.getGroupsRef().child(groupId).child("admins").child(currentUid)
                .addListenerForSingleValueEvent(new ValueEventListener() {
                    @Override
                    public void onDataChange(DataSnapshot snap) {
                        if (Boolean.TRUE.equals(snap.getValue(Boolean.class))) {
                            isAdmin = true;
                            labelPermissions.setVisibility(View.VISIBLE);
                            cardPermissions.setVisibility(View.VISIBLE);
                            if (labelSlowMode   != null) labelSlowMode.setVisibility(View.VISIBLE);
                            if (cardSlowMode    != null) cardSlowMode.setVisibility(View.VISIBLE);
                            if (labelAnonymous  != null) labelAnonymous.setVisibility(View.VISIBLE);
                            if (cardAnonymous   != null) cardAnonymous.setVisibility(View.VISIBLE);
                            if (labelTopics     != null) labelTopics.setVisibility(View.VISIBLE);
                            if (cardTopics      != null) cardTopics.setVisibility(View.VISIBLE);
                        }
                    }
                    @Override public void onCancelled(DatabaseError e) {}
                });
    }

    // ── Slow Mode ──────────────────────────────────────────────────────────

    private void updateSlowModeStatus() {
        if (tvSlowModeStatus == null) return;
        if (currentSlowModeSecs <= 0) {
            tvSlowModeStatus.setText("Off");
        } else if (currentSlowModeSecs < 60) {
            tvSlowModeStatus.setText(currentSlowModeSecs + "s");
        } else if (currentSlowModeSecs < 3600) {
            tvSlowModeStatus.setText((currentSlowModeSecs / 60) + "m");
        } else {
            tvSlowModeStatus.setText((currentSlowModeSecs / 3600) + "h");
        }
    }

    private void showSlowModeDialog() {
        String[] labels  = {"Off", "10 seconds", "30 seconds", "1 minute",
                            "5 minutes", "15 minutes", "1 hour"};
        int[]    seconds = {0, 10, 30, 60, 300, 900, 3600};
        int current = 0;
        for (int i = 0; i < seconds.length; i++) {
            if (seconds[i] == currentSlowModeSecs) { current = i; break; }
        }
        final int[] sel = {current};
        new AlertDialog.Builder(this)
                .setTitle("Slow Mode")
                .setSingleChoiceItems(labels, current, (d, which) -> sel[0] = which)
                .setPositiveButton("Save", (d, w) -> {
                    currentSlowModeSecs = seconds[sel[0]];
                    saveGroupSettingInt("slowModeSecs", currentSlowModeSecs);
                    updateSlowModeStatus();
                    String msg = currentSlowModeSecs == 0 ? "Slow mode disabled"
                            : "Slow mode: " + labels[sel[0]];
                    postSettingsAudit("Slow mode: " + labels[sel[0]], currentSlowModeSecs == 0 ? "turned off slow mode in this group" : "set slow mode to " + labels[sel[0]] + " in this group");
                    Toast.makeText(this, msg, Toast.LENGTH_SHORT).show();
                })
                .setNegativeButton("Cancel", null)
                .show();
    }

    // ── Extra save helpers ─────────────────────────────────────────────────

    private void saveGroupSettingBool(String key, boolean value) {
        FirebaseUtils.getGroupsRef().child(groupId).child("groupSettings")
                .child(key).setValue(value);
    }

    private void saveGroupSettingInt(String key, int value) {
        FirebaseUtils.getGroupsRef().child(groupId).child("groupSettings")
                .child(key).setValue(value);
    }

    // WHATSAPP-LEVEL FIX (audit trail): a group setting change previously
    // left no trace anywhere in the group — not in the chat, not anywhere
    // an admin could review later. Every ADMIN-ONLY setting change now
    // drops a system message into the group chat (same visible pattern as
    // rename/remove-member in GroupInfoActivity) plus a structured entry
    // under groups/{groupId}/auditLog (see FirebaseUtils#getGroupAuditLogRef).
    // Callers MUST check firebaseSettingsLoaded/topicsLoaded before calling
    // this from a setOnCheckedChangeListener — see the flags' doc comment
    // for why (programmatic setChecked() during initial load fires the
    // listener too, and that isn't a real change).
    private void postSettingsAudit(String label) {
        postSettingsAudit(label, null);
    }

    /**
     * @param sentence WhatsApp-style natural phrase appended after the admin's
     *                 name (e.g. "changed this group's settings to allow only
     *                 admins to send messages"). Null falls back to the old
     *                 "changed group settings: label" wording. The structured
     *                 audit-log entry always keeps the raw {@code label}.
     */
    private void postSettingsAudit(String label, @androidx.annotation.Nullable String sentence) {
        String name = FirebaseUtils.getCurrentName();
        String who = (name != null && !name.isEmpty()) ? name : "An admin";
        String text = (sentence != null && !sentence.isEmpty())
                ? who + " " + sentence
                : who + " changed this group's settings (" + label + ")";   // v1330: natural fallback

        DatabaseReference sysRef = FirebaseUtils.getGroupMessagesRef(groupId).push();
        Map<String, Object> sys = new HashMap<>();
        sys.put("id",        sysRef.getKey());
        sys.put("senderId",  "system");
        sys.put("senderName","System");
        sys.put("text",      text);
        sys.put("type",      "system");
        sys.put("timestamp", System.currentTimeMillis());
        sysRef.setValue(sys);

        Map<String, Object> audit = new HashMap<>();
        audit.put("action",    "settings_change");
        audit.put("detail",    label);
        audit.put("byUid",     currentUid);
        audit.put("byName",    name != null ? name : "Admin");
        audit.put("timestamp", System.currentTimeMillis());
        FirebaseUtils.getGroupAuditLogRef(groupId).push().setValue(audit);
    }
}
