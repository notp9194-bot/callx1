package com.callx.app.group;

import android.app.ProgressDialog;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.Intent;
import android.net.Uri;
import android.os.Bundle;
import android.text.TextUtils;
import android.view.*;
import android.widget.*;
import androidx.activity.result.ActivityResultLauncher;
import androidx.activity.result.contract.ActivityResultContracts;
import androidx.annotation.Nullable;
import androidx.appcompat.app.AlertDialog;
import androidx.appcompat.app.AppCompatActivity;
import androidx.recyclerview.widget.*;

import com.bumptech.glide.Glide;
import com.callx.app.chat.R;
import com.callx.app.group.GroupMemberAdapter;
import com.callx.app.media.GroupSharedMediaSource;
import com.callx.app.media.MediaThumbAdapter;
import com.callx.app.media.SharedMediaItem;
import com.callx.app.db.AppDatabase;
import com.callx.app.db.entity.GroupEntity;
import com.callx.app.models.Group;
import com.callx.app.models.Message;
import com.callx.app.utils.CloudinaryUploader;
import com.callx.app.utils.FirebaseUtils;
import com.callx.app.utils.AppBgExecutor;
import com.google.android.material.appbar.AppBarLayout;
import com.google.android.material.tabs.TabLayout;
import com.google.firebase.auth.FirebaseAuth;
import com.google.firebase.database.*;

import java.text.SimpleDateFormat;
import java.util.*;
import com.callx.app.conversation.ChatActivity;

/**
 * GroupInfoActivity — Ultra-advanced comprehensive group information screen.
 *
 * Features:
 *  1. Collapsing header with group icon (admin-editable), name & description
 *  2. Quick-action bar: Video call, Audio call, Search in chat, Group settings
 *  3. Shared media gallery (Images / Videos / Files tabs) with 3-column grid
 *  4. Full member list with online status, admin badges, per-member options
 *  5. Admin controls: rename, change icon, edit description
 *  6. Add members (admin only)
 *  7. Invite link management: copy, share, reset (admin only)
 *  8. Pinned messages viewer
 *  9. Report group, Leave group, Delete group (admin only)
 * 10. Group creation metadata
 */
public class GroupInfoActivity extends AppCompatActivity {

    // Intent extras
    public static final String EXTRA_GROUP_ID   = "groupId";
    public static final String EXTRA_GROUP_NAME = "groupName";

    // Views
    private de.hdodenhof.circleimageview.CircleImageView ivGroupIcon;
    private ImageButton btnChangeIcon, btnEditName;
    private TextView tvGroupName, tvGroupDesc, tvCreatedAt;
    private TextView tvInviteLink, tvMemberCount, tvDNDStatus;
    private EditText etMemberSearch;
    private boolean creatorByField = false, creatorByRole = false;
    // Creator / admins as recorded on the group node itself — the members/{uid}/role value alone is not
    // reliable (older groups, other creation paths), so the badge also derives from these.
    private String creatorUid;
    private java.util.Set<String> adminUidSet = java.util.Collections.emptySet();
    private String memberQuery = "";
    private static final int MEMBER_SEARCH_MIN = 6; // search bar shows from this many members
    private EditText etDescEdit;
    private View cardDescEdit;
    private View btnSaveDesc;
    private RecyclerView rvMembers, rvMedia;
    private TabLayout tabMedia;
    private androidx.core.widget.NestedScrollView nestedScrollContent;

    // Admin-only views
    private View btnAddMember, btnResetLink, btnDeleteGroup;
    private View btnJoinRequests;
    private TextView tvJoinRequestsBadge;

    // State
    private String groupId, groupName;
    private String currentUid;
    private boolean isAdmin = false;
    private String currentIconUrl = null;
    /** Live invite token (groups/{id}/inviteToken); null until the group was ever reset. */
    private String inviteToken = null;
    private String inviteLink() {
        String base = com.callx.app.utils.Constants.DEEP_LINK_BASE_URL + "/join/" + groupId;
        return inviteToken != null ? base + "?t=" + inviteToken : base;
    }

    // WHATSAPP-LEVEL FIX: groupSettings/adminAddOnly was saved from
    // GroupSettingsActivity ("Only Admins Can Add Members") but never read
    // here — btnAddMember was unconditionally admin-only regardless of the
    // toggle. Default true (admin-only) until the real value loads, and for
    // groups that never set it — same restrictive behavior as before this
    // fix existed, so no existing group's permissions loosen silently.
    private boolean adminAddOnlySetting = true;
    private boolean editInfoAllMembers = false; // groupSettings/editPermission == "all"

    // Adapters
    private GroupMemberAdapter memberAdapter;
    private MediaThumbAdapter  mediaAdapter;

    private final List<GroupMemberAdapter.MemberItem> members  = new ArrayList<>();
    private GroupSharedMediaSource mediaSource;

    // Firebase listeners (for cleanup)
    private ValueEventListener groupListener, membersListener;

    // Image picker for group icon
    private ActivityResultLauncher<String> iconPicker;

