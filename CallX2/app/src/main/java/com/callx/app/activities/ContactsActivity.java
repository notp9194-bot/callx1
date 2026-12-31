package com.callx.app.activities;

import android.content.ClipData;
import android.content.Intent;
import android.os.Bundle;
import android.text.Editable;
import android.text.TextWatcher;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.CheckBox;
import android.widget.EditText;
import android.widget.ImageView;
import android.widget.TextView;
import android.widget.Toast;

import androidx.annotation.NonNull;
import androidx.appcompat.app.AppCompatActivity;
import androidx.recyclerview.widget.DiffUtil;
import androidx.recyclerview.widget.LinearLayoutManager;
import androidx.recyclerview.widget.RecyclerView;

import com.bumptech.glide.Glide;
import com.bumptech.glide.load.engine.DiskCacheStrategy;
import com.bumptech.glide.load.resource.drawable.DrawableTransitionOptions;
import com.callx.app.R;
import com.callx.app.cache.MiscAvatarBinder;
import com.callx.app.db.AppDatabase;
import com.callx.app.db.entity.UserEntity;
import com.callx.app.models.User;
import com.callx.app.models.Group;
import com.callx.app.utils.FirebaseUtils;
import com.callx.app.utils.ShareDispatch;
import com.google.firebase.auth.FirebaseAuth;
import com.google.firebase.database.DataSnapshot;
import com.google.firebase.database.DatabaseError;
import com.google.firebase.database.ValueEventListener;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.Executors;
import com.callx.app.conversation.ChatActivity;
import com.callx.app.group.GroupChatActivity;

/**
 * ContactsActivity v18 — Forward Message Contact Picker.
 *
 * MULTI-SELECT FORWARD: Multiple contacts select karo aur ek bar mein
 * sab ko message forward karo.
 *
 * Flow:
 *   1. Room se contacts load karo (offline-first, instant)
 *   2. Firebase se sync karo (online update)
 *   3. User multiple contacts select kare → "Send to X" button press kare
 *   4. Har selected contact ke liye ChatActivity launch karo (forward payload ke saath)
 */
public class ContactsActivity extends AppCompatActivity {

    private RecyclerView rv;
    private TextView     tvEmpty;
    private EditText     etSearch;
    private Button       btnSend;
    private TextView     tvSendCount;
    private ContactsAdapter adapter;

    private final List<Object> allContacts      = new ArrayList<>();
    private final List<Object> filtered         = new ArrayList<>();
    private final Set<String>  selectedUids     = new HashSet<>();
    // Backing lists merged into allContacts — kept separate so refreshing
    // contacts (Firebase) doesn't wipe out the groups list and vice versa.
    private final List<User>  userList  = new ArrayList<>();
    private final List<Group> groupList = new ArrayList<>();

    // Forward payload — single message
    private String forwardText;
    private String forwardType;
    private String forwardMedia;
    private String forwardMediaItemsJson;
    private String forwardCaption;
    private String forwardFileName;
    // ── Media E2E key-rotation-on-forward extras (single-message forward only) ──
    private String  forwardMediaKeyEnc;
    private String  forwardThumbnailUrl;
    private boolean forwardWasSentByMe;
    private String  forwardMediaLocalPath;
    private String  forwardOriginalChatPartner;
    private String  forwardOriginalMessageId;
    // ── Voice Caption on Photo — forward extras (single-message forward only) ──
    private String forwardVoiceUrl;
    private String forwardVoiceKeyEnc;
    private long   forwardVoiceDuration;
    private String forwardVoiceLocalPath;

    // ── Reel share forward extras ─────────────────────────────────────────
    private String forwardReelId;
    private String forwardReelShareUrl;
    private String forwardReelShareThumb;
    private String forwardReelShareThumbBase64;
    private String forwardReelShareCaption;
    private String forwardReelShareUsername;
    private String forwardReelShareOwnerPhoto;

    // Forward payload — multiple messages (JSON-serialised ArrayList)
    private ArrayList<String> forwardTexts;
    private ArrayList<String> forwardTypes;
    private ArrayList<String> forwardMedias;
    private ArrayList<String> forwardFileNames;
    // #2 fix — parallel arrays so a multi_media (grouped) message inside a
    // multi-select forward keeps its full gallery instead of collapsing to
    // a single fallback image (see ChatActivity/GroupChatActivity#forwardSelectedMessages).
    private ArrayList<String> forwardMediaItemsJsonList;
    private ArrayList<String> forwardCaptionsList;
    private boolean isMultiForward = false;

    // External share (ShareReceiverActivity)
    private ArrayList<String> shareUris;
    private String shareText;
    private EditText etShareCaption;
    private boolean isShare = false;
    private ArrayList<android.net.Uri> shareSources;   // non-null = files (copied in the background)
    private boolean sendWhenReady;   // Send tapped while files were still copying
    private boolean shareSent;
    private String directKey;   // chat tapped in the system share sheet: no list, just preview + Send
    private java.util.concurrent.FutureTask<ArrayList<String>> copyTask;
    private final java.util.concurrent.LinkedBlockingQueue<String> copyArrivals =
            new java.util.concurrent.LinkedBlockingQueue<>();
    private final List<android.net.Uri> preVideos =
            java.util.Collections.synchronizedList(new ArrayList<>());
    private static final java.util.concurrent.ExecutorService SHORTCUTS = Executors.newSingleThreadExecutor();

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        // v1376: big forward payload parked in-process by the sender (see ForwardHandoff) -> merge into the intent
        // so every getIntent().getXxxExtra() below / in applyForwardMeta() works unchanged.
        com.callx.app.utils.ForwardHandoff.merge(getIntent());
        setContentView(R.layout.activity_contacts);

        androidx.appcompat.widget.Toolbar tb = findViewById(R.id.toolbar);
        setSupportActionBar(tb);
        if (getSupportActionBar() != null) {
            getSupportActionBar().setTitle("Forward to…");
            getSupportActionBar().setDisplayHomeAsUpEnabled(true);
        }
        tb.setNavigationOnClickListener(v -> finish());

        // Single-message forward extras
        forwardText     = getIntent().getStringExtra("forwardText");
        forwardType     = getIntent().getStringExtra("forwardType");
        forwardMedia    = getIntent().getStringExtra("forwardMedia");
        forwardFileName = getIntent().getStringExtra("forwardFileName");
        forwardMediaKeyEnc         = getIntent().getStringExtra("forwardMediaKeyEnc");
        forwardThumbnailUrl        = getIntent().getStringExtra("forwardThumbnailUrl");
        forwardWasSentByMe         = getIntent().getBooleanExtra("forwardWasSentByMe", false);
        forwardMediaLocalPath      = getIntent().getStringExtra("forwardMediaLocalPath");
        forwardOriginalChatPartner = getIntent().getStringExtra("forwardOriginalChatPartner");
        forwardOriginalMessageId   = getIntent().getStringExtra("forwardOriginalMessageId");
        forwardVoiceUrl       = getIntent().getStringExtra("forwardVoiceUrl");
        forwardVoiceKeyEnc    = getIntent().getStringExtra("forwardVoiceKeyEnc");
        forwardVoiceDuration  = getIntent().getLongExtra("forwardVoiceDuration", 0L);
        forwardVoiceLocalPath = getIntent().getStringExtra("forwardVoiceLocalPath");

        // ── multi_media group forward (whole group or gallery-selected subset) ──
        forwardMediaItemsJson = getIntent().getStringExtra("forwardMediaItemsJson");
        forwardCaption        = getIntent().getStringExtra("forwardCaption");

        // ── Reel share card extras ─────────────────────────────────────────
        forwardReelId              = getIntent().getStringExtra("forwardReelId");
        forwardReelShareUrl        = getIntent().getStringExtra("forwardReelShareUrl");
        forwardReelShareThumb      = getIntent().getStringExtra("forwardReelShareThumb");
        forwardReelShareThumbBase64 = getIntent().getStringExtra("forwardReelShareThumbBase64");
        forwardReelShareCaption    = getIntent().getStringExtra("forwardReelShareCaption");
        forwardReelShareUsername   = getIntent().getStringExtra("forwardReelShareUsername");
        forwardReelShareOwnerPhoto = getIntent().getStringExtra("forwardReelShareOwnerPhoto");

        // Multi-message forward extras
        forwardTexts      = getIntent().getStringArrayListExtra("forwardTexts");
        forwardTypes      = getIntent().getStringArrayListExtra("forwardTypes");
        forwardMedias     = getIntent().getStringArrayListExtra("forwardMedias");
        forwardFileNames  = getIntent().getStringArrayListExtra("forwardFileNames");
        forwardMediaItemsJsonList = getIntent().getStringArrayListExtra("forwardMediaItemsJsonList");
        forwardCaptionsList       = getIntent().getStringArrayListExtra("forwardCaptionsList");

        isMultiForward = (forwardTexts != null && !forwardTexts.isEmpty());

