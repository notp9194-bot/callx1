package com.callx.app.activities;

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

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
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

        // ── Handle ACTION_SEND from external apps (e.g. Instagram reel share) ──
        if (Intent.ACTION_SEND.equals(getIntent().getAction())) {
            String sharedText = getIntent().getStringExtra(Intent.EXTRA_TEXT);
            if (sharedText != null && !sharedText.isEmpty()) {
                java.util.regex.Matcher urlMatcher = java.util.regex.Pattern
                        .compile("https?://[^\\s]+").matcher(sharedText);
                String url = urlMatcher.find() ? urlMatcher.group() : null;
                boolean isInstagramReel = url != null
                        && (url.contains("instagram.com/reel/")
                        || url.contains("instagram.com/reels/")
                        || (url.contains("instagram.com/p/")
                                && sharedText.toLowerCase().contains("reel")));
                if (isInstagramReel) {
                    forwardType  = "reel_share";
                    forwardText  = sharedText;   // full text incl. URL; ChatActivity will parse
                    forwardMedia = null;
                } else {
                    forwardType  = "text";
                    forwardText  = sharedText;
                    forwardMedia = null;
                }
            }
        }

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

        rv.setLayoutManager(new LinearLayoutManager(this));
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

        loadFromRoom();
        loadFromFirebase();
    }

    private static String keyOf(Object target) {
        if (target instanceof User)  return "u:" + ((User) target).uid;
        if (target instanceof Group) return "g:" + ((Group) target).id;
        return "";
    }

    private void onTargetToggled(Object target) {
        String key = keyOf(target);
        if (selectedUids.contains(key)) {
            selectedUids.remove(key);
        } else {
            selectedUids.add(key);
        }
        // PERF: only the tapped row changed — rebinding the whole list (avatars included) on every tap is wasted work.
        int pos = filtered.indexOf(target);
        if (pos >= 0) adapter.notifyItemChanged(pos, ContactsAdapter.PAYLOAD_SELECTION);
        else adapter.notifyDataSetChanged();
        updateSendButton();
    }

    private void updateSendButton() {
        int count = selectedUids.size();
        if (count == 0) {
            btnSend.setVisibility(View.GONE);
            tvSendCount.setVisibility(View.GONE);
        } else {
            btnSend.setVisibility(View.VISIBLE);
            tvSendCount.setVisibility(View.VISIBLE);
            btnSend.setText("Send (" + count + ")");
            int msgCount = isMultiForward ? forwardTexts.size() : 1;
            tvSendCount.setText(msgCount + " message" + (msgCount > 1 ? "s" : "") +
                    " → " + count + " contact" + (count > 1 ? "s" : ""));
        }
    }

    // ── Forward meta (v1044): everything the receiving chat needs so the forwarded bubble is correct from frame 1 ──
    private static final String[] FORWARD_META_KEYS = {
            "forwardBlurHash", "forwardMediaWidth", "forwardMediaHeight", "forwardDuration",
            "forwardFileSize", "forwardInlineThumbB64", "forwardThumbnailUrl", "forwardFileName",
            "forwardOriginalChatPartner", "forwardItemMetaList", "forwardPollJsonList"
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
        startActivity(i);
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
        startActivity(i);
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
        startActivity(i);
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
        startActivity(i);
    }

    private void loadFromRoom() {
        String myUid = FirebaseAuth.getInstance().getCurrentUser() != null
                ? FirebaseUtils.getCurrentUid() : "";
        AppDatabase db = AppDatabase.getInstance(getApplicationContext());
        Executors.newSingleThreadExecutor().execute(() -> {
            List<UserEntity> cached = db.userDao().getAllUsersSync();
            if (cached == null || cached.isEmpty()) return;
            List<User> roomUsers = new ArrayList<>();
            for (UserEntity e : cached) {
                if (myUid.equals(e.uid)) continue;
                User u = new User();
                u.uid      = e.uid;
                u.name     = e.name;
                u.photoUrl = e.photoUrl;
                u.thumbUrl = e.thumbUrl;
                roomUsers.add(u);
            }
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
                    userList.clear();
                    userList.addAll(fbList);
                    rebuildAllContacts();
                }
                @Override public void onCancelled(@NonNull DatabaseError e) {}
            });
        loadGroupsFromFirebase(myUid);
    }

    /** Loads the groups this user is a member of, so they can also be picked
     * as a forward destination (mirrors GroupsFragment's load pattern). */
    private void loadGroupsFromFirebase(String myUid) {
        FirebaseUtils.getUserGroupsRef(myUid)
            .addListenerForSingleValueEvent(new ValueEventListener() {
                @Override public void onDataChange(@NonNull DataSnapshot snap) {
                    if (!snap.hasChildren()) return;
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
                                    if (--pending[0] == 0) {
                                        groupList.clear();
                                        groupList.addAll(fetched);
                                        rebuildAllContacts();
                                    }
                                }
                                @Override public void onCancelled(@NonNull DatabaseError e) {
                                    if (--pending[0] == 0) {
                                        groupList.clear();
                                        groupList.addAll(fetched);
                                        rebuildAllContacts();
                                    }
                                }
                            });
                    }
                }
                @Override public void onCancelled(@NonNull DatabaseError e) {}
            });
    }

    private void rebuildAllContacts() {
        allContacts.clear();
        allContacts.addAll(userList);
        allContacts.addAll(groupList);
        filterContacts(etSearch.getText().toString().trim());
    }

    private void filterContacts(String query) {
        filtered.clear();
        if (query.isEmpty()) {
            filtered.addAll(allContacts);
        } else {
            String lq = query.toLowerCase(java.util.Locale.getDefault());
            for (Object t : allContacts) {
                String name = (t instanceof User) ? ((User) t).name
                            : (t instanceof Group) ? ((Group) t).name : null;
                if (name != null && name.toLowerCase(
                        java.util.Locale.getDefault()).contains(lq)) {
                    filtered.add(t);
                }
            }
        }
        adapter.notifyDataSetChanged();
        updateEmpty();
    }

    private void updateEmpty() {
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

        interface OnToggle { void on(Object target); }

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
            return new VH(v);
        }

        static final Object PAYLOAD_SELECTION = new Object();

        /** Selection-only partial rebind (checkbox + highlight) — skips the avatar pipeline entirely. */
        @Override
        public void onBindViewHolder(@NonNull VH h, int pos, @NonNull List<Object> payloads) {
            if (!payloads.isEmpty() && payloads.contains(PAYLOAD_SELECTION)) {
                boolean selected = selectedUids.contains(keyOf(list.get(pos)));
                h.cbSelect.setChecked(selected);
                h.itemView.setAlpha(selected ? 1.0f : 0.85f);
                h.itemView.setBackgroundResource(selected
                        ? android.R.color.holo_blue_light
                        : android.R.color.transparent);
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
            String key = keyOf(t);

            h.tvName.setText(isGroup ? ("\uD83D\uDC65 " + (name != null ? name : "Group"))
                                      : (name != null ? name : "User"));

            boolean selected = selectedUids.contains(key);
            h.cbSelect.setChecked(selected);
            // Highlight selected row
            h.itemView.setAlpha(selected ? 1.0f : 0.85f);
            h.itemView.setBackgroundResource(selected
                    ? android.R.color.holo_blue_light
                    : android.R.color.transparent);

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

            h.itemView.setOnClickListener(v -> cb.on(t));
            h.cbSelect.setOnClickListener(v -> cb.on(t));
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