    // ── Lifecycle ─────────────────────────────────────────────────────────
    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_group_info);

        groupId   = getIntent().getStringExtra(EXTRA_GROUP_ID);
        groupName = getIntent().getStringExtra(EXTRA_GROUP_NAME);

        if (groupId == null || FirebaseAuth.getInstance().getCurrentUser() == null) {
            finish();
            return;
        }
        currentUid = FirebaseUtils.getCurrentUid();

        bindViews();
        setupToolbar();
        setupMediaTabs();
        setupMembersRecycler();
        setupMediaRecycler();
        setupIconPicker();
        setupClickListeners();

        loadGroupData();      // v1142: also carries groupSettings + topicsEnabled (same snapshot) — no 2nd listener / extra read
        listenMembers();
        listenMediaMessages();
    }

    @Override
    protected void onDestroy() {
        if (groupListener  != null) FirebaseUtils.getGroupsRef().child(groupId).removeEventListener(groupListener);
        if (membersListener != null) FirebaseUtils.getGroupMembersRef(groupId).removeEventListener(membersListener);
        if (mediaSource != null) mediaSource.destroy();
        if (joinRequestsListener != null) FirebaseUtils.getGroupJoinRequestsRef(groupId).removeEventListener(joinRequestsListener);
        // FIX (avatar pipeline parity): stop the header group-icon request
        // from GroupAvatarBinder.bind() if it's still in flight.
        if (ivGroupIcon != null) com.callx.app.cache.GroupAvatarBinder.cancel(this, ivGroupIcon);
        super.onDestroy();
    }

    // ── View Binding ──────────────────────────────────────────────────────
    private void bindViews() {
        ivGroupIcon     = findViewById(R.id.iv_group_icon);
        btnChangeIcon   = findViewById(R.id.btn_change_icon);
        btnEditName     = findViewById(R.id.btn_edit_name);
        tvGroupName     = findViewById(R.id.tv_group_name);
        tvGroupDesc     = findViewById(R.id.tv_group_desc);
        tvCreatedAt     = findViewById(R.id.tv_created_at);
        tvInviteLink    = findViewById(R.id.tv_invite_link);
        tvMemberCount   = findViewById(R.id.tv_member_count);
        if (tvMemberCount != null) tvMemberCount.setText("Loading members…");
        etMemberSearch  = findViewById(R.id.et_member_search);
        if (etMemberSearch != null) {
            etMemberSearch.addTextChangedListener(new android.text.TextWatcher() {
                @Override public void beforeTextChanged(CharSequence c, int a, int b, int d) {}
                @Override public void onTextChanged(CharSequence c, int a, int b, int d) {}
                @Override public void afterTextChanged(android.text.Editable e) {
                    memberQuery = e == null ? "" : e.toString().trim();
                    sortAndUpdateMembers();
                }
            });
        }
        etDescEdit      = findViewById(R.id.et_desc_edit);
        cardDescEdit    = findViewById(R.id.card_desc_edit);
        btnSaveDesc     = findViewById(R.id.btn_save_desc);
        rvMembers       = findViewById(R.id.rv_members);
        rvMedia         = findViewById(R.id.rv_media);
        nestedScrollContent = findViewById(R.id.nested_scroll_content);
        tabMedia        = findViewById(R.id.tab_media);
        btnAddMember    = findViewById(R.id.btn_add_member);
        btnResetLink    = findViewById(R.id.btn_reset_link);
        btnDeleteGroup  = findViewById(R.id.btn_delete_group);
        btnJoinRequests     = findViewById(R.id.btn_join_requests);
        tvJoinRequestsBadge = findViewById(R.id.tv_join_requests_badge);
    }

    // ── Toolbar ───────────────────────────────────────────────────────────
    private void setupToolbar() {
        androidx.appcompat.widget.Toolbar toolbar = findViewById(R.id.toolbar);
        setSupportActionBar(toolbar);
        if (getSupportActionBar() != null)
            getSupportActionBar().setDisplayHomeAsUpEnabled(true);
        toolbar.setNavigationOnClickListener(v -> finish());

        // Collapse behaviour — show/hide title
        AppBarLayout appBar = findViewById(R.id.appbar);
        appBar.addOnOffsetChangedListener((abl, offset) -> {
            float ratio = Math.abs(offset) / (float) abl.getTotalScrollRange();
            boolean collapsed = ratio > 0.85f;
            if (getSupportActionBar() != null)
                getSupportActionBar().setTitle(collapsed ? groupName : "");
        });
    }

    // ── Media Tabs ────────────────────────────────────────────────────────
    private void setupMediaTabs() {
        tabMedia.addTab(tabMedia.newTab().setText("Photos"));
        tabMedia.addTab(tabMedia.newTab().setText("Videos"));
        tabMedia.addTab(tabMedia.newTab().setText("Files"));
        tabMedia.addOnTabSelectedListener(new TabLayout.OnTabSelectedListener() {
            @Override public void onTabSelected(TabLayout.Tab tab) { if (mediaSource != null) mediaSource.setTab(tab.getPosition()); }
            @Override public void onTabUnselected(TabLayout.Tab tab) {}
            @Override public void onTabReselected(TabLayout.Tab tab) {}
        });
    }

    // ── RecyclerViews ─────────────────────────────────────────────────────
    private void setupMembersRecycler() {
        memberAdapter = new GroupMemberAdapter(members, currentUid, (uid, action) -> {
            handleMemberAction(uid, action);
        });
        rvMembers.setLayoutManager(new LinearLayoutManager(this));
        // rvMembers is a plain vertical member list — same fit as comments.
        // rvMedia (below) is a grid and is deliberately left untouched.
        com.callx.app.utils.RecyclerViewFrictionTuner.applyReducedFriction(rvMembers);
        rvMembers.setNestedScrollingEnabled(false);
        rvMembers.setAdapter(memberAdapter);
        setupMembersAvatarPrefetch();
    }

    /**
     * v3 (velocity-based avatar prefetch): rvMembers has nested scrolling
     * disabled and lives inside {@code nestedScrollContent} (see
     * activity_group_info.xml) — the actual scroll events land on the
     * NestedScrollView, never on rvMembers itself, so
     * RecyclerView.OnScrollListener (what ChatsFragment/FollowersListActivity
     * use) would never fire here. This tracks the NestedScrollView's own
     * scroll-change deltas instead, translates the scroll position into
     * "which member row just became newly visible" using each row's
     * measured height, and forwards both into
     * GroupMemberAdapter#prefetchAvatarsFrom — same velocity thresholds and
     * DiskCacheStrategy.DATA-only depth as every other avatar list (see
     * ChatAvatarBinder#prefetch).
     */
    private void setupMembersAvatarPrefetch() {
        if (nestedScrollContent == null) return;
        nestedScrollContent.setOnScrollChangeListener(
                new androidx.core.widget.NestedScrollView.OnScrollChangeListener() {
            private long lastTimeMs = 0L;

            @Override
            public void onScrollChange(androidx.core.widget.NestedScrollView sv, int scrollX, int scrollY,
                                        int oldScrollX, int oldScrollY) {
                if (memberAdapter == null || rvMembers.getChildCount() == 0 || members.isEmpty()) return;

                int dy = scrollY - oldScrollY;
                long now = android.os.SystemClock.elapsedRealtime();
                long dt = lastTimeMs == 0L ? 0L : (now - lastTimeMs);
                float velocity = (dt > 0) ? Math.abs(dy) / (float) dt : 0f;
                lastTimeMs = now;
                if (dy <= 0) return; // only look ahead while scrolling down toward more members

                int rowHeight = rvMembers.getChildAt(0).getHeight();
                if (rowHeight <= 0) return;

                // rvMembers' absolute top within the NestedScrollView's scrollable
                // content — walked via screen coordinates since rvMembers can sit
                // arbitrarily deep under nestedScrollContent's single direct child.
                int[] rvLoc = new int[2];
                int[] svLoc = new int[2];
                rvMembers.getLocationOnScreen(rvLoc);
                sv.getLocationOnScreen(svLoc);
                int rvTopAbsolute = (rvLoc[1] - svLoc[1]) + scrollY;

                int firstVisibleRow = Math.max(0, (scrollY - rvTopAbsolute) / rowHeight);
                int visibleRowSpan = (sv.getHeight() / rowHeight) + 1;
                int fromIndex = firstVisibleRow + visibleRowSpan;

                memberAdapter.prefetchAvatarsFrom(GroupInfoActivity.this, fromIndex, velocity);
            }
        });
    }

    private static final int MEDIA_PREVIEW_MAX = 6; // 2 rows of 3 in the info screen

    private void setupMediaRecycler() {
        mediaAdapter = new MediaThumbAdapter(MEDIA_PREVIEW_MAX, this::openSharedMedia);
        GridLayoutManager glm = new GridLayoutManager(this, 3);
        rvMedia.setLayoutManager(glm);
        rvMedia.setNestedScrollingEnabled(false);
        rvMedia.setItemAnimator(null);
        rvMedia.setAdapter(mediaAdapter);
    }

    /** Swipe-gallery viewer (see GroupMediaOpener). */
    private void openSharedMedia(SharedMediaItem item) {
        com.callx.app.media.GroupMediaOpener.open(this, groupId, item);
    }

    // ── Icon Picker ───────────────────────────────────────────────────────
    private void setupIconPicker() {
        iconPicker = registerForActivityResult(
                new ActivityResultContracts.GetContent(),
                uri -> {
                    if (uri != null) uploadGroupIcon(uri);
                });
    }

    // ── Click Listeners ───────────────────────────────────────────────────
    private void setupClickListeners() {
        // Change icon (admin)
        btnChangeIcon.setOnClickListener(v -> iconPicker.launch("image/*"));

        // Edit name (admin)
        btnEditName.setOnClickListener(v -> showRenameDialog());

        // Save description
        btnSaveDesc.setOnClickListener(v -> saveDescription());

        // Quick actions
        findViewById(R.id.btn_quick_video).setOnClickListener(v -> startGroupCall(true));

        findViewById(R.id.btn_quick_audio).setOnClickListener(v -> startGroupCall(false));

        findViewById(R.id.btn_quick_search).setOnClickListener(v -> {
            Intent i = new Intent().setClassName(this, "com.callx.app.activities.SearchActivity");
            i.putExtra("groupId", groupId);
            startActivity(i);
        });

        findViewById(R.id.btn_quick_settings).setOnClickListener(v -> {
            Intent i = new Intent(this, GroupSettingsActivity.class);
            i.putExtra(GroupSettingsActivity.EXTRA_GROUP_ID,   groupId);
            i.putExtra(GroupSettingsActivity.EXTRA_GROUP_NAME, groupName);
            startActivity(i);
        });

        // Topics button (shown conditionally when topicsEnabled = true in group)
        View btnTopics = findViewById(R.id.btn_topics);
        if (btnTopics != null) {
            btnTopics.setOnClickListener(v -> {
                Intent i = new Intent(this, GroupTopicsActivity.class);
                i.putExtra(GroupTopicsActivity.EXTRA_GROUP_ID,   groupId);
                i.putExtra(GroupTopicsActivity.EXTRA_GROUP_NAME, groupName);
                startActivity(i);
            });
        }

        // Add member
        btnAddMember.setOnClickListener(v -> showAddMemberDialog());

        // v1142: Topics button visibility now comes from the groups/{id} snapshot loadGroupData() already listens to
        // (topicsEnabled) — the separate one-shot read here is gone.

        // Invite link — copy
        findViewById(R.id.btn_copy_link).setOnClickListener(v -> {
            String link = inviteLink();
            ClipboardManager cm = (ClipboardManager) getSystemService(CLIPBOARD_SERVICE);
            if (cm != null) cm.setPrimaryClip(ClipData.newPlainText("Invite Link", link));
            Toast.makeText(this, "Link copied!", Toast.LENGTH_SHORT).show();
        });

        // Share invite link
        findViewById(R.id.btn_share_link).setOnClickListener(v -> shareInviteLink());

        // Reset invite link (admin)
        btnResetLink.setOnClickListener(v -> showResetLinkConfirm());

        // Join requests (admin) — approve/reject pending groups/{id}/joinRequests
        if (btnJoinRequests != null) {
            btnJoinRequests.setOnClickListener(v -> showJoinRequestsSheet());
        }

        // Show QR code for invite link
        findViewById(R.id.btn_show_qr).setOnClickListener(v -> showGroupQrDialog());

        // View all media
        findViewById(R.id.tv_view_all_media).setOnClickListener(v -> {
            Intent i = new Intent(this, GroupMediaViewerActivity.class);
            i.putExtra("groupId", groupId);
            i.putExtra("groupName", groupName);
            startActivity(i);
        });

        // Report group
        findViewById(R.id.btn_report_group).setOnClickListener(v -> showReportDialog());

        // Leave group
        findViewById(R.id.btn_leave_group).setOnClickListener(v -> confirmLeaveGroup());

        // Delete group (admin only)
        btnDeleteGroup.setOnClickListener(v -> confirmDeleteGroup());
    }

    // ── Firebase: Load group data ─────────────────────────────────────────
    private void loadGroupData() {
        // v18 IMPROVEMENT 3: Room se pehle load karo — offline blank screen fix
        AppBgExecutor.execute(() -> {
            AppDatabase db = AppDatabase.getInstance(getApplicationContext());
            GroupEntity cached = db.groupDao().getGroup(groupId);
            if (cached != null) {
                runOnUiThread(() -> {
                    groupName = cached.name != null ? cached.name : "Group";
                    tvGroupName.setText(groupName);
                    if (cached.description != null && !cached.description.isEmpty()) {
                        tvGroupDesc.setText(cached.description);
                        tvGroupDesc.setVisibility(View.VISIBLE);
                        etDescEdit.setText(cached.description);
                    } else {
                        tvGroupDesc.setText("Tap to add description");
                        tvGroupDesc.setVisibility(View.VISIBLE);
                    }
                    currentIconUrl = cached.iconUrl;
                    if (currentIconUrl != null && !currentIconUrl.isEmpty()) {
                        lastBoundIconUrl = currentIconUrl;
                        // FIX (avatar pipeline parity): was a flat
                        // .override(720, 720) — see GroupAvatarBinder class doc.
                        com.callx.app.cache.GroupAvatarBinder.bind(GroupInfoActivity.this, ivGroupIcon,
                                currentIconUrl, com.callx.app.cache.GroupAvatarBinder.TIER_HEADER, R.drawable.ic_group);
                    }
                    tvInviteLink.setText(inviteLink());
                });
            }
        });

        groupListener = new ValueEventListener() {
            @Override
            public void onDataChange(DataSnapshot snap) {
                // v1142 PERF: groups/{id} also carries memberPresence (Cloud-Function mirror of every member's
                // online/lastSeen/photo), the per-member unread map, members, auditLog ... — any of those writes
                // used to re-run Group.fromSnapshot (reflection), re-set every TextView + the description EditText
                // (clobbering an admin's typing), re-bind the header icon and get+insert the Room row. Now: read just
                // the handful of keys this screen shows, bail out on an unchanged signature, hit Room only when
                // name/description/icon really changed.
                if (!snap.exists()) return;
                final String gName      = strOf(snap.child("name"));
                final String gDesc      = strOf(snap.child("description"));
                final String gIcon      = strOf(snap.child("iconUrl"));
                final String gAdminUid  = strOf(snap.child("adminUid"));
                final String gCreatedBy = strOf(snap.child("createdBy"));
                final Object rawCreated = snap.child("createdAt").getValue();
                final Long gCreatedAt   = rawCreated instanceof Number ? ((Number) rawCreated).longValue() : null;
                final String tk         = strOf(snap.child("inviteToken"));
                final java.util.Set<String> adm = new java.util.HashSet<>();   // Boolean-valued entries only, like the old bean map
                final DataSnapshot admSnap = snap.child("admins");
                if (admSnap.hasChildren()) {
                    for (DataSnapshot c : admSnap.getChildren()) {
                        if (c.getKey() != null && !c.hasChildren() && c.getValue() instanceof Boolean) adm.add(c.getKey());
                    }
                }
                final DataSnapshot gs   = snap.child("groupSettings");
                final String gsAddOnly  = strOf(gs.child("adminAddOnly"));
                final String gsEdit     = strOf(gs.child("editPermission"));
                final Object rawTopics  = snap.child("topicsEnabled").getValue();
                final boolean topics    = (rawTopics instanceof Boolean) && (Boolean) rawTopics;

                final String idSig = gName + '\u0001' + gDesc + '\u0001' + gIcon;
                final String sig = idSig + '\u0001' + gCreatedAt + '\u0001' + tk + '\u0001' + gAdminUid + '\u0001'
                        + gCreatedBy + '\u0001' + new java.util.TreeSet<>(adm) + '\u0001' + gsAddOnly + '\u0001' + gsEdit + '\u0001' + topics;
                if (sig.equals(lastGroupSig)) return;
                final boolean identityChanged = !idSig.equals(lastGroupIdSig);
                lastGroupSig = sig;
                lastGroupIdSig = idSig;

                if (identityChanged) {
                    groupName = gName != null ? gName : "Group";
                    tvGroupName.setText(groupName);
                    if (gDesc != null && !gDesc.isEmpty()) {
                        tvGroupDesc.setText(gDesc);
                        tvGroupDesc.setVisibility(View.VISIBLE);
                        etDescEdit.setText(gDesc);
                    } else {
                        tvGroupDesc.setText("Tap to add description");
                        tvGroupDesc.setVisibility(View.VISIBLE);
                        etDescEdit.setText("");
                    }
                }

                if (gCreatedAt != null) {
                    SimpleDateFormat sdf = new SimpleDateFormat("dd MMM yyyy", Locale.getDefault());
                    tvCreatedAt.setText("Created " + sdf.format(new Date(gCreatedAt)));
                }

                // Load group icon — only when the url really changed (FIX (avatar pipeline parity): see GroupAvatarBinder).
                currentIconUrl = gIcon;
                if (gIcon != null && !gIcon.isEmpty() && !gIcon.equals(lastBoundIconUrl)) {
                    lastBoundIconUrl = gIcon;
                    com.callx.app.cache.GroupAvatarBinder.bind(GroupInfoActivity.this, ivGroupIcon,
                            gIcon, com.callx.app.cache.GroupAvatarBinder.TIER_HEADER, R.drawable.ic_group);
                }

                // Invite link — v1113: pick the live token off the snapshot we already have,
                // so Copy/Share/QR always carry ?t= after a reset.
                inviteToken = (tk == null || tk.isEmpty()) ? null : tk;
                tvInviteLink.setText(inviteLink());

                // v1142: groupSettings + topicsEnabled come from this same snapshot (were a 2nd listener + a 3rd read).
                // Stored as "1"/"0" strings — see GroupSettingsActivity#saveGroupSetting.
                adminAddOnlySetting = !"0".equals(gsAddOnly);
                editInfoAllMembers = "all".equals(gsEdit);
                View btnTopicsView = findViewById(R.id.btn_topics);
                if (btnTopicsView != null) btnTopicsView.setVisibility(topics ? View.VISIBLE : View.GONE);

                // Check if current user is admin
                boolean adminByMap  = currentUid != null && adm.contains(currentUid);
                boolean adminByField = currentUid.equals(gAdminUid);
                creatorByField = adminByField;
                refreshCreatorFlag();
                final String cu = (gCreatedBy != null && !gCreatedBy.isEmpty()) ? gCreatedBy : gAdminUid;
                if (!java.util.Objects.equals(cu, creatorUid) || !adm.equals(adminUidSet)) {
                    creatorUid = cu;
                    adminUidSet = adm;
                    if (membersLoaded && memberAdapter != null) sortAndUpdateMembers();   // badge appears without waiting for a member change
                }
                setAdminMode(adminByMap || adminByField);

                // v18 IMPROVEMENT 3: Room mein update karo for next offline visit (only when it changed)
                if (identityChanged) {
                    AppBgExecutor.execute(() -> {
                        AppDatabase db = AppDatabase.getInstance(getApplicationContext());
                        GroupEntity entity = db.groupDao().getGroup(groupId);
                        if (entity == null) entity = new GroupEntity();
                        entity.id          = groupId;
                        entity.name        = gName;
                        entity.description = gDesc;
                        entity.iconUrl     = gIcon;
                        entity.syncedAt    = System.currentTimeMillis();
                        db.groupDao().insertGroup(entity);
                    });
                }
            }

            @Override
            public void onCancelled(DatabaseError e) {}
        };
        FirebaseUtils.getGroupsRef().child(groupId).addValueEventListener(groupListener);
    }

    // v1142: last applied group snapshot signatures (full / name+desc+icon) and the icon url last handed to the binder.
    private String lastGroupSig, lastGroupIdSig, lastBoundIconUrl;

    private static String strOf(DataSnapshot s) {
        Object v = s.getValue();
        return v instanceof String ? (String) v : null;
    }

    private void refreshCreatorFlag() {
        if (memberAdapter != null) memberAdapter.setIsCreator(creatorByField || creatorByRole);
    }

    private boolean isCreatorNow() { return creatorByField || creatorByRole; }

    private String roleOf(String uid) {
        for (GroupMemberAdapter.MemberItem m : members)
            if (uid != null && uid.equals(m.uid)) return m.role;
        return null;
    }

    private void setAdminMode(boolean admin) {
        isAdmin = admin;
        refreshEditInfoVisibility();
        refreshAddMemberVisibility();
        btnResetLink.setVisibility(admin ? View.VISIBLE : View.GONE);
        btnDeleteGroup.setVisibility(admin ? View.VISIBLE : View.GONE);
        if (btnJoinRequests != null) btnJoinRequests.setVisibility(admin ? View.VISIBLE : View.GONE);
        if (memberAdapter != null) memberAdapter.setIsAdmin(admin);

        // Firebase rules only grant read on groups/{id}/joinRequests to an
        // admin — only attach the count listener once we're sure we are
        // one, and only once (setAdminMode can be called again on every
        // group snapshot update).
        if (admin && !joinRequestsListenerAttached) {
            joinRequestsListenerAttached = true;
            listenJoinRequestsCount();
        } else if (!admin && joinRequestsListenerAttached) {
            joinRequestsListenerAttached = false;
            if (joinRequestsListener != null) {
                FirebaseUtils.getGroupJoinRequestsRef(groupId).removeEventListener(joinRequestsListener);
                joinRequestsListener = null;
            }
            if (tvJoinRequestsBadge != null) tvJoinRequestsBadge.setVisibility(View.GONE);
        }
    }

    // ── Join requests (admin) ────────────────────────────────────────────
    private boolean joinRequestsListenerAttached = false;
    private ValueEventListener joinRequestsListener;

    private void listenJoinRequestsCount() {
        joinRequestsListener = new ValueEventListener() {
            @Override public void onDataChange(DataSnapshot snap) {
                long count = snap.getChildrenCount();
                if (tvJoinRequestsBadge == null) return;
                if (count > 0) {
                    tvJoinRequestsBadge.setText(count > 99 ? "99+" : String.valueOf(count));
                    tvJoinRequestsBadge.setVisibility(View.VISIBLE);
                } else {
                    tvJoinRequestsBadge.setVisibility(View.GONE);
                }
            }
            @Override public void onCancelled(DatabaseError e) {}
        };
        FirebaseUtils.getGroupJoinRequestsRef(groupId).addValueEventListener(joinRequestsListener);
    }

    private void showJoinRequestsSheet() {
        JoinRequestsBottomSheet sheet = JoinRequestsBottomSheet.newInstance(groupId, groupName);
        sheet.show(getSupportFragmentManager(), JoinRequestsBottomSheet.TAG);
    }

    /**
     * WHATSAPP-LEVEL FIX: "Add Member" is visible when the current user is
     * an admin, OR when the group's "Only Admins Can Add Members" toggle is
     * off (groupSettings/adminAddOnly == "0"). Safe to call repeatedly —
     * setAdminMode() and the group snapshot (groupSettings) resolve independently/async,
     * so both call this to converge on the right state.
     */
    private void refreshEditInfoVisibility() {
        boolean can = isAdmin || editInfoAllMembers;
        if (btnChangeIcon != null) btnChangeIcon.setVisibility(can ? View.VISIBLE : View.GONE);
        if (btnEditName != null)   btnEditName.setVisibility(can ? View.VISIBLE : View.GONE);
        if (cardDescEdit != null)  cardDescEdit.setVisibility(can ? View.VISIBLE : View.GONE);
    }

    private void refreshAddMemberVisibility() {
        if (btnAddMember == null) return;
        boolean canAdd = isAdmin || !adminAddOnlySetting;
        btnAddMember.setVisibility(canAdd ? View.VISIBLE : View.GONE);
    }

    // ── Firebase: Members listener ────────────────────────────────────────
    // PERF FIX (N² thrashing): the old version fired one addListenerForSingleValueEvent
    // per member, and on EACH of those N async completions did
    // members.removeIf() (O(N) scan) + sortAndUpdateMembers() (O(N log N)
    // sort + full notifyDataSetChanged() rebind of every visible row,
    // avatar re-decode included) — an M-member group did O(M^2 log M) work
    // and Glide re-decoded every visible avatar M times over. Root cause
    // was structural, not the adapter: incremental "update the shared list
    // and rebind everything" on every one of N parallel async completions.
    // Fixed the same way FollowConnectionsActivity/ReelCommentsAdapter
    // batch their loads: buffer all N results, then do exactly ONE sort +
    // ONE submitList() (diffed off the main thread by AsyncListDiffer —
    // see GroupMemberAdapter v4) after the LAST fetch lands.
    private int membersLoadToken = 0;
    // false until the first member batch lands, so the header shows "Loading members…"
    // instead of a misleading "0 members" while per-user fetches are in flight.
    private boolean membersLoaded = false;

    private void listenMembers() {
        GroupMemberProfiles.init(getApplicationContext());   // persisted profiles -> no users/{uid} read per member per open

        // 1) Instant first paint from Room (group_members) — no network, no "Loading members…" wait.
        AppBgExecutor.execute(() -> {
            try {
                List<com.callx.app.db.entity.GroupMemberEntity> cached = AppDatabase
                        .getInstance(getApplicationContext()).groupMemberDao().getMembersSync(groupId);
                if (cached == null || cached.isEmpty()) return;
                final List<GroupMemberAdapter.MemberItem> items = new ArrayList<>(cached.size());
                for (com.callx.app.db.entity.GroupMemberEntity e : cached) {
                    GroupMemberProfiles.P p = GroupMemberProfiles.get(e.uid);
                    String photo = p != null && p.photo != null ? p.photo : e.photoUrl;
                    String thumb = p != null && p.thumb != null ? p.thumb : e.thumbUrl;
                    items.add(new GroupMemberAdapter.MemberItem(e.uid,
                            e.name != null ? e.name : "Member", e.role != null ? e.role : "member",
                            photo, thumb, false, e.lastSeen, p != null ? p.avatarVersion : 0L));
                }
                runOnUiThread(() -> {
                    if (isFinishing() || isDestroyed() || membersLoaded) return; // live data already won
                    members.clear();
                    members.addAll(items);
                    membersLoaded = true;
                    sortAndUpdateMembers();
                });
            } catch (Throwable ignored) {}
        });

        membersListener = new ValueEventListener() {
            @Override
            public void onDataChange(DataSnapshot snap) {
                final int token = ++membersLoadToken; // invalidates any still in-flight prior batch
                long onlineMs = com.callx.app.utils.Constants.ONLINE_WINDOW_MS;
                long now = System.currentTimeMillis();

                final List<String> memberUids = new ArrayList<>();
                for (DataSnapshot c : snap.getChildren()) {
                    memberUids.add(c.getKey());
                }

                if (memberUids.isEmpty()) {
                    members.clear();
                    membersLoaded = true;
                    sortAndUpdateMembers();
                    persistMembersToRoom();
                    return;
                }

                // name/role/lastSeen are already local (part of this same snapshot).
                final Map<String, GroupMemberAdapter.MemberItem> basics = new HashMap<>();
                for (String uid : memberUids) {
                    DataSnapshot memberSnap = snap.child(uid);
                    String name     = memberSnap.child("name").getValue(String.class);
                    String role     = memberSnap.child("role").getValue(String.class);
                    Long   lastSeen = memberSnap.child("lastSeen").getValue(Long.class);
                    boolean online  = lastSeen != null && (now - lastSeen) < onlineMs;
                    basics.put(uid, new GroupMemberAdapter.MemberItem(
                            uid, name != null ? name : "Member", role != null ? role : "member",
                            null, null, online, lastSeen, 0L));
                }

                // 2) Paint NOW with whatever profiles are cached (persisted, 6h freshness) — don't wait
                //    for N users/{uid} reads like the old code did.
                applyMembers(memberUids, basics);

                // 3) Fetch only the uids that are missing/stale (parallel), then repaint once.
                boolean anyStale = false;
                for (String uid : memberUids) {
                    if (!GroupMemberProfiles.isFresh(GroupMemberProfiles.get(uid))) { anyStale = true; break; }
                }
                if (anyStale) {
                    GroupMemberProfiles.resolve(getApplicationContext(), memberUids, () -> {
                        if (token != membersLoadToken || isFinishing() || isDestroyed()) return;
                        applyMembers(memberUids, basics);
                    });
                }
            }

            @Override
            public void onCancelled(DatabaseError e) {}
        };
        FirebaseUtils.getGroupMembersRef(groupId).addValueEventListener(membersListener);
    }

    /** Builds the member list from the live basics + cached profiles, paints, and writes through to Room. */
    private void applyMembers(List<String> uids, Map<String, GroupMemberAdapter.MemberItem> basics) {
        members.clear();
        for (String uid : uids) {
            GroupMemberAdapter.MemberItem b = basics.get(uid);
            if (b == null) continue;
            GroupMemberProfiles.P p = GroupMemberProfiles.get(uid);
            if (p != null && (p.photo != null || p.thumb != null || p.avatarVersion != 0L)) {
                members.add(new GroupMemberAdapter.MemberItem(uid, b.name, b.role,
                        p.photo, p.thumb, b.online, b.lastSeen, p.avatarVersion));
            } else {
                members.add(b);
            }
        }
        membersLoaded = true;
        sortAndUpdateMembers();
        persistMembersToRoom();
    }

    /** Write-through of the resolved list to Room's group_members so the next open paints instantly. */
    private String lastPersistSig;

    private void persistMembersToRoom() {
        // v1142: lastSeen / online ticks re-fire the members listener far more often than anything Room stores
        // (presence is never trusted from cache) — don't delete+reinsert the whole group_members set for them.
        final StringBuilder psig = new StringBuilder(members.size() * 48);
        for (GroupMemberAdapter.MemberItem m : members) {
            psig.append(m.uid).append('\u0001').append(m.name).append('\u0001').append(m.role).append('\u0001')
                    .append(m.photoUrl).append('\u0001').append(m.thumbUrl).append('\u0002');
        }
        final String persistSig = psig.toString();
        if (persistSig.equals(lastPersistSig)) return;
        lastPersistSig = persistSig;
        final List<GroupMemberAdapter.MemberItem> snapshot = new ArrayList<>(members);
        final String gid = groupId;
        AppBgExecutor.execute(() -> {
            try {
                final AppDatabase db = AppDatabase.getInstance(getApplicationContext());
                final List<com.callx.app.db.entity.GroupMemberEntity> rows = new ArrayList<>(snapshot.size());
                for (GroupMemberAdapter.MemberItem m : snapshot) {
                    if (m.uid == null) continue;
                    com.callx.app.db.entity.GroupMemberEntity e = new com.callx.app.db.entity.GroupMemberEntity();
                    e.groupId = gid; e.uid = m.uid; e.name = m.name; e.role = m.role;
                    e.photoUrl = m.photoUrl; e.thumbUrl = m.thumbUrl;
                    e.online = false;               // presence is never trusted from cache
                    e.lastSeen = m.lastSeen;
                    rows.add(e);
                }
                db.runInTransaction(() -> {
                    db.groupMemberDao().deleteMembersForGroup(gid);
                    db.groupMemberDao().insertMembers(rows);
                });
            } catch (Throwable ignored) {}
        });
    }

    private void sortAndUpdateMembers() {
        // Creator / admin badge: members/{uid}/role first, group.createdBy|adminUid / group.admins as fallback.
        for (int i = 0; i < members.size(); i++) {
            final GroupMemberAdapter.MemberItem m = members.get(i);
            String role = m.role;
            if (m.uid != null && m.uid.equals(creatorUid)) role = "creator";
            else if (m.uid != null && adminUidSet.contains(m.uid) && !"creator".equals(role)) role = "admin";
            if (role != null && !role.equals(m.role)) {
                members.set(i, new GroupMemberAdapter.MemberItem(m.uid, m.name, role, m.photoUrl,
                        m.thumbUrl, m.online, m.lastSeen, m.avatarVersion));
            }
        }
        // Order: You, creator, admins, online members, then everyone else (by name).
        members.sort((a, b) -> {
            int ra = memberRank(a), rb = memberRank(b);
            if (ra != rb) return ra - rb;
            String na = a.name != null ? a.name : "", nb = b.name != null ? b.name : "";
            return na.compareToIgnoreCase(nb);
        });

        creatorByRole = "creator".equals(roleOf(currentUid));
        refreshCreatorFlag();

        // Search bar only for bigger groups (or while a query is active)
        if (etMemberSearch != null) {
            boolean show = members.size() >= MEMBER_SEARCH_MIN || !memberQuery.isEmpty();
            etMemberSearch.setVisibility(show ? View.VISIBLE : View.GONE);
        }

        List<GroupMemberAdapter.MemberItem> shown = members;
        if (!membersLoaded) {
            tvMemberCount.setText("Loading members…");
        } else if (members.isEmpty()) {
            tvMemberCount.setText("No members");
        } else if (!memberQuery.isEmpty()) {
            String q = memberQuery.toLowerCase(Locale.getDefault());
            shown = new ArrayList<>();
            for (GroupMemberAdapter.MemberItem m : members) {
                if (m.name != null && m.name.toLowerCase(Locale.getDefault()).contains(q)) shown.add(m);
            }
            tvMemberCount.setText(shown.isEmpty()
                    ? "No members found"
                    : shown.size() + " of " + members.size() + " members");
        } else {
            tvMemberCount.setText(members.size() + " member" + (members.size() == 1 ? "" : "s"));
        }
        // AsyncListDiffer diffs old vs new off the main thread — one call
        // for the whole batch, instead of one notifyDataSetChanged() per
        // member (see listenMembers()'s doc above).
        memberAdapter.submitList(shown);
    }

    /** 0 = me, 1 = creator, 2 = admin, 3 = online member, 4 = other member. */
    private int memberRank(GroupMemberAdapter.MemberItem m) {
        if (currentUid != null && currentUid.equals(m.uid)) return 0;
        if ("creator".equals(m.role)) return 1;
        if ("admin".equals(m.role))   return 2;
        return m.online ? 3 : 4;
    }

    // ── Shared media (Room-first, one-shot Firebase reconcile) ────────────
    // Deleted / delete-for-me / view-once media are excluded — see GroupSharedMediaSource.
    private void listenMediaMessages() {
        mediaSource = new GroupSharedMediaSource(this, this, groupId, MEDIA_PREVIEW_MAX, items -> {
            if (mediaAdapter == null) return;
            mediaAdapter.submit(items);
            rvMedia.setVisibility(items.isEmpty() ? View.GONE : View.VISIBLE);
        });
        mediaSource.setTab(GroupSharedMediaSource.TAB_PHOTOS);
    }

    // ── Member action handler ─────────────────────────────────────────────
    private void handleMemberAction(String uid, String action) {
        if (!isAdmin && !"view_profile".equals(action) && !"message".equals(action)) {
            Toast.makeText(this, "Admin permissions required", Toast.LENGTH_SHORT).show();
            return;
        }
        // Admin-vs-admin rule: only the creator can revoke/remove an admin; nobody touches the creator.
        if ("make_admin".equals(action) || "revoke_admin".equals(action) || "remove".equals(action)) {
            String targetRole = roleOf(uid);
            if ("creator".equals(targetRole)) {
                Toast.makeText(this, "The group creator can't be changed", Toast.LENGTH_SHORT).show();
                return;
            }
            if ("admin".equals(targetRole) && !isCreatorNow()) {
                Toast.makeText(this, "Only the group creator can manage admins", Toast.LENGTH_SHORT).show();
                return;
            }
        }
        switch (action) {
            case "view_profile":
                openMemberProfile(uid);
                break;
            case "make_admin":
                setMemberRole(uid, "admin");
                break;
            case "revoke_admin":
                setMemberRole(uid, "member");
                break;
            case "remove":
                confirmRemoveMember(uid);
                break;
            case "message":
                openDirectChat(uid);
                break;
        }
    }

    private void openMemberProfile(String uid) {
        for (GroupMemberAdapter.MemberItem m : members) {
            if (uid.equals(m.uid)) {
                try {
                    Intent i;
                    if (uid.equals(currentUid)) {
                        // Own row -> own profile screen (edit profile)
                        i = new Intent().setClassName(this, "com.callx.app.activities.ProfileActivity");
                    } else {
                        i = new Intent().setClassName(this, "com.callx.app.activities.UserProfileActivity");
                        i.putExtra("uid",   m.uid);
                        i.putExtra("name",  m.name  != null ? m.name  : "");
                        i.putExtra("photo", m.photoUrl != null ? m.photoUrl : "");
                    }
                    startActivity(i);
                } catch (Exception e) {
                    Toast.makeText(this, "Profile unavailable", Toast.LENGTH_SHORT).show();
                }
                return;
            }
        }
    }

    private void openDirectChat(String uid) {
        for (GroupMemberAdapter.MemberItem m : members) {
            if (uid.equals(m.uid)) {
                Intent i = new Intent(this, ChatActivity.class);
                i.putExtra("partnerUid",   m.uid);
                i.putExtra("partnerName",  m.name);
                i.putExtra("partnerPhoto", m.photoUrl != null ? m.photoUrl : "");
                i.putExtra("partnerThumb", "");
                startActivity(i);
                return;
            }
        }
    }

    /** v1330: current user's display name for system rows; never "null". */
    private static String actorName() {
        String n = FirebaseUtils.getCurrentName();
        return (n != null && !n.trim().isEmpty()) ? n : "Someone";
    }

    /**
     * v1330: runs {@code then} with a real member name. Uses the already-loaded list first (no network); only when the
     * uid isn't there (list still loading / stale) does it do ONE cheap users/{uid}/name read, instead of posting
     * the generic "Member is now an admin".
     */
    /** minSdk 23: java.util.function.Consumer is API 24+, so a tiny local callback instead. */
    private interface NameCallback { void onName(String name); }

    private void withMemberName(String uid, @Nullable String known, NameCallback then) {
        if (known != null && !known.trim().isEmpty()) { then.onName(known); return; }
        FirebaseUtils.getUserRef(uid).child("name").addListenerForSingleValueEvent(new ValueEventListener() {
            @Override public void onDataChange(@androidx.annotation.NonNull DataSnapshot snap) {
                String n = snap.getValue(String.class);
                then.onName(n != null && !n.trim().isEmpty() ? n : "A member");
            }
            @Override public void onCancelled(@androidx.annotation.NonNull DatabaseError e) { then.onName("A member"); }
        });
    }

    private void setMemberRole(String uid, String role) {
        String name = null;
        for (GroupMemberAdapter.MemberItem m : members)
            if (uid.equals(m.uid)) { name = m.name; break; }

        FirebaseUtils.getGroupMembersRef(groupId).child(uid).child("role").setValue(role);
        final boolean promote = "admin".equals(role);
        if (promote) {
            FirebaseUtils.getGroupsRef().child(groupId).child("admins").child(uid).setValue(true);
            Toast.makeText(this, "Made admin", Toast.LENGTH_SHORT).show();
        } else {
            FirebaseUtils.getGroupsRef().child(groupId).child("admins").child(uid).removeValue();
            Toast.makeText(this, "Admin revoked", Toast.LENGTH_SHORT).show();
        }
        final String evPhoto = memberPhoto(uid);   // v1331: avatar on the admin chip too
        withMemberName(uid, name, n -> {
            postSystemMessage(n + (promote ? " is now an admin" : " is no longer an admin"), uid, evPhoto);
            postAuditLog(promote ? "promote_admin" : "revoke_admin", n);
        });
    }

    /** v1331: photo of a current member for the event-chip avatar (null when unknown). */
    @Nullable private String memberPhoto(String uid) {
        for (GroupMemberAdapter.MemberItem m : members) {
            if (uid.equals(m.uid)) {
                return (m.photoUrl != null && !m.photoUrl.isEmpty()) ? m.photoUrl : m.thumbUrl;
            }
        }
        return null;
    }

    private void confirmRemoveMember(String uid) {
        String name = "Member";
        for (GroupMemberAdapter.MemberItem m : members)
            if (uid.equals(m.uid)) { name = m.name; break; }
        final String finalName = name;
        final String evPhoto = memberPhoto(uid);   // v1331: grab before the member row disappears
        com.callx.app.utils.AlertDialogStyler.showReusableConfirm(this,
                "group_info_remove_member", com.callx.app.utils.AlertDialogStyler.DialogSize.DEFAULT,
                "Remove " + name + "?", name + " will be removed from this group.",
                "Remove", () -> {
                    FirebaseUtils.getGroupMembersRef(groupId).child(uid).removeValue();
                    FirebaseUtils.getGroupsRef().child(groupId).child("admins").child(uid).removeValue();
                    FirebaseUtils.db().getReference("userGroups").child(uid).child(groupId).removeValue();

                    // GROUP E2EE: rotate our Sender Key right now instead of
                    // waiting for the next time we open this group's chat —
                    // this is what actually revokes the removed member's
                    // ability to decrypt anything sent from here on (see
                    // GroupE2EManager#rotateSenderKey).
                    java.util.List<String> remaining = new java.util.ArrayList<>();
                    for (GroupMemberAdapter.MemberItem mi : members) {
                        if (!uid.equals(mi.uid)) remaining.add(mi.uid);
                    }
                    com.callx.app.utils.GroupE2EManager.getInstance(this)
                            .rotateSenderKey(groupId, currentUid, remaining);

                    // WHATSAPP-LEVEL FIX: push the remaining members right now so
                    // their apps call ensureGroupCrypto() immediately instead of
                    // only picking up our new Sender Key the next time they
                    // happen to reopen this group (see PushNotify#notifyGroupKeyRotate
                    // + CallxMessagingService's "group_key_resync" handling).
                    com.callx.app.utils.PushNotify.notifyGroupKeyRotate(groupId, uid);

                    // System message
                    postSystemMessage(finalName + " was removed from the group", uid, evPhoto);
                    postAuditLog("remove_member", finalName);
                    Toast.makeText(this, finalName + " removed", Toast.LENGTH_SHORT).show();
                },
                null, null,
                "Cancel");
    }

    // ── Admin: Rename group ───────────────────────────────────────────────
    private void showRenameDialog() {
        EditText et = new EditText(this);
        et.setText(groupName);
        et.setSelection(et.getText().length());
        int p = dp(16); et.setPadding(p, p, p, p);
        com.callx.app.utils.AlertDialogStyler.showRounded(
            new AlertDialog.Builder(this)
                .setTitle("Rename Group")
                .setView(et)
                .setPositiveButton("Save", (d, w) -> {
                    String newName = et.getText().toString().trim();
                    if (newName.isEmpty() || newName.equals(groupName)) return;
                    groupName = newName;
                    tvGroupName.setText(newName);
                    FirebaseUtils.getGroupsRef().child(groupId).child("name").setValue(newName);
                    postSystemMessage(actorName() + " changed the group name to \"" + newName + "\"");
                    postAuditLog("rename", newName);
                    Toast.makeText(this, "Group renamed", Toast.LENGTH_SHORT).show();
                })
                .setNegativeButton("Cancel", null)
        .create(), com.callx.app.utils.AlertDialogStyler.DialogSize.COMPACT);
    }

    // ── Admin: Save description ───────────────────────────────────────────
    private void saveDescription() {
        String desc = etDescEdit.getText().toString().trim();
        FirebaseUtils.getGroupsRef().child(groupId).child("description").setValue(desc);
        tvGroupDesc.setText(desc.isEmpty() ? "Tap to add description" : desc);
        postSystemMessage(actorName() + " changed the group description");
        postAuditLog("description_change", desc);
        Toast.makeText(this, "Description saved", Toast.LENGTH_SHORT).show();
    }

    // ── Admin: Upload group icon ──────────────────────────────────────────
    private boolean iconUploading;

    private void uploadGroupIcon(Uri uri) {
        if (iconUploading) return;          // double-pick guard
        iconUploading = true;
        final String prevUrl = currentIconUrl;
        // Optimistic preview: picked photo shows instantly (small decode),
        // header dims + button disabled instead of a blocking ProgressDialog.
        Glide.with(this).load(uri).override(256, 256).dontAnimate()
                .placeholder(R.drawable.ic_group).into(ivGroupIcon);
        ivGroupIcon.setAlpha(0.55f);
        btnChangeIcon.setEnabled(false);
        // NOTE: arg order is (folder, resourceType). It was swapped before
        // ("image","callx_groups") -> POST .../callx_groups/upload -> 404.
        CloudinaryUploader.uploadGroupIcon(this, uri, "callx_groups",
                new CloudinaryUploader.UploadCallback() {
                    @Override
                    public void onSuccess(CloudinaryUploader.Result r) {
                        iconUploading = false;
                        if (isFinishing() || isDestroyed()) return;
                        ivGroupIcon.setAlpha(1f);
                        btnChangeIcon.setEnabled(true);
                        currentIconUrl = r.secureUrl;
                        // Seed the shared avatar cache/tier path so every other
                        // screen showing this icon hits a warm cache.
                        com.callx.app.cache.GroupAvatarBinder.bind(GroupInfoActivity.this, ivGroupIcon,
                                r.secureUrl, com.callx.app.cache.GroupAvatarBinder.TIER_HEADER,
                                R.drawable.ic_group);
                        FirebaseUtils.getGroupsRef().child(groupId).child("iconUrl").setValue(r.secureUrl)
                                .addOnFailureListener(e -> {
                                    currentIconUrl = prevUrl;
                                    if (!isFinishing() && !isDestroyed()) {
                                        com.callx.app.cache.GroupAvatarBinder.bind(GroupInfoActivity.this,
                                                ivGroupIcon, prevUrl,
                                                com.callx.app.cache.GroupAvatarBinder.TIER_HEADER,
                                                R.drawable.ic_group);
                                        Toast.makeText(GroupInfoActivity.this,
                                                "Icon save failed: " + e.getMessage(),
                                                Toast.LENGTH_LONG).show();
                                    }
                                });
                        postSystemMessage(actorName() + " changed the group icon");
                        postAuditLog("icon_change", "");
                        Toast.makeText(GroupInfoActivity.this, "Icon updated", Toast.LENGTH_SHORT).show();
                    }

                    @Override
                    public void onError(String err) {
                        iconUploading = false;
                        if (isFinishing() || isDestroyed()) return;
                        ivGroupIcon.setAlpha(1f);
                        btnChangeIcon.setEnabled(true);
                        com.callx.app.cache.GroupAvatarBinder.bind(GroupInfoActivity.this, ivGroupIcon,
                                prevUrl, com.callx.app.cache.GroupAvatarBinder.TIER_HEADER,
                                R.drawable.ic_group);
                        Toast.makeText(GroupInfoActivity.this,
                                "Upload failed: " + err, Toast.LENGTH_LONG).show();
                    }
                });
    }

    // ── Add member ────────────────────────────────────────────────────────
    // WhatsApp-style: pick from your own contacts (multi-select), not a
    // raw "type someone's UID" box — see AddGroupMembersBottomSheet.
    private void showAddMemberDialog() {
        ArrayList<String> excludedUids = new ArrayList<>();
        for (GroupMemberAdapter.MemberItem m : members) excludedUids.add(m.uid);

        AddGroupMembersBottomSheet sheet = AddGroupMembersBottomSheet.newInstance(groupId, excludedUids);
        sheet.setListener((addedUids, addedNames, addedPhotos) -> {
            // Single combined system-message line, WhatsApp-style, instead
            // of one line per person added.
            String who;
            if (addedNames.size() == 1) {
                who = addedNames.get(0);
            } else if (addedNames.size() == 2) {
                who = addedNames.get(0) + " and " + addedNames.get(1);
            } else {
                who = addedNames.get(0) + ", " + addedNames.get(1)
                        + " and " + (addedNames.size() - 2) + " other"
                        + (addedNames.size() - 2 == 1 ? "" : "s");
            }
            final boolean single = addedUids.size() == 1;   // v1332: avatar only for a single add; photo comes from the sheet (no extra read)
            postSystemMessage(actorName() + " added " + who, single ? addedUids.get(0) : null, single ? addedPhotos.get(0) : null);

            // WHATSAPP-LEVEL FIX: nudge everyone (including the new member)
            // to run ensureGroupCrypto() right away — existing members then
            // distribute their current Sender Key to the new member sooner
            // than waiting for someone to next open this group's chat.
            com.callx.app.utils.PushNotify.notifyGroupKeyRotate(groupId, null);
        });
        sheet.show(getSupportFragmentManager(), AddGroupMembersBottomSheet.TAG);
    }

    // ── Invite link ───────────────────────────────────────────────────────
    private void shareInviteLink() {
        String link = inviteLink();
        String body = "Join *" + groupName + "* on CallX!\n\n" + link;
        Intent i = new Intent(Intent.ACTION_SEND);
        i.setType("text/plain");
        i.putExtra(Intent.EXTRA_TEXT, body);
        final String sub = members.isEmpty() ? "Group"
                : "Group · " + members.size() + " member" + (members.size() == 1 ? "" : "s");
        com.callx.app.utils.InviteShare.chooser(this, groupName, sub, currentIconUrl, link,
                () -> startActivity(Intent.createChooser(i, "Share invite link")));
    }

    private void showResetLinkConfirm() {
        com.callx.app.utils.AlertDialogStyler.showReusableConfirm(this,
                "group_reset_invite_link", com.callx.app.utils.AlertDialogStyler.DialogSize.COMPACT,
                "Reset Invite Link?",
                "The old link will stop working. Anyone with the old link won't be able to join.",
                "Reset", () -> {
                    // Generate a new token-based sub-path (server-side ideally, here we use timestamp)
                    // v1113: unguessable token (was Long.toHexString(currentTimeMillis()) — predictable).
                    byte[] rnd = new byte[12];
                    new java.security.SecureRandom().nextBytes(rnd);
                    StringBuilder sbTok = new StringBuilder(24);
                    for (byte bt : rnd) sbTok.append(String.format(java.util.Locale.US, "%02x", bt));
                    String newToken = sbTok.toString();
                    inviteToken = newToken;
                    FirebaseUtils.getGroupsRef().child(groupId)
                            .child("inviteToken").setValue(newToken);
                    tvInviteLink.setText(inviteLink());
                    Toast.makeText(this, "Invite link reset", Toast.LENGTH_SHORT).show();
                },
                null, null,
                "Cancel");
    }

    // ── QR code (WhatsApp-level fix: invite link had no QR, only text-share) ──
    // Reuses the same zxing BarcodeEncoder pattern as ChannelInviteLinkActivity.
    private android.graphics.Bitmap groupQrBitmap = null;

    private void showGroupQrDialog() {
        // tvInviteLink reflects the CURRENT link (including a reset token,
        // if any) — same string the user sees on screen, so the QR always
        // matches what "Copy"/"Share" would send.
        String link = tvInviteLink != null ? tvInviteLink.getText().toString() : null;
        if (link == null || link.isEmpty() || link.contains("…")) {
            Toast.makeText(this, "Invite link not loaded yet", Toast.LENGTH_SHORT).show();
            return;
        }

        View dialogView = LayoutInflater.from(this).inflate(R.layout.dialog_group_qr_code, null);
        TextView tvName = dialogView.findViewById(R.id.tv_qr_group_name);
        ImageView ivQr  = dialogView.findViewById(R.id.iv_group_qr_code);
        View btnSave    = dialogView.findViewById(R.id.btn_qr_save);
        View btnShare   = dialogView.findViewById(R.id.btn_qr_share);

        if (tvName != null) tvName.setText(groupName != null ? groupName : "Group");

        try {
            com.journeyapps.barcodescanner.BarcodeEncoder encoder = new com.journeyapps.barcodescanner.BarcodeEncoder();
            groupQrBitmap = encoder.encodeBitmap(link, com.google.zxing.BarcodeFormat.QR_CODE, 600, 600);
            if (ivQr != null) ivQr.setImageBitmap(groupQrBitmap);
        } catch (com.google.zxing.WriterException e) {
            Toast.makeText(this, "Could not generate QR code", Toast.LENGTH_SHORT).show();
            return;
        }

        AlertDialog dialog = new AlertDialog.Builder(this)
                .setView(dialogView)
                .create();
        if (dialog.getWindow() != null) {
            dialog.getWindow().setBackgroundDrawableResource(android.R.color.transparent);
        }

        if (btnSave != null)  btnSave.setOnClickListener(v -> saveGroupQrToGallery());
        if (btnShare != null) btnShare.setOnClickListener(v -> shareGroupQrCode());

        dialog.show();
    }

    private void saveGroupQrToGallery() {
        if (groupQrBitmap == null) return;
        String saved = android.provider.MediaStore.Images.Media.insertImage(
                getContentResolver(), groupQrBitmap,
                "CallX_Group_QR_" + groupId,
                "Invite QR code for " + groupName);
        Toast.makeText(this, saved != null ? "QR code saved to gallery!" : "Could not save QR code.",
                Toast.LENGTH_SHORT).show();
    }

    private void shareGroupQrCode() {
        if (groupQrBitmap == null) return;
        try {
            java.io.File cacheDir = new java.io.File(getCacheDir(), "qr");
            cacheDir.mkdirs();
            java.io.File file = new java.io.File(cacheDir, "group_qr_" + groupId + ".png");
            java.io.FileOutputStream fos = new java.io.FileOutputStream(file);
            groupQrBitmap.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, fos);
            fos.close();
            Uri uri = androidx.core.content.FileProvider.getUriForFile(this,
                    getPackageName() + ".fileprovider", file);
            Intent i = new Intent(Intent.ACTION_SEND);
            i.setType("image/png");
            i.putExtra(Intent.EXTRA_STREAM, uri);
            i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
            startActivity(Intent.createChooser(i, "Share group QR code"));
        } catch (Exception e) {
            Toast.makeText(this, "Could not share QR code.", Toast.LENGTH_SHORT).show();
        }
    }

    // ── Report group ──────────────────────────────────────────────────────
    private void showReportDialog() {
        String[] reasons = {"Spam or scam", "Inappropriate content",
                "Harassment", "Misinformation", "Other"};
        com.callx.app.utils.AlertDialogStyler.showRounded(
            new AlertDialog.Builder(this)
                .setTitle("Report Group")
                .setItems(reasons, (d, which) -> {
                    FirebaseUtils.db().getReference("reports").push().setValue(
                            new HashMap<String, Object>() {{
                                put("groupId",   groupId);
                                put("groupName", groupName);
                                put("reportedBy", currentUid);
                                put("reason",    reasons[which]);
                                put("timestamp", System.currentTimeMillis());
                            }});
                    Toast.makeText(this, "Group reported. Thank you.", Toast.LENGTH_LONG).show();
                })
        .create());
    }

    // ── Leave group ───────────────────────────────────────────────────────
    private void confirmLeaveGroup() {
        com.callx.app.utils.AlertDialogStyler.showReusableConfirm(this,
                "group_leave", com.callx.app.utils.AlertDialogStyler.DialogSize.COMPACT,
                "Leave Group?", "You will no longer receive messages from this group.",
                "Leave", this::doLeaveGroup,
                null, null,
                "Cancel");
    }

    private void doLeaveGroup() {
        String myName = actorName();
        Map<String, Object> upd = new HashMap<>();
        upd.put("groups/"    + groupId + "/members/" + currentUid, null);
        upd.put("groups/"    + groupId + "/admins/"  + currentUid, null);
        upd.put("groups/"    + groupId + "/mutedBy/" + currentUid, null);
        upd.put("groups/"    + groupId + "/unread/"  + currentUid, null);
        upd.put("userGroups/" + currentUid + "/" + groupId, null);
        FirebaseUtils.db().getReference().updateChildren(upd);
        postSystemMessage(myName + " left the group", currentUid, FirebaseUtils.getCurrentPhotoUrl());

        // WHATSAPP-LEVEL FIX: we're the one leaving, so OUR device can't
        // rotate anyone's Sender Key — but every remaining member's device
        // needs to notice the shrink and rotate its own key (see
        // GroupE2EManager#ensureGroupCrypto/#rotateSenderKey). Push them so
        // that happens right away instead of waiting for their next chat open.
        com.callx.app.utils.PushNotify.notifyGroupKeyRotate(groupId, currentUid);

        finish();
    }

    // ── Delete group (admin only) ─────────────────────────────────────────
    private void confirmDeleteGroup() {
        com.callx.app.utils.AlertDialogStyler.showReusableConfirm(this,
                "group_delete", com.callx.app.utils.AlertDialogStyler.DialogSize.COMPACT,
                "Delete Group?", "All messages and members will be permanently removed. This cannot be undone.",
                "Delete", this::doDeleteGroup,
                null, null,
                "Cancel");
    }

    private void doDeleteGroup() {
        // Remove group for all members
        for (GroupMemberAdapter.MemberItem m : members) {
            FirebaseUtils.db().getReference("userGroups")
                    .child(m.uid).child(groupId).removeValue();
        }
        // Remove group data
        FirebaseUtils.getGroupsRef().child(groupId).removeValue();
        FirebaseUtils.getGroupMessagesRef(groupId).removeValue();
        Toast.makeText(this, "Group deleted", Toast.LENGTH_LONG).show();
        // Navigate back to main
        Intent i = new Intent().setClassName(this, "com.callx.app.activities.MainActivity");
        i.addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP | Intent.FLAG_ACTIVITY_NEW_TASK);
        startActivity(i);
        finish();
    }

    // ── System message helper ─────────────────────────────────────────────
    private void startGroupCall(boolean isVideo) {
        String callId = "gcall_" + groupId + "_" + System.currentTimeMillis();
        Intent i = new Intent().setClassName(this, "com.callx.app.group.GroupCallActivity");
        i.putExtra("gcall_group_id",   groupId);
        i.putExtra("gcall_group_name", groupName != null ? groupName : "Group");
        i.putExtra("gcall_group_icon", currentIconUrl != null ? currentIconUrl : "");
        i.putExtra("gcall_call_id",    callId);
        i.putExtra("gcall_is_video",   isVideo);
        i.putExtra("gcall_is_caller",  true);
        startActivity(i);
    }

    // WHATSAPP-LEVEL FIX: admin actions (promote/demote, remove member,
    // rename, description/icon change, settings changes in
    // GroupSettingsActivity) only ever showed up as a system message in the
    // chat feed, with nothing an admin could look back on separately from
    // regular conversation. Every such action also gets a structured entry
    // here so it's queryable on its own — see FirebaseUtils#getGroupAuditLogRef.
    private void postAuditLog(String action, String detail) {
        Map<String, Object> audit = new HashMap<>();
        audit.put("action",    action);
        audit.put("detail",    detail);
        audit.put("byUid",     currentUid);
        audit.put("byName",    FirebaseUtils.getCurrentName());
        audit.put("timestamp", System.currentTimeMillis());
        FirebaseUtils.getGroupAuditLogRef(groupId).push().setValue(audit);
    }

    private void postSystemMessage(String text) {
        postSystemMessage(text, null, null);
    }

    /**
     * Feature 8: overload for system rows ABOUT a single member — currently
     * only the self-leave flow below, which already has both values on hand
     * synchronously (FirebaseUtils.getCurrentUid/getCurrentPhotoUrl), so no
     * extra Firebase read is needed here (contrast JoinRequestsBottomSheet's
     * approve(), which has to look the joiner's photo up).
     */
    private void postSystemMessage(String text, @Nullable String eventUid, @Nullable String eventPhoto) {
        DatabaseReference sysRef = FirebaseUtils.getGroupMessagesRef(groupId).push();
        Map<String, Object> sys = new HashMap<>();
        sys.put("id",        sysRef.getKey());
        sys.put("senderId",  "system");
        sys.put("senderName","System");
        sys.put("text",      text);
        sys.put("type",      "system");
        sys.put("timestamp", System.currentTimeMillis());
        if (eventUid != null && !eventUid.isEmpty()) sys.put("eventUid", eventUid);
        if (eventPhoto != null && !eventPhoto.isEmpty()) sys.put("eventPhoto", eventPhoto);
        sysRef.setValue(sys);
    }

    // ── Utility ───────────────────────────────────────────────────────────
    private int dp(int dp) {
        return (int)(dp * getResources().getDisplayMetrics().density);
    }
}