        rv        = findViewById(R.id.rv_contacts);
        tvEmpty   = findViewById(R.id.tv_empty);
        etSearch  = findViewById(R.id.et_search_contacts);
        btnSend   = findViewById(R.id.btn_send_forward);
        tvSendCount = findViewById(R.id.tv_send_count);

        isShare = ShareDispatch.isShare(getIntent()) || getIntent().hasExtra(ShareDispatch.EXTRA_SOURCES);
        if (isShare) setUpShare(savedInstanceState);

        if (directKey != null) enterDirectShare();
        rv.setLayoutManager(new LinearLayoutManager(this));
        rv.setItemAnimator(null);   // v1377: no insert/move animation cost for list (re)fills and filtering
        rv.setHasFixedSize(true);   // v1379: rv is 0dp+weight (size never depends on content) -> item changes skip requestLayout
        com.callx.app.utils.RecyclerViewFrictionTuner.applyReducedFriction(rv);
        adapter = new ContactsAdapter(filtered, selectedUids, this::onTargetToggled);
        rv.setAdapter(adapter);
        // FIX (velocity-based prefetch): fast fling skips prefetch entirely,
        // slow/deliberate scroll warms several rows ahead — same thresholds
        // as ChatAvatarBinder/AvatarPrefetcher/FollowAvatarBinder.
        rv.addOnScrollListener(new RecyclerView.OnScrollListener() {
            private long lastTimeMs = 0L;
            @Override public void onScrolled(@NonNull RecyclerView recyclerView, int dx, int dy) {
                LinearLayoutManager lm = (LinearLayoutManager) recyclerView.getLayoutManager();
                if (lm == null) return;
                int lastVisible = lm.findLastVisibleItemPosition();
                if (lastVisible < 0) return;
                long now = android.os.SystemClock.elapsedRealtime();
                long dt = lastTimeMs == 0L ? 0L : (now - lastTimeMs);
                float velocity = (dt > 0) ? Math.abs(dy) / (float) dt : 0f;
                lastTimeMs = now;
                MiscAvatarBinder.prefetch(ContactsActivity.this, contactsAvatarSource(filtered),
                    lastVisible + 1, velocity, MiscAvatarBinder.ROW_TIER);
            }
        });

        etSearch.addTextChangedListener(new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int a, int b, int c) {}
            @Override public void afterTextChanged(Editable s) {}
            @Override public void onTextChanged(CharSequence s, int a, int b, int c) {
                filterContacts(s.toString().trim());
            }
        });

        btnSend.setOnClickListener(v -> sendToSelected());
        updateSendButton();

        // v1376: process-level cache -> the list is there on the first frame (no Room/Firebase wait, no flicker).
        ensureCacheOwner(FirebaseAuth.getInstance().getCurrentUser() != null ? FirebaseUtils.getCurrentUid() : "");
        if (directKey != null) loadDirectTarget();   // one chat needed: no list, no Firebase
        else loadList();
    }

    private void loadList() {
        final List<User> cu = sUserCache;
        final List<Group> cg = sGroupCache;
        if (cu != null) {
            userList.addAll(cu);
            if (cg != null) groupList.addAll(cg);
            rebuildAllContacts();
        } else {
            if (cg != null) { groupList.addAll(cg); rebuildAllContacts(); }   // v1451: groups cached even when users are not yet
            loadFromRoom();
        }
        if (cg == null) loadGroupsFromRoom();
        loadFromFirebase();
    }

    /** Direct Share: reads only the tapped chat from Room. Not stored locally -> normal list load. */
    private void loadDirectTarget() {
        final android.content.Context app = getApplicationContext();
        final String key = directKey;
        new Thread(() -> {   // not IO: a queued prewarm must not delay this
            User user = null;
            Group group = null;
            try {
                if (key.startsWith("u:")) {
                    com.callx.app.db.entity.UserEntity e =
                            AppDatabase.getInstance(app).userDao().getUser(key.substring(2));
                    if (e != null) {
                        user = new User();
                        user.uid           = e.uid;
                        user.name          = e.name;
                        user.photoUrl      = e.photoUrl;
                        user.thumbUrl      = e.thumbUrl;
                        user.avatarVersion = e.avatarVersion;
                    }
                } else if (key.startsWith("g:")) {
                    com.callx.app.db.entity.GroupEntity e =
                            AppDatabase.getInstance(app).groupDao().getGroup(key.substring(2));
                    if (e != null) {
                        group = new Group();
                        group.id      = e.id;
                        group.name    = e.name;
                        group.iconUrl = e.iconUrl;
                    }
                }
            } catch (Exception ex) {
                android.util.Log.w("ContactsActivity", "direct target lookup failed", ex);
            }
            final User u = user;
            final Group g = group;
            runOnUiThread(() -> {
                if (isFinishing() || isDestroyed() || directKey == null) return;
                if (u != null) userList.add(u);
                else if (g != null) groupList.add(g);
                else { loadList(); return; }
                rebuildAllContacts();
            });
        }, "share-target").start();
    }

    /** Cold start: show the locally cached groups at once; Firebase corrects the list when it answers. */
    private void loadGroupsFromRoom() {
        final android.content.Context app = getApplicationContext();
        IO.execute(() -> {
            final List<Group> local = new ArrayList<>();
            try {
                for (com.callx.app.db.entity.GroupEntity e
                        : AppDatabase.getInstance(app).groupDao().getAllGroupsSync()) {
                    Group g = new Group();
                    g.id = e.id;
                    g.name = e.name;
                    g.iconUrl = e.iconUrl;
                    local.add(g);
                }
            } catch (Exception ex) {
                android.util.Log.w("ContactsActivity", "local groups failed", ex);
            }
            if (local.isEmpty()) return;
            runOnUiThread(() -> {
                if (isFinishing() || isDestroyed() || sGroupCache != null || !groupList.isEmpty()) return;
                groupList.addAll(local);
                rebuildAllContacts();
            });
        });
    }

    // ── v1376: shared executor + process cache ──────────────────────────────
    private static final java.util.concurrent.ExecutorService IO = Executors.newSingleThreadExecutor();
    private static volatile List<User>  sUserCache;
    private static volatile List<Group> sGroupCache;
    private static volatile String sCacheUid;                 // owner of the caches (account switch / logout safe)
    private static volatile long   sUsersAt, sGroupsAt;       // elapsedRealtime of the last Firebase refresh
    private static final long CACHE_TTL_MS = 120_000L;

    /** Drops the caches if they belong to another account than the signed-in one. */
    private static void ensureCacheOwner(String uid) {
        if (uid == null) uid = "";
        if (!uid.equals(sCacheUid)) {
            sUserCache = null; sGroupCache = null; sUsersAt = 0L; sGroupsAt = 0L;
            sCacheUid = uid;
        }
    }

    private static boolean fresh(long at) {
        return at > 0L && android.os.SystemClock.elapsedRealtime() - at < CACHE_TTL_MS;
    }

    private static List<User> roomUsers(android.content.Context app, String myUid) {
        final List<com.callx.app.db.entity.UserLite> cached =
                AppDatabase.getInstance(app).userDao().getAllUsersLite();   // v1378: 5 columns, not the whole row
        if (cached == null || cached.isEmpty()) return null;
        final List<User> out = new ArrayList<>(cached.size());
        for (com.callx.app.db.entity.UserLite e : cached) {
            if (myUid.equals(e.uid)) continue;
            User u = new User();
            u.uid           = e.uid;
            u.name          = e.name;
            u.photoUrl      = e.photoUrl;
            u.thumbUrl      = e.thumbUrl;
            u.avatarVersion = e.avatarVersion;   // v1378: same avatar cache key as the Firebase copy
            out.add(u);
        }
        return out;
    }

    /** Called (reflectively, from ChatActivity's first idle) to fill the user cache off-main. Cheap + idempotent. */
    @androidx.annotation.Keep   // looked up by name from ChatActivity (R8 must not drop/rename it)
    public static void prewarm(final android.content.Context ctx) {
        final android.content.Context app = ctx.getApplicationContext();
        IO.execute(() -> {
            try {
                if (FirebaseAuth.getInstance().getCurrentUser() == null) return;
                final String uid = FirebaseUtils.getCurrentUid();
                ensureCacheOwner(uid);
                if (sUserCache != null) return;
                final List<User> u = roomUsers(app, uid);
                if (u != null && sUserCache == null && uid.equals(sCacheUid)) sUserCache = u;
            } catch (Throwable ignored) { }
        });
    }

    private static boolean sameUsers(List<User> a, List<User> b) {
        if (a.size() != b.size()) return false;
        for (int i = 0; i < a.size(); i++) {
            final User x = a.get(i), y = b.get(i);
            if (!java.util.Objects.equals(x.uid, y.uid) || !java.util.Objects.equals(x.name, y.name)
                    || !java.util.Objects.equals(x.photoUrl, y.photoUrl)
                    || x.avatarVersion != y.avatarVersion) return false;
        }
        return true;
    }

    private static boolean sameGroups(List<Group> a, List<Group> b) {
        if (a.size() != b.size()) return false;
        for (int i = 0; i < a.size(); i++) {
            if (!java.util.Objects.equals(a.get(i).id, b.get(i).id)
                    || !java.util.Objects.equals(a.get(i).name, b.get(i).name)) return false;
        }
        return true;
    }

    private static String keyOf(Object target) {
        if (target instanceof User)  return "u:" + ((User) target).uid;
        if (target instanceof Group) return "g:" + ((Group) target).id;
        return "";
    }

    private void onTargetToggled(Object target, int hintPos) {
        String key = keyOf(target);
        if (selectedUids.contains(key)) {
            selectedUids.remove(key);
        } else if (isShare && selectedUids.size() >= ShareDispatch.MAX_TARGETS) {
            Toast.makeText(this, "Ek baar me max " + ShareDispatch.MAX_TARGETS + " chats", Toast.LENGTH_SHORT).show();
        } else {
            selectedUids.add(key);
            // v1702: block + session checks start now, so Send does not wait for them.
            if (isShare && target instanceof User) HeadlessShare.prefetch(this, ((User) target).uid);
            if (isShare && target instanceof Group) HeadlessShare.prefetchGroup(((Group) target).id);
        }
        if (isShare) updatePreUpload();
        else if (selectedUids.size() >= 2 && isCardForward()) prefetchCardChecks();
        // PERF: only the tapped row changed — rebinding the whole list (avatars included) on every tap is wasted work.
        int pos = (hintPos >= 0 && hintPos < filtered.size() && filtered.get(hintPos) == target)
                ? hintPos : filtered.indexOf(target);   // v1377: O(1) in the normal case
        if (pos >= 0) adapter.notifyItemChanged(pos, ContactsAdapter.PAYLOAD_SELECTION);
        else adapter.notifyDataSetChanged();
        updateSendButton();
    }

    private void updateSendButton() {
        int count = selectedUids.size();
        if (count == 0) {
            sendWhenReady = false;
            btnSend.setVisibility(View.GONE);
            tvSendCount.setVisibility(View.GONE);
        } else {
            btnSend.setVisibility(View.VISIBLE);
            tvSendCount.setVisibility(View.VISIBLE);
            boolean preparing = shareSources != null && shareUris == null;
            boolean waiting = preparing && sendWhenReady;
            btnSend.setEnabled(!waiting);
            btnSend.setText(waiting ? "Taiyaar hote hi bhej denge…" : "Send (" + count + ")");
            int msgCount = isMultiForward ? forwardTexts.size() : 1;
            if (isShare) msgCount = shareSources != null ? shareSources.size() : 1;
            tvSendCount.setText(msgCount + (isShare ? " item" : " message") + (msgCount > 1 ? "s" : "") +
                    " → " + count + " contact" + (count > 1 ? "s" : ""));
        }
    }

    // ── Forward meta (v1044): everything the receiving chat needs so the forwarded bubble is correct from frame 1 ──
    private static final String[] FORWARD_META_KEYS = {
            "forwardBlurHash", "forwardMediaWidth", "forwardMediaHeight", "forwardDuration",
            "forwardFileSize", "forwardInlineThumbB64", "forwardThumbnailUrl", "forwardFileName",
            "forwardOriginalChatPartner", "forwardItemMetaList", "forwardPollJsonList",
            com.callx.app.utils.InviteShare.EXTRA_NAME, com.callx.app.utils.InviteShare.EXTRA_SUB, com.callx.app.utils.InviteShare.EXTRA_ICON,
            com.callx.app.utils.InviteShare.EXTRA_PHONE2
    };
    /** One id per forward ACTION — every target chat passes it on so they share ONE encrypt + upload
     *  (see MediaForwardReEncryptor). */
    private String forwardJobId;

    @SuppressWarnings({"unchecked", "deprecation"})
    private void applyForwardMeta(Intent to) {
        android.os.Bundle ex = getIntent() != null ? getIntent().getExtras() : null;
        if (ex != null) {
            for (String k : FORWARD_META_KEYS) {
                if (!ex.containsKey(k) || to.hasExtra(k)) continue;
                Object v = ex.get(k);
                if (v instanceof String)       to.putExtra(k, (String) v);
                else if (v instanceof Integer) to.putExtra(k, (Integer) v);
                else if (v instanceof Long)    to.putExtra(k, (Long) v);
                else if (v instanceof Boolean) to.putExtra(k, (Boolean) v);
                else if (v instanceof ArrayList) to.putStringArrayListExtra(k, (ArrayList<String>) v);
            }
        }
        if (forwardJobId != null) to.putExtra("forwardJobId", forwardJobId);
    }

    private void sendToSelected() {
        forwardJobId = java.util.UUID.randomUUID().toString();
        if (selectedUids.isEmpty()) {
            Toast.makeText(this, "Koi contact select nahi kiya", Toast.LENGTH_SHORT).show();
            return;
        }

        // Sabhi selected targets (users + groups) dhundo
        List<User>  selectedUsers  = new ArrayList<>();
        List<Group> selectedGroups = new ArrayList<>();
        for (Object t : allContacts) {
            String key = keyOf(t);
            if (!selectedUids.contains(key)) continue;
            if (t instanceof User)  selectedUsers.add((User) t);
            else if (t instanceof Group) selectedGroups.add((Group) t);
        }

        if (isShare) {
            sendShare(selectedUsers, selectedGroups);
            return;
        }

        if (selectedUsers.size() + selectedGroups.size() >= 2 && isCardForward() && isOnline()) {
            sendCardsHeadless(selectedUsers, selectedGroups);
            return;
        }

        if (isMultiForward) {
            // Multiple messages → multiple targets
            for (User u : selectedUsers)   openChatWithMultiForward(u);
            for (Group g : selectedGroups) openGroupWithMultiForward(g);
        } else {
            // Single message → multiple targets
            for (User u : selectedUsers)   openChatWithSingleForward(u);
            for (Group g : selectedGroups) openGroupWithSingleForward(g);
        }

        int targetCount = selectedUsers.size() + selectedGroups.size();
        int msgCount = isMultiForward ? forwardTexts.size() : 1;
        Toast.makeText(this,
                msgCount + " message" + (msgCount > 1 ? "s" : "") +
                " forwarded to " + targetCount + " chat" +
                (targetCount > 1 ? "s" : ""),
                Toast.LENGTH_SHORT).show();
        finish();
    }

    /** v1711: every message being forwarded is a contact / channel / group card. */
    private boolean isCardForward() {
        if (!isMultiForward) return com.callx.app.utils.ForwardMeta.isCard(forwardType);
        if (forwardTypes == null || forwardTypes.size() != forwardTexts.size()) return false;
        for (String t : forwardTypes) if (!com.callx.app.utils.ForwardMeta.isCard(t)) return false;
        return true;
    }

    /** No network: go straight to the chat screens (they queue offline) instead of waiting on the checks. */
    private boolean isOnline() {
        final android.net.ConnectivityManager cm =
                (android.net.ConnectivityManager) getSystemService(CONNECTIVITY_SERVICE);
        if (cm == null) return true;
        final android.net.NetworkCapabilities caps = cm.getNetworkCapabilities(cm.getActiveNetwork());
        return caps != null && caps.hasCapability(android.net.NetworkCapabilities.NET_CAPABILITY_INTERNET);
    }

    /** Only once 2+ chats are selected: a single chat opens its screen, which needs no reads from here. */
    private void prefetchCardChecks() {
        for (Object t : allContacts) {
            if (!selectedUids.contains(keyOf(t))) continue;
            if (t instanceof User) HeadlessCardForward.prefetch(((User) t).uid);
            else if (t instanceof Group) HeadlessShare.prefetchGroup(((Group) t).id);
        }
    }

    private void sendCardsHeadless(List<User> users, List<Group> groups) {
        btnSend.setEnabled(false);   // one send per tap
        final android.content.Context app = getApplicationContext();
        final Intent src = getIntent();
        IO.execute(() -> {
            final HeadlessCardForward.Result r = HeadlessCardForward.send(app, src, users, groups);
            runOnUiThread(() -> {
                if (!isFinishing() && !isDestroyed()) {
                    // Checks that could not finish (offline, timeout): the chat screens queue these as before.
                    for (User u : r.retryInChatUsers) {
                        if (isMultiForward) openChatWithMultiForward(u); else openChatWithSingleForward(u);
                    }
                    for (Group g : r.retryInChatGroups) {
                        if (isMultiForward) openGroupWithMultiForward(g); else openGroupWithSingleForward(g);
                    }
                }
                String note = r.sent + " chat ko forward ho raha hai";
                final int left = r.retryInChatUsers.size() + r.retryInChatGroups.size();
                if (left > 0 && (isFinishing() || isDestroyed())) note += ", " + left + " ko nahi gaya";
                if (r.refused > 0) note += ", " + r.refused + " blocked/restricted";
                Toast.makeText(app, note, Toast.LENGTH_SHORT).show();
                finish();
            });
        });
    }

    // ── External share ──────────────────────────────────────────────────────

    @Override
    protected void onSaveInstanceState(@NonNull Bundle out) {
        super.onSaveInstanceState(out);
        if (shareUris != null) out.putStringArrayList(ShareDispatch.EXTRA_URIS, shareUris);
    }

    @SuppressWarnings("deprecation")
    private void setUpShare(Bundle saved) {
        shareSources = getIntent().getParcelableArrayListExtra(ShareDispatch.EXTRA_SOURCES);
        shareUris = saved != null ? saved.getStringArrayList(ShareDispatch.EXTRA_URIS) : null;
        shareText = getIntent().getStringExtra(ShareDispatch.EXTRA_TEXT);
        if (getSupportActionBar() != null) getSupportActionBar().setTitle("Send to…");

        String preselect = getIntent().getStringExtra(ShareDispatch.EXTRA_PRESELECT);
        if (preselect != null) {
            selectedUids.add(preselect);
            directKey = preselect;
            // Block + session checks start now, same as a tap in the list.
            if (preselect.startsWith("u:")) HeadlessShare.prefetch(this, preselect.substring(2));
        }

        findViewById(R.id.ll_share_bar).setVisibility(View.VISIBLE);
        etShareCaption = findViewById(R.id.et_share_caption);
        TextView summary = findViewById(R.id.tv_share_summary);
        ImageView thumb = findViewById(R.id.iv_share_thumb);

        if (shareSources == null) {
            // Text / link only: the text itself is the editable message.
            thumb.setVisibility(View.GONE);
            summary.setText("Message");
            etShareCaption.setText(shareText);
            return;
        }
        if (shareText != null) etShareCaption.setText(shareText);
        final android.net.Uri first = shareSources.get(0);
        final int total = shareSources.size();
        final android.content.Context app = getApplicationContext();
        summary.setText(total == 1 ? "1 file" : total + " files");
        // Sender's provider (Drive etc.) can be slow: never query it on the main thread.
        new Thread(() -> {
            String n = null, t = null;
            try {
                n = com.callx.app.utils.FileUtils.fileName(app, first);
                t = app.getContentResolver().getType(first);
            } catch (Exception ignored) { }
            final String name = n != null ? n : "file";
            final boolean visual = t != null && (t.startsWith("image/") || t.startsWith("video/"));
            runOnUiThread(() -> {
                if (isFinishing() || isDestroyed()) return;
                summary.setText(total == 1 ? name : name + " + " + (total - 1) + " more");
                if (visual && directKey != null) Glide.with(this).load(first).fitCenter().into(thumb);
                else if (visual) Glide.with(this).load(first).centerCrop().into(thumb);
                else thumb.setImageResource(android.R.drawable.ic_menu_save);
            });
        }, "share-meta").start();
        // Own thread: sizing many files must not delay the preview.
        if (saved == null) new Thread(() -> {
            final String problem = ShareStaging.limitProblem(app, shareSources);
            if (problem != null) ShareJobs.toast(app, problem);
        }, "share-limits").start();
        if (shareUris == null) stageFiles();
    }

    @Override
    protected void onResume() {
        super.onResume();
        sendIfWaiting();
    }

    /** Fires a remembered Send. Only while visible: a background app may not open screens. */
    private void sendIfWaiting() {
        if (!sendWhenReady || shareUris == null || isFinishing()) return;
        if (!getLifecycle().getCurrentState().isAtLeast(androidx.lifecycle.Lifecycle.State.STARTED)) return;
        sendWhenReady = false;
        updateSendButton();
        sendToSelected();
    }

    @Override
    protected void onDestroy() {
        super.onDestroy();
        if (isFinishing() && !shareSent) {   // picker closed without sending
            cancelPreUpload();
            synchronized (preVideos) {
                for (android.net.Uri u : preVideos) com.callx.app.utils.VideoCompressor.discardPrecompressed(u);
            }
            if (shareSources != null && shareUris != null) {   // v1696: drop unused photo pre-compress files too
                for (String u : shareUris) {
                    com.callx.app.utils.ImageCompressor.discardPrecompressed(android.net.Uri.parse(u), false);
                }
            }
        }
    }

    /** Copy while the user is still choosing chats; Send unlocks when done. */
    private void stageFiles() {
        com.callx.app.utils.CloudinaryUploader.prefetchSign("callx/e2e_image", "raw");
        com.callx.app.utils.CloudinaryUploader.prefetchSign("callx/e2e_file", "raw");
        final android.content.Context app = getApplicationContext();
        final ArrayList<android.net.Uri> sources = shareSources;
        final String hint = getIntent().getStringExtra(ShareDispatch.EXTRA_TYPE);
        copyTask = new java.util.concurrent.FutureTask<>(() -> {
            final java.util.concurrent.atomic.AtomicInteger videos =
                    new java.util.concurrent.atomic.AtomicInteger();
            // Each file starts compressing as soon as ITS copy ends (a big video no longer blocks photos).
            return ShareStaging.copyAll(app, sources, hint, u -> {
                copyArrivals.add(u.toString());
                String type = app.getContentResolver().getType(u);
                if (type == null) return;
                if (type.startsWith("image/") && !"image/gif".equals(type)) {
                    com.callx.app.utils.ImageCompressor.precompress(app, u, false);
                } else if (type.startsWith("video/") && videos.incrementAndGet() <= 2) {
                    preVideos.add(u);
                    com.callx.app.utils.VideoCompressor.precompress(app, u,
                            com.callx.app.utils.VideoQualityPreferences.Quality.STANDARD);
                }
            });
        });
        final java.util.concurrent.FutureTask<ArrayList<String>> task = copyTask;
        new Thread(() -> {
            final long t0 = android.os.SystemClock.elapsedRealtime();
            task.run();
            final ArrayList<String> copied;
            try {
                copied = task.get();
            } catch (Exception e) {
                android.util.Log.w("ShareTiming", "copy failed", e);
                return;
            }
            android.util.Log.i("ShareTiming", "copy " + copied.size() + " file(s)="
                    + (android.os.SystemClock.elapsedRealtime() - t0) + "ms");
            runOnUiThread(() -> {
                if (isFinishing() || isDestroyed()) return;
                if (copied.isEmpty()) {
                    Toast.makeText(app, "File share nahi ho payi (folder, bahut badi ya unreadable). "
                            + "Folder ko ZIP karke bhejo.", Toast.LENGTH_LONG).show();
                    finish();
                    return;
                }
                int skipped = sources.size() - copied.size();
                if (skipped > 0) Toast.makeText(app, skipped + " item skip hue", Toast.LENGTH_LONG).show();
                shareUris = copied;
                updatePreUpload();
                updateSendButton();
                sendIfWaiting();
            });
            ShareStaging.cleanOld(app);   // after the result, so it never delays Send
        }, "share-copy").start();
    }

    /** v1709: set false to upload nothing before Send is tapped. */
    private static final boolean PRE_UPLOAD_VIDEO = true;

    /**
     * Videos start uploading while the user is still on this screen: with 2+ chats or one contact selected (those
     * are sent by the outbox, which reuses the upload) and only on an unmetered network. Main thread.
     */
    private void updatePreUpload() {
        if (!PRE_UPLOAD_VIDEO || shareSent || shareUris == null) return;
        final boolean outbox = selectedUids.size() >= 2
                || (selectedUids.size() == 1 && selectedUids.iterator().next().startsWith("u:"));
        if (!outbox) {
            cancelPreUpload();
        } else if (com.callx.app.sync.SharedVideoUpload.isUnmetered(this)) {
            for (String u : videoUris()) com.callx.app.sync.SharedVideoUpload.preUpload(this, u);
        }
    }

    private void cancelPreUpload() {
        for (String u : videoUris()) com.callx.app.sync.SharedVideoUpload.cancel(u);
    }

    /** At most 2, like the pre-compress. */
    private List<String> videoUris() {
        final List<String> out = new ArrayList<>();
        if (shareUris == null) return out;
        for (String u : shareUris) {
            final String type = getContentResolver().getType(android.net.Uri.parse(u));
            if (type != null && type.startsWith("video/") && out.size() < 2) out.add(u);
        }
        return out;
    }

    private Intent shareIntentFor(Object target) {
        Intent i;
        if (target instanceof User) {
            User u = (User) target;
            i = new Intent(this, ChatActivity.class);
            i.putExtra("partnerUid",   u.uid);
            i.putExtra("partnerName",  u.name     != null ? u.name     : "");
            i.putExtra("partnerPhoto", u.photoUrl != null ? u.photoUrl : "");
            i.putExtra("partnerThumb", u.thumbUrl != null ? u.thumbUrl : "");
        } else {
            Group g = (Group) target;
            i = new Intent(this, GroupChatActivity.class);
            i.putExtra("groupId",    g.id);
            i.putExtra("groupName",  g.name    != null ? g.name    : "");
            i.putExtra("groupPhoto", g.iconUrl != null ? g.iconUrl : "");
        }
        return i;
    }

    private void sendShare(List<User> users, List<Group> groups) {
        final List<Object> targets = new ArrayList<>();
        targets.addAll(users);
        targets.addAll(groups);
        if (targets.isEmpty()) {
            Toast.makeText(this, "Contact abhi load nahi hua, dobara select karo", Toast.LENGTH_SHORT).show();
            return;
        }
        final String typed = etShareCaption.getText().toString().trim();
        final ArrayList<String> uris = shareUris;
        // Files for one contact take the same service path, so the chat opens without waiting for the copy.
        // Offline or a single group: the chat screen sends, as before.
        final boolean oneContact = shareSources != null && users.size() == 1 && groups.isEmpty() && isOnline();
        final boolean background = oneContact || HeadlessShare.eligible(targets.size());
        // The service never waits for the copy: it finishes it.
        if (shareSources != null && uris == null && !background) {
            sendWhenReady = true;
            updateSendButton();
            return;
        }
        if (shareSources == null && typed.isEmpty()) {
            Toast.makeText(this, "Message khali hai", Toast.LENGTH_SHORT).show();
            return;
        }
        btnSend.setEnabled(false);
        shareSent = true;
        // 2+ chats: save the job, show clocks, open Chats. Checks, copy and queueing run behind it.
        if (background) {
            startShareJob(users, groups, typed);
            publishShareShortcuts(getApplicationContext(), targets);
            if (oneContact) openChat(shareIntentFor(users.get(0)));
            else openChatsTab();
            return;
        }
        cancelPreUpload();   // the chat screen uploads its own copy
        openChatsToSend(targets, uris, typed, uris, typed);
    }

    private void startShareJob(List<User> users, List<Group> groups, String typed) {
        final android.content.Context app = getApplicationContext();
        final ShareJobs.Job job = new ShareJobs.Job();
        job.id = java.util.UUID.randomUUID().toString();
        job.me = FirebaseUtils.getCurrentUid();
        job.text = typed;
        job.at = System.currentTimeMillis();
        job.hasFiles = shareSources != null;
        job.files = shareUris;
        job.users.addAll(users);
        job.groups.addAll(groups);
        if (job.hasFiles && job.files == null) ShareJobs.expectCopy(job.id, copyTask, copyArrivals);
        job.save(app);

        // Type from the share intent: asking the sender's provider here could block the tap.
        final String hint = getIntent().getStringExtra(ShareDispatch.EXTRA_TYPE);
        final String type = !job.hasFiles ? "text" : hint == null ? "file" : hint.startsWith("image/") ? "image"
                : hint.startsWith("video/") ? "video" : hint.startsWith("audio/") ? "audio" : "file";
        final String preview = "text".equals(type) ? "\uD83D\uDD12 Message"
                : "image".equals(type) ? "\uD83D\uDCF7 Photo" : "video".equals(type) ? "\uD83C\uDFAC Video"
                : "audio".equals(type) ? "\uD83C\uDFA4 Voice message" : "Attachment";
        for (User u : users) com.callx.app.utils.ShareRowState.pending(job.me, u.uid, preview, type, job.at);
        for (Group g : groups) {
            com.callx.app.utils.PendingGroupShares.pending(app, g.id, job.at, type, preview);
        }

        final Intent service = new Intent(this, ShareSendService.class).putExtra(ShareSendService.EXTRA_JOB, job.id);
        if (shareSources != null && job.files == null) {   // hand the read permission to the service
            ClipData clip = ClipData.newRawUri(null, shareSources.get(0));
            for (int k = 1; k < shareSources.size(); k++) clip.addItem(new ClipData.Item(shareSources.get(k)));
            service.setClipData(clip);
            service.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
        }
        ShareJobs.scheduleRetry(app, job.id);
        try {
            androidx.core.content.ContextCompat.startForegroundService(this, service);
        } catch (RuntimeException e) {
            android.util.Log.w("ShareTiming", "service not started", e);
            new Thread(() -> ShareJobs.run(app, job.id), "share-job").start();
        }
    }

    private boolean isOnline() {
        final android.net.ConnectivityManager cm =
                (android.net.ConnectivityManager) getSystemService(CONNECTIVITY_SERVICE);
        return cm != null && cm.getActiveNetwork() != null;
    }

    private void openChat(Intent chat) {
        if (isTaskRoot()) {   // Back should land on the chat list
            startActivities(new Intent[]{new Intent(this, MainActivity.class), chat});
        } else {
            startActivity(chat);
        }
        finish();
    }

    private void openChatsTab() {
        startActivity(new Intent(this, MainActivity.class)
                .putExtra("open_tab", "chats")
                .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP | Intent.FLAG_ACTIVITY_SINGLE_TOP));
        finish();
    }

    private void openChatsToSend(List<Object> targets, ArrayList<String> uris, String typed,
                                 ArrayList<String> userUris, String userCaption) {
        final List<Intent> intents = new ArrayList<>();
        final String job = java.util.UUID.randomUUID().toString();
        for (Object target : targets) {
            Intent i = shareIntentFor(target);
            final boolean person = target instanceof User;
            final ArrayList<String> files = person ? userUris : uris;
            final String text = person ? userCaption : typed;
            if (files == null) {
                i.putExtra(ShareDispatch.EXTRA_TEXT, text);
            } else {
                i.putStringArrayListExtra(ShareDispatch.EXTRA_URIS,
                        targets.size() == 1 ? files : tagged(files, job, targets.size()));
                if (!text.isEmpty()) i.putExtra(ShareDispatch.EXTRA_CAPTION, text);
            }
            intents.add(i);
        }
        ShareDispatch.queue(intents.subList(1, intents.size()));
        if (isTaskRoot()) {   // cold start from the share sheet: Back should land on the chat list
            startActivities(new Intent[]{new Intent(this, MainActivity.class), intents.get(0)});
        } else {
            startActivity(intents.get(0));
        }
        publishShareShortcuts(getApplicationContext(), targets);
        finish();
    }

    /** Same file for every chat; the tag lets the compressors do the work only once. */
    private static ArrayList<String> tagged(List<String> uris, String job, int chats) {
        final ArrayList<String> out = new ArrayList<>(uris.size());
        for (String u : uris) {
            out.add(android.net.Uri.parse(u).buildUpon()
                    .appendQueryParameter("share", job)
                    .appendQueryParameter("of", String.valueOf(chats))
                    .build().toString());
        }
        return out;
    }

    /** Makes the chats just used show up as Direct Share targets. Ids match the notification shortcuts. */
    private void publishShareShortcuts(android.content.Context app, List<Object> targets) {
        final String myUid = FirebaseUtils.getCurrentUid();
        final List<Intent> opens = new ArrayList<>();
        for (Object t : targets) opens.add(shareIntentFor(t).setAction(Intent.ACTION_VIEW));
        SHORTCUTS.execute(() -> {
            for (int n = 0; n < targets.size(); n++) {
                Object t = targets.get(n);
                String id, label, photo;
                if (t instanceof User) {
                    User u = (User) t;
                    id = "chat_" + (myUid.compareTo(u.uid) < 0 ? myUid + "_" + u.uid : u.uid + "_" + myUid);
                    label = u.name;
                    photo = u.thumbUrl != null && !u.thumbUrl.isEmpty() ? u.thumbUrl : u.photoUrl;
                } else {
                    Group g = (Group) t;
                    id = "group_" + g.id;
                    label = g.name;
                    photo = g.iconUrl;
                }
                androidx.core.graphics.drawable.IconCompat icon =
                        androidx.core.graphics.drawable.IconCompat.createWithResource(app, R.mipmap.ic_launcher);
                if (photo != null && !photo.isEmpty()) {
                    try {
                        icon = androidx.core.graphics.drawable.IconCompat.createWithBitmap(
                                Glide.with(app).asBitmap().load(photo).circleCrop().submit(128, 128)
                                        .get(3, java.util.concurrent.TimeUnit.SECONDS));
                    } catch (Exception ignored) { }
                }
                try {
                    androidx.core.content.pm.ShortcutManagerCompat.pushDynamicShortcut(app,
                            new androidx.core.content.pm.ShortcutInfoCompat.Builder(app, id)
                                    .setShortLabel(label == null || label.isEmpty() ? "CallX" : label)
                                    .setLongLived(true)
                                    .setIcon(icon)
                                    .setIntent(opens.get(n))
                                    .setCategories(java.util.Collections.singleton(ShareDispatch.CATEGORY))
                                    .build());
                } catch (Exception e) {
                    android.util.Log.w("ContactsActivity", "share shortcut failed", e);
                }
            }
        });
    }

    /**
     * v1377: second hop (Contacts -> ChatActivity). Heavy extras (base64 thumbs, media-items JSON) go through the
     * in-process ForwardHandoff instead of the Binder; ChatActivity.readIntentExtras() merges them back.
     */
    private void startChat(Intent i) {
        com.callx.app.utils.ForwardHandoff.offload(i);   // v1378: generic: heavy extras out, small ones stay
        startActivity(i);
    }

    private void openChatWithSingleForward(User u) {
        Intent i = new Intent(this, ChatActivity.class);
        i.putExtra("partnerUid",      u.uid);
        i.putExtra("partnerName",     u.name     != null ? u.name     : "");
        i.putExtra("partnerPhoto",    u.photoUrl != null ? u.photoUrl : "");
        i.putExtra("partnerThumb",    u.thumbUrl != null ? u.thumbUrl : "");
        i.putExtra("forwardText",     forwardText);
        i.putExtra("forwardType",     forwardType);
        i.putExtra("forwardMedia",    forwardMedia);
        i.putExtra("forwardFileName", forwardFileName);
        // Media E2E key rotation — see MediaForwardReEncryptor. Only
        // meaningful for a 1:1 target (openChatWithSingleForward), since
        // that's whose E2E session the new envelope gets wrapped through.
        if (forwardMediaKeyEnc != null && !forwardMediaKeyEnc.isEmpty()) {
            i.putExtra("forwardMediaKeyEnc",         forwardMediaKeyEnc);
            i.putExtra("forwardThumbnailUrl",        forwardThumbnailUrl);
            i.putExtra("forwardWasSentByMe",         forwardWasSentByMe);
            i.putExtra("forwardMediaLocalPath",      forwardMediaLocalPath);
            i.putExtra("forwardOriginalChatPartner", forwardOriginalChatPartner);
            i.putExtra("forwardOriginalMessageId",   forwardOriginalMessageId);
        }
        // ── Voice Caption on Photo — carry the voice clip + its own
        // key-rotation extras along with the photo forward (see
        // ChatActivity#forwardVoiceCaptionThen / MediaForwardReEncryptor#forwardVoiceClip).
        if (forwardVoiceUrl != null && !forwardVoiceUrl.isEmpty()) {
            i.putExtra("forwardVoiceUrl",       forwardVoiceUrl);
            i.putExtra("forwardVoiceKeyEnc",    forwardVoiceKeyEnc);
            i.putExtra("forwardVoiceDuration",  forwardVoiceDuration);
            i.putExtra("forwardVoiceLocalPath", forwardVoiceLocalPath);
            if (forwardMediaKeyEnc == null || forwardMediaKeyEnc.isEmpty()) {
                // Photo wasn't E2E but the voice clip still might be —
                // make sure the shared source-message extras are present.
                i.putExtra("forwardWasSentByMe",         forwardWasSentByMe);
                i.putExtra("forwardOriginalChatPartner", forwardOriginalChatPartner);
                i.putExtra("forwardOriginalMessageId",   forwardOriginalMessageId);
            }
        }
        // ── multi_media group forward — whole group or gallery-selected subset ──
        if (forwardMediaItemsJson != null && !forwardMediaItemsJson.isEmpty()) {
            i.putExtra("forwardMediaItemsJson", forwardMediaItemsJson);
            i.putExtra("forwardCaption",        forwardCaption);
        }
        // ── Reel share card extras — thumbnail + avatar ke liye zaroori ──
        if ("reel_share".equals(forwardType)) {
            if (forwardReelId              != null) i.putExtra("forwardReelId",              forwardReelId);
            if (forwardReelShareUrl        != null) i.putExtra("forwardReelShareUrl",        forwardReelShareUrl);
            if (forwardReelShareThumb      != null) i.putExtra("forwardReelShareThumb",      forwardReelShareThumb);
            if (forwardReelShareThumbBase64 != null) i.putExtra("forwardReelShareThumbBase64", forwardReelShareThumbBase64);
            if (forwardReelShareCaption    != null) i.putExtra("forwardReelShareCaption",    forwardReelShareCaption);
            if (forwardReelShareUsername   != null) i.putExtra("forwardReelShareUsername",   forwardReelShareUsername);
            if (forwardReelShareOwnerPhoto != null) i.putExtra("forwardReelShareOwnerPhoto", forwardReelShareOwnerPhoto);
        }
        i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        applyForwardMeta(i);
        startChat(i);
    }

    private void openChatWithMultiForward(User u) {
        Intent i = new Intent(this, ChatActivity.class);
        i.putExtra("partnerUid",       u.uid);
        i.putExtra("partnerName",      u.name     != null ? u.name     : "");
        i.putExtra("partnerPhoto",     u.photoUrl != null ? u.photoUrl : "");
        i.putExtra("partnerThumb",     u.thumbUrl != null ? u.thumbUrl : "");
        i.putStringArrayListExtra("forwardTexts",     forwardTexts);
        i.putStringArrayListExtra("forwardTypes",     forwardTypes);
        i.putStringArrayListExtra("forwardMedias",    forwardMedias);
        i.putStringArrayListExtra("forwardFileNames", forwardFileNames);
        i.putStringArrayListExtra("forwardMediaItemsJsonList", forwardMediaItemsJsonList);
        i.putStringArrayListExtra("forwardCaptionsList",       forwardCaptionsList);
        i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        applyForwardMeta(i);
        startChat(i);
    }

    /** Group counterpart of {@link #openChatWithSingleForward(User)} — same
     * payload, just routed to GroupChatActivity so multi_media forwards
     * into a group render as a proper gallery instead of dropping the
     * grouping (see GroupChatActivity#handleIncomingForward). */
    private void openGroupWithSingleForward(Group g) {
        Intent i = new Intent(this, GroupChatActivity.class);
        i.putExtra("groupId",         g.id);
        i.putExtra("groupName",       g.name    != null ? g.name    : "");
        i.putExtra("groupPhoto",      g.iconUrl != null ? g.iconUrl : "");
        i.putExtra("forwardText",     forwardText);
        i.putExtra("forwardType",     forwardType);
        i.putExtra("forwardMedia",    forwardMedia);
        i.putExtra("forwardFileName", forwardFileName);
        // Encrypted media / voice caption must be decrypted before it can be re-sent to a group.
        if ((forwardMediaKeyEnc != null && !forwardMediaKeyEnc.isEmpty())
                || (forwardVoiceKeyEnc != null && !forwardVoiceKeyEnc.isEmpty())) {
            i.putExtra("forwardMediaKeyEnc",         forwardMediaKeyEnc);
            i.putExtra("forwardVoiceKeyEnc",         forwardVoiceKeyEnc);
            i.putExtra("forwardVoiceLocalPath",      forwardVoiceLocalPath);
            i.putExtra("forwardWasSentByMe",         forwardWasSentByMe);
            i.putExtra("forwardMediaLocalPath",      forwardMediaLocalPath);
            i.putExtra("forwardOriginalChatPartner", forwardOriginalChatPartner);
            i.putExtra("forwardOriginalMessageId",   forwardOriginalMessageId);
        }
        // ── Voice Caption on Photo — groups don't E2E their media, so just
        // carry the plaintext voiceUrl/duration across, no key rotation ──
        if (forwardVoiceUrl != null && !forwardVoiceUrl.isEmpty()) {
            i.putExtra("forwardVoiceUrl",      forwardVoiceUrl);
            i.putExtra("forwardVoiceDuration", forwardVoiceDuration);
        }
        if (forwardMediaItemsJson != null && !forwardMediaItemsJson.isEmpty()) {
            i.putExtra("forwardMediaItemsJson", forwardMediaItemsJson);
            i.putExtra("forwardCaption",        forwardCaption);
        }
        i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        applyForwardMeta(i);
        startChat(i);
    }

    private void openGroupWithMultiForward(Group g) {
        Intent i = new Intent(this, GroupChatActivity.class);
        i.putExtra("groupId",    g.id);
        i.putExtra("groupName",  g.name    != null ? g.name    : "");
        i.putExtra("groupPhoto", g.iconUrl != null ? g.iconUrl : "");
        i.putStringArrayListExtra("forwardTexts",     forwardTexts);
        i.putStringArrayListExtra("forwardTypes",     forwardTypes);
        i.putStringArrayListExtra("forwardMedias",    forwardMedias);
        i.putStringArrayListExtra("forwardFileNames", forwardFileNames);
        i.putStringArrayListExtra("forwardMediaItemsJsonList", forwardMediaItemsJsonList);
        i.putStringArrayListExtra("forwardCaptionsList",       forwardCaptionsList);
        i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        applyForwardMeta(i);
        startChat(i);
    }

    private void loadFromRoom() {
        final String myUid = FirebaseAuth.getInstance().getCurrentUser() != null
                ? FirebaseUtils.getCurrentUid() : "";
        final android.content.Context app = getApplicationContext();
        IO.execute(() -> {   // v1376: shared executor (was a new never-shutdown thread per open)
            final List<User> roomUsers = roomUsers(app, myUid);
            if (roomUsers == null) return;
            runOnUiThread(() -> {
                if (userList.isEmpty()) {
                    userList.addAll(roomUsers);
                    rebuildAllContacts();
                }
            });
        });
    }

    private void loadFromFirebase() {
        if (FirebaseAuth.getInstance().getCurrentUser() == null) return;
        String myUid = FirebaseUtils.getCurrentUid();
        // v1377: cache refreshed < 2 min ago -> skip the reads (contacts + N+1 group reads on EVERY open)
        if (sUserCache != null && fresh(sUsersAt)) {
            if (!(sGroupCache != null && fresh(sGroupsAt))) loadGroupsFromFirebase(myUid);
            return;
        }
        FirebaseUtils.getContactsRef(myUid)
            .addListenerForSingleValueEvent(new ValueEventListener() {
                @Override public void onDataChange(@NonNull DataSnapshot snap) {
                    List<User> fbList = new ArrayList<>();
                    for (DataSnapshot c : snap.getChildren()) {
                        User u = c.getValue(User.class);
                        if (u == null) continue;
                        if (u.uid == null) u.uid = c.getKey();
                        if (myUid.equals(u.uid)) continue;
                        fbList.add(u);
                    }
                    if (fbList.isEmpty()) return;
                    sUserCache = fbList;
                    sUsersAt = android.os.SystemClock.elapsedRealtime();
                    if (sameUsers(userList, fbList)) return;   // v1376: identical to what is shown -> no clear/rebuild flicker
                    userList.clear();
                    userList.addAll(fbList);
                    rebuildAllContacts();
                }
                @Override public void onCancelled(@NonNull DatabaseError e) {}
            });
        if (!(sGroupCache != null && fresh(sGroupsAt))) loadGroupsFromFirebase(myUid);   // v1451: cache warmed at tap time
    }

    /** Loads the groups this user is a member of, so they can also be picked
     * as a forward destination (mirrors GroupsFragment's load pattern). */
    private void loadGroupsFromFirebase(String myUid) {
        fetchGroups(myUid, f -> { if (!isFinishing() && !isDestroyed()) applyFetchedGroups(f); });
    }

    // v1451: the group fetch is static + de-duplicated so the chat can start it the moment the user taps forward
    // (see warmForForward) and the screen that opens 1.6 s later finds the groups already cached. Main thread only.
    private static boolean sGroupsInFlight;
    private static final List<java.util.function.Consumer<List<Group>>> sGroupsWaiters = new ArrayList<>();

    private static void fetchGroups(String myUid, java.util.function.Consumer<List<Group>> cb) {
        if (cb != null) sGroupsWaiters.add(cb);
        if (sGroupsInFlight) return;               // one fetch serves the warm-up and the screen
        sGroupsInFlight = true;
        FirebaseUtils.getUserGroupsRef(myUid)
            .addListenerForSingleValueEvent(new ValueEventListener() {
                @Override public void onDataChange(@NonNull DataSnapshot snap) {
                    if (!snap.hasChildren()) { finishGroups(myUid, new ArrayList<>(), true); return; }
                    List<Group> fetched = new ArrayList<>();
                    final int[] pending = {(int) snap.getChildrenCount()};
                    for (DataSnapshot gSnap : snap.getChildren()) {
                        String gid = gSnap.getKey();
                        FirebaseUtils.getGroupsRef().child(gid)
                            .addListenerForSingleValueEvent(new ValueEventListener() {
                                @Override public void onDataChange(@NonNull DataSnapshot ds) {
                                    // CRASH FIX: fromSnapshot() instead of
                                    // ds.getValue(Group.class) directly — see
                                    // Group.java for why the raw call can throw.
                                    Group g = Group.fromSnapshot(ds);
                                    if (g != null) {
                                        if (g.id == null) g.id = ds.getKey();
                                        fetched.add(g);
                                    }
                                    if (--pending[0] == 0) finishGroups(myUid, fetched, true);
                                }
                                @Override public void onCancelled(@NonNull DatabaseError e) {
                                    if (--pending[0] == 0) finishGroups(myUid, fetched, true);
                                }
                            });
                    }
                }
                @Override public void onCancelled(@NonNull DatabaseError e) { finishGroups(myUid, null, false); }
            });
    }

    private static void finishGroups(String myUid, List<Group> fetched, boolean ok) {
        sGroupsInFlight = false;
        final List<java.util.function.Consumer<List<Group>>> w = new ArrayList<>(sGroupsWaiters);
        sGroupsWaiters.clear();
        if (!ok || fetched == null) return;
        if (myUid != null && myUid.equals(sCacheUid)) {   // account switched meanwhile: do not cache for the wrong user
            sGroupCache = fetched;
            sGroupsAt = android.os.SystemClock.elapsedRealtime();
        }
        for (java.util.function.Consumer<List<Group>> c : w) c.accept(fetched);
    }

    /**
     * v1451: called (reflectively, from the chat) the moment the user taps the quick-forward button. The neon animation
     * plays for 1.6 s before this screen opens, so that time loads the class, fills the user cache from Room and
     * fetches the groups: the screen then opens with everything cached. Cheap + idempotent (cache TTL, in-flight guard).
     */
    @androidx.annotation.Keep
    public static void warmForForward(final android.content.Context ctx) {
        prewarm(ctx);   // users from Room, off-main
        new android.os.Handler(android.os.Looper.getMainLooper()).post(() -> {
            try {
                if (FirebaseAuth.getInstance().getCurrentUser() == null) return;
                final String uid = FirebaseUtils.getCurrentUid();
                ensureCacheOwner(uid);
                if (sGroupCache != null && fresh(sGroupsAt)) return;
                fetchGroups(uid, null);
            } catch (Throwable ignored) { }
        });
    }

    private void applyFetchedGroups(List<Group> fetched) {
        sGroupCache = fetched;
        sGroupsAt = android.os.SystemClock.elapsedRealtime();
        if (sameGroups(groupList, fetched)) return;   // v1376: unchanged -> no rebuild
        groupList.clear();
        groupList.addAll(fetched);
        rebuildAllContacts();
    }

    // v1377: lowercase names computed ONCE per list rebuild (was a toLowerCase() per row per keystroke)
    private final ArrayList<String> allLower = new ArrayList<>();

    private void rebuildAllContacts() {
        allContacts.clear();
        allContacts.addAll(userList);
        allContacts.addAll(groupList);
        allLower.clear();
        final java.util.Locale loc = java.util.Locale.getDefault();
        for (Object t : allContacts) {
            final String n = (t instanceof User) ? ((User) t).name
                    : (t instanceof Group) ? ((Group) t).name : null;
            allLower.add(n != null ? n.toLowerCase(loc) : "");
        }
        filterContacts(etSearch.getText().toString().trim());
    }

    private void filterContacts(String query) {
        final List<Object> old = new ArrayList<>(filtered);
        filtered.clear();
        if (query.isEmpty()) {
            filtered.addAll(allContacts);
        } else {
            final String lq = query.toLowerCase(java.util.Locale.getDefault());
            for (int i = 0, n = allContacts.size(); i < n; i++) {
                if (allLower.get(i).contains(lq)) filtered.add(allContacts.get(i));
            }
        }
        // v1377: DiffUtil instead of notifyDataSetChanged() -> unchanged rows are not rebound (no avatar pipeline re-run)
        DiffUtil.calculateDiff(new DiffUtil.Callback() {
            @Override public int getOldListSize() { return old.size(); }
            @Override public int getNewListSize() { return filtered.size(); }
            @Override public boolean areItemsTheSame(int o, int n) { return keyOf(old.get(o)).equals(keyOf(filtered.get(n))); }
            @Override public boolean areContentsTheSame(int o, int n) {
                final Object a = old.get(o), b = filtered.get(n);
                if (a == b) return true;
                if (a instanceof User && b instanceof User) {
                    final User x = (User) a, y = (User) b;
                    return java.util.Objects.equals(x.name, y.name) && java.util.Objects.equals(x.photoUrl, y.photoUrl)
                            && java.util.Objects.equals(x.thumbUrl, y.thumbUrl) && x.avatarVersion == y.avatarVersion;
                }
                if (a instanceof Group && b instanceof Group) {
                    final Group x = (Group) a, y = (Group) b;
                    return java.util.Objects.equals(x.name, y.name) && java.util.Objects.equals(x.iconUrl, y.iconUrl);
                }
                return false;
            }
        }, false).dispatchUpdatesTo(adapter);
        updateEmpty();
    }

    private void enterDirectShare() {
        ((View) etSearch.getParent()).setVisibility(View.GONE);
        rv.setVisibility(View.GONE);
        if (getSupportActionBar() != null) getSupportActionBar().setTitle("\u2026");

        // The preview takes the space of the list: large thumbnail on top, caption below.
        final android.widget.LinearLayout bar = findViewById(R.id.ll_share_bar);
        bar.setOrientation(android.widget.LinearLayout.VERTICAL);
        final android.widget.LinearLayout.LayoutParams barLp =
                (android.widget.LinearLayout.LayoutParams) bar.getLayoutParams();
        barLp.height = 0;
        barLp.weight = 1;
        bar.setLayoutParams(barLp);
        final View thumb = findViewById(R.id.iv_share_thumb);
        ((ImageView) thumb).setScaleType(ImageView.ScaleType.FIT_CENTER);
        thumb.setLayoutParams(new android.widget.LinearLayout.LayoutParams(
                android.widget.LinearLayout.LayoutParams.MATCH_PARENT, 0, 1));
        final View captionBox = (View) etShareCaption.getParent();
        captionBox.setLayoutParams(new android.widget.LinearLayout.LayoutParams(
                android.widget.LinearLayout.LayoutParams.MATCH_PARENT,
                android.widget.LinearLayout.LayoutParams.WRAP_CONTENT));
        updateSendButton();
        // Deleted or unknown chat: fall back to the list.
        rv.postDelayed(() -> {
            if (directKey != null && directTarget() == null) leaveDirectShare();
        }, 5000);
    }

    private Object directTarget() {
        for (Object t : allContacts) if (directKey.equals(keyOf(t))) return t;
        return null;
    }

    /** Called whenever the contact list changes. */
    private void showDirectTarget() {
        final Object t = directTarget();
        if (t == null) return;
        if (getSupportActionBar() != null) {
            getSupportActionBar().setTitle(t instanceof User ? ((User) t).name : ((Group) t).name);
        }
        // Text / link needs no preview: straight to the chat with the text typed in.
        if (shareSources == null && !shareSent && !isFinishing()) {
            shareSent = true;
            final Intent chat = shareIntentFor(t)
                    .putExtra(ShareDispatch.EXTRA_DRAFT, etShareCaption.getText().toString());
            if (isTaskRoot()) {
                startActivities(new Intent[]{new Intent(this, MainActivity.class), chat});
            } else {
                startActivity(chat);
            }
            finish();
        }
    }

    private void leaveDirectShare() {
        if (isFinishing() || isDestroyed() || shareSent) return;
        Toast.makeText(this, "Chat nahi mila, list se chuno", Toast.LENGTH_LONG).show();
        selectedUids.remove(directKey);
        directKey = null;
        getIntent().removeExtra(ShareDispatch.EXTRA_PRESELECT);
        recreate();
    }

    private void updateEmpty() {
        if (directKey != null) {
            tvEmpty.setVisibility(View.GONE);
            rv.setVisibility(View.GONE);
            showDirectTarget();
            return;
        }
        tvEmpty.setVisibility(filtered.isEmpty() ? View.VISIBLE : View.GONE);
        rv.setVisibility(filtered.isEmpty() ? View.GONE : View.VISIBLE);
    }

    /** Read-only view over a mixed User/Group list for {@link MiscAvatarBinder#prefetch}. */
    private static MiscAvatarBinder.AvatarSource contactsAvatarSource(List<Object> list) {
        return new MiscAvatarBinder.AvatarSource() {
            @Override public String photo(int index) {
                Object t = list.get(index);
                if (t instanceof Group) return ((Group) t).iconUrl;
                User u = (User) t;
                return (u.thumbUrl != null && !u.thumbUrl.isEmpty()) ? u.thumbUrl : u.photoUrl;
            }
            @Override public long avatarVersion(int index) {
                Object t = list.get(index);
                return t instanceof Group ? 0L : ((User) t).avatarVersion;
            }
            @Override public int size() { return list.size(); }
        };
    }

    // ── Inline RecyclerView Adapter ───────────────────────────────────────
    private static class ContactsAdapter
            extends RecyclerView.Adapter<ContactsAdapter.VH> {

        interface OnToggle { void on(Object target, int pos); }

        private final List<Object> list;
        private final Set<String>  selectedUids;
        private final OnToggle     cb;

        ContactsAdapter(List<Object> list, Set<String> selectedUids, OnToggle cb) {
            this.list         = list;
            this.selectedUids = selectedUids;
            this.cb           = cb;
        }

        @NonNull @Override
        public VH onCreateViewHolder(@NonNull ViewGroup parent, int viewType) {
            View v = LayoutInflater.from(parent.getContext())
                .inflate(R.layout.item_member_select, parent, false);
            final VH vh = new VH(v);
            // v1377: listeners are bound ONCE per ViewHolder and read the current position (were 2 new lambdas per bind)
            final View.OnClickListener l = x -> {
                final int p = vh.getBindingAdapterPosition();
                if (p != RecyclerView.NO_POSITION && p < list.size()) cb.on(list.get(p), p);
            };
            vh.itemView.setOnClickListener(l);
            vh.cbSelect.setOnClickListener(l);
            return vh;
        }

        private static void applySelectionLook(VH h, boolean selected) {
            // v1377: touch alpha/background only when the state actually changed
            final int st = selected ? 1 : 0;
            if (h.lookState == st) return;
            h.lookState = st;
            h.itemView.setAlpha(selected ? 1.0f : 0.85f);
            if (selected) h.itemView.setBackgroundResource(android.R.color.holo_blue_light);
            else h.itemView.setBackground(null);
        }

        static final Object PAYLOAD_SELECTION = new Object();

        /** Selection-only partial rebind (checkbox + highlight) — skips the avatar pipeline entirely. */
        @Override
        public void onBindViewHolder(@NonNull VH h, int pos, @NonNull List<Object> payloads) {
            if (!payloads.isEmpty() && payloads.contains(PAYLOAD_SELECTION)) {
                boolean selected = !selectedUids.isEmpty() && selectedUids.contains(keyOf(list.get(pos)));
                h.cbSelect.setChecked(selected);
                applySelectionLook(h, selected);
                return;
            }
            super.onBindViewHolder(h, pos, payloads);
        }

        @Override
        public void onBindViewHolder(@NonNull VH h, int pos) {
            Object t = list.get(pos);
            boolean isGroup = t instanceof Group;
            String name      = isGroup ? ((Group) t).name      : ((User) t).name;
            String avatarUrl = isGroup ? ((Group) t).iconUrl
                              : (((User) t).thumbUrl != null && !((User) t).thumbUrl.isEmpty()
                                      ? ((User) t).thumbUrl : ((User) t).photoUrl);
            long avatarVersion = isGroup ? 0L : ((User) t).avatarVersion;
            h.tvName.setText(isGroup ? ("\uD83D\uDC65 " + (name != null ? name : "Group"))
                                      : (name != null ? name : "User"));

            // v1377: no key string-concat per bind when nothing is selected
            boolean selected = !selectedUids.isEmpty() && selectedUids.contains(keyOf(t));
            h.cbSelect.setChecked(selected);
            applySelectionLook(h, selected);   // highlight selected row

            // FIX (deep avatar pipeline): was Glide.load().override(96,96) with
            // no shared tier, no L2/L3, no recycle-aware cancel — see MiscAvatarBinder.
            MiscAvatarBinder.bind(h.ivAvatar.getContext(), h.ivAvatar,
                avatarUrl, avatarVersion, MiscAvatarBinder.ROW_TIER, R.drawable.ic_person);

            // No story ring here — this screen is only ever a "Forward to…"
            // destination picker (see class-level ContactsActivity usage),
            // not a browse/discover surface. The user already knows who
            // they're forwarding to, so the ring added no selection value —
            // just a per-row StatusCacheManager lookup + bitmap blit for
            // nothing. Keep the view GONE unconditionally.
            if (h.ivAvatarRing != null && h.ivAvatarRing.getVisibility() != View.GONE) {
                h.ivAvatarRing.setBackground(null);
                h.ivAvatarRing.setImageDrawable(null);
                h.ivAvatarRing.setVisibility(View.GONE);
            }

        }

        @Override public int getItemCount() { return list.size(); }

        @Override
        public void onViewRecycled(@NonNull VH h) {
            // FIX (Lifecycle-aware cancel): stop an in-flight request for a
            // row that just scrolled off screen.
            MiscAvatarBinder.cancel(h.ivAvatar.getContext(), h.ivAvatar);
        }

        static class VH extends RecyclerView.ViewHolder {
            ImageView ivAvatar;
            ImageView ivAvatarRing;
            TextView  tvName;
            CheckBox  cbSelect;
            // Ring dedupe guard (mirrors HomeFragment post-row / ChatActivity
            // header pattern) — RecyclerView rows get rebound on every
            // scroll/notify, so without this every bind would re-run
            // StatusCacheManager lookups + setBackground/setVisibility even
            // when nothing changed for that row.
            int lookState = -1;   // v1377: last applied selection look (-1 = none yet)
            String lastRingKey;
            int lastRingState = -1;
            VH(@NonNull View v) {
                super(v);
                ivAvatar     = v.findViewById(R.id.iv_avatar);
                ivAvatarRing = v.findViewById(R.id.iv_avatar_ring);
                tvName       = v.findViewById(R.id.tv_name);
                cbSelect     = v.findViewById(R.id.cb_select);
            }
        }
    }
}
