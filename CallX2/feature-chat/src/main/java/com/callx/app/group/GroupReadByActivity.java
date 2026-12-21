package com.callx.app.group;

import android.os.Bundle;
import android.view.*;
import android.widget.TextView;
import androidx.annotation.NonNull;
import androidx.appcompat.app.AppCompatActivity;
import androidx.appcompat.widget.Toolbar;
import androidx.recyclerview.widget.LinearLayoutManager;
import androidx.recyclerview.widget.RecyclerView;
import com.callx.app.chat.R;
import com.callx.app.utils.FirebaseUtils;
import com.google.firebase.auth.FirebaseAuth;
import com.google.firebase.database.*;
import java.util.*;

/**
 * GroupReadByActivity — full-screen "Message Info" for group messages.
 *
 * Shows three sections in a single RecyclerView (no ViewPager — avoids
 * inflating three separate RV instances):
 *   • 👁 Read by X    — members who opened the chat after this message
 *   • ✓✓ Delivered to Y — delivered but not yet opened
 *   • ⏳ Pending Z    — not yet delivered (maybe offline)
 *
 * Stays live via GroupMessageReadObserver while the activity is open — if a
 * member opens the group chat while you're watching this screen, their row
 * moves from "Delivered" to "Read" in real time.
 *
 * Extras required:
 *   EXTRA_GROUP_ID   — String
 *   EXTRA_MSG_ID     — String  (Firebase key of the message)
 *   EXTRA_MSG_TEXT   — String? (preview text, optional)
 *   EXTRA_TOTAL_OTHERS — int   (number of other members at send time)
 *   EXTRA_MEMBER_UIDS / EXTRA_MEMBER_NAMES — String[] (optional, v1124): the group chat screen's live member list,
 *       so the first frame already has names (avatars come from GroupMemberProfiles.seed()).
 *
 * Member names/photos: loaded once from groups/{groupId}/members.
 */
public class GroupReadByActivity extends AppCompatActivity {

    public static final String EXTRA_GROUP_ID     = "groupId";
    public static final String EXTRA_MSG_ID       = "msgId";
    public static final String EXTRA_MSG_TEXT     = "msgText";
    public static final String EXTRA_TOTAL_OTHERS = "totalOthers";
    public static final String EXTRA_MEMBER_UIDS  = "memberUids";
    public static final String EXTRA_MEMBER_NAMES = "memberNames";

    private String groupId, msgId, currentUid;
    private int totalOthers;

    // Member metadata loaded from Firebase
    private final Map<String, String> memberNames  = new HashMap<>();

    // Current state
    private Map<String, Long> readBy      = new HashMap<>();
    private Map<String, Long> deliveredBy = new HashMap<>();

    private GroupMessageReadObserver observer;

    // UI
    private SectionAdapter adapter;
    private TextView tvMsgPreview;
    private ValueEventListener membersListener;

    @Override protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_group_read_by);

        groupId     = getIntent().getStringExtra(EXTRA_GROUP_ID);
        msgId       = getIntent().getStringExtra(EXTRA_MSG_ID);
        totalOthers = getIntent().getIntExtra(EXTRA_TOTAL_OTHERS, 0);

        if (groupId == null || msgId == null || FirebaseAuth.getInstance().getCurrentUser() == null) {
            finish(); return;
        }
        currentUid = FirebaseUtils.getCurrentUid();

        Toolbar tb = findViewById(R.id.toolbar);
        setSupportActionBar(tb);
        if (getSupportActionBar() != null) {
            getSupportActionBar().setDisplayHomeAsUpEnabled(true);
            getSupportActionBar().setTitle("Message info");
        }

        tvMsgPreview = findViewById(R.id.tv_msg_preview);
        String preview = getIntent().getStringExtra(EXTRA_MSG_TEXT);
        if (tvMsgPreview != null && preview != null) tvMsgPreview.setText(preview);

        RecyclerView rv = findViewById(R.id.rv_read_by);
        rv.setLayoutManager(new LinearLayoutManager(this));
        com.callx.app.utils.RecyclerViewFrictionTuner.applyReducedFriction(rv);
        adapter = new SectionAdapter();
        rv.setAdapter(adapter);

        // v1124: first frame from the group chat screen's live maps — no waiting on groups/{id}/members.
        final String[] seedUids  = getIntent().getStringArrayExtra(EXTRA_MEMBER_UIDS);
        final String[] seedNames = getIntent().getStringArrayExtra(EXTRA_MEMBER_NAMES);
        if (seedUids != null && seedNames != null && seedUids.length == seedNames.length) {
            for (int i = 0; i < seedUids.length; i++)
                if (seedUids[i] != null) memberNames.put(seedUids[i], seedNames[i] != null ? seedNames[i] : "");
            if (!memberNames.isEmpty()) { startObserver(); rebuildList(); }
        }

        loadMembers();
    }

    private void loadMembers() {
        membersListener = new ValueEventListener() {
            @Override public void onDataChange(DataSnapshot snap) {
                final Set<String> live = new HashSet<>();
                for (DataSnapshot c : snap.getChildren()) {
                    String uid   = c.getKey();
                    Object nameO = c.child("name").getValue();
                    if (uid != null) {
                        live.add(uid);
                        // name may be "" for members added from contacts without a name -> resolved below.
                        // Never blank out a name the group chat screen already handed us.
                        final String n = nameO != null ? nameO.toString() : "";
                        final String old = memberNames.get(uid);
                        if (old == null || !n.isEmpty()) memberNames.put(uid, n);
                    }
                }
                if (!live.isEmpty()) memberNames.keySet().retainAll(live);   // members removed since the seed
                if (observer == null) startObserver();   // read/delivered ticks do not wait for avatars
                // groups/{id}/members never stored a photo (only name/role/addedAt) — that is why the rows had no
                // avatars. Resolve photo/thumb/version/name from users/{uid}, cached + parallel, then repaint.
                GroupMemberProfiles.resolve(getApplicationContext(), new ArrayList<>(memberNames.keySet()), () -> {
                    if (isDestroyed()) return;
                    rebuildList();
                });
            }
            @Override public void onCancelled(DatabaseError e) { if (observer == null) startObserver(); }
        };
        FirebaseUtils.getGroupsRef().child(groupId).child("members").addListenerForSingleValueEvent(membersListener);
    }

    private void startObserver() {
        observer = new GroupMessageReadObserver(groupId, msgId, (rb, db) -> {
            readBy      = rb != null ? rb : new HashMap<>();
            deliveredBy = db != null ? db : new HashMap<>();
            rebuildList();
        });
        observer.attach();
    }

    private String nameOf(String uid) {
        final String n = memberNames.get(uid);
        if (n != null && !n.isEmpty()) return n;
        final GroupMemberProfiles.P p = GroupMemberProfiles.get(uid);
        return p != null && p.name != null && !p.name.isEmpty() ? p.name : "Member";
    }

    // v1124: row-tier avatar URL per member, built once (not on every rebuild / bind). Re-built only if the
    // raw photo or version changed.
    private static final class RowUrl { String raw; long ver; String url; }
    private final Map<String, RowUrl> rowUrlMemo = new HashMap<>();

    private String rowUrlOf(String uid, GroupMemberProfiles.P p) {
        final String raw = p != null ? p.rowUrl() : null;
        if (raw == null) return null;
        RowUrl m = rowUrlMemo.get(uid);
        if (m == null || m.ver != p.avatarVersion || !raw.equals(m.raw)) {
            if (m == null) { m = new RowUrl(); rowUrlMemo.put(uid, m); }
            m.raw = raw; m.ver = p.avatarVersion;
            m.url = com.callx.app.cache.ChatAvatarBinder.rowUrl(getApplicationContext(), raw, p.avatarVersion);
        }
        return m.url;
    }

    // v1124: one Date + minute-bucketed label cache instead of new Date + SimpleDateFormat.format per row bind.
    private static final java.text.SimpleDateFormat TIME_FMT =
            new java.text.SimpleDateFormat("dd MMM, hh:mm a", java.util.Locale.getDefault());
    private final java.util.Date reuseDate = new java.util.Date();
    private final android.util.LongSparseArray<String> timeLabels = new android.util.LongSparseArray<>();

    private String timeLabel(Long ts) {
        if (ts == null || ts <= 0) return "Pending";
        final long bucket = ts / 60000L;
        String l = timeLabels.get(bucket);
        if (l == null) {
            reuseDate.setTime(ts);
            l = TIME_FMT.format(reuseDate);
            timeLabels.put(bucket, l);
        }
        return l;
    }

    private SectionAdapter.Row memberRow(String uid, Long ts, int tick) {
        final GroupMemberProfiles.P p = GroupMemberProfiles.get(uid);
        return new SectionAdapter.Row(SectionAdapter.TYPE_MEMBER, nameOf(uid),
                rowUrlOf(uid, p), ts, timeLabel(ts), tick, uid);
    }

    // v1125: observer ticks + the profile resolve callback often land in the same frame — one rebuild per frame.
    private boolean rebuildQueued;
    private final Runnable rebuildRunnable = () -> {
        rebuildQueued = false;
        if (!isDestroyed() && !isFinishing()) doRebuildList();
    };

    private void rebuildList() {
        if (rebuildQueued) return;
        rebuildQueued = true;
        final RecyclerView rv = findViewById(R.id.rv_read_by);
        if (rv != null) rv.postOnAnimation(rebuildRunnable); else rebuildRunnable.run();
    }

    private void doRebuildList() {
        List<SectionAdapter.Row> rows = new ArrayList<>();

        // ── Read section ──────────────────────────────────────────────────
        List<String> readUids = new ArrayList<>(readBy.keySet());
        readUids.remove(currentUid);
        rows.add(new SectionAdapter.Row(SectionAdapter.TYPE_HEADER,
                "👁 READ BY (" + readUids.size() + "/" + totalOthers + ")", null, null, null));
        if (readUids.isEmpty()) {
            rows.add(new SectionAdapter.Row(SectionAdapter.TYPE_EMPTY, "No one yet", null, null, null));
        } else {
            readUids.sort((a, b) -> Long.compare(readBy.getOrDefault(b, 0L), readBy.getOrDefault(a, 0L)));
            for (String uid : readUids) rows.add(memberRow(uid, readBy.get(uid), R.drawable.ic_chat_tick_read));
        }

        // ── Delivered section ─────────────────────────────────────────────
        List<String> deliveredUids = new ArrayList<>();
        for (String uid : deliveredBy.keySet())
            if (!readBy.containsKey(uid) && !uid.equals(currentUid)) deliveredUids.add(uid);

        rows.add(new SectionAdapter.Row(SectionAdapter.TYPE_HEADER,
                "✓✓ DELIVERED TO (" + deliveredUids.size() + ")", null, null, null));
        if (deliveredUids.isEmpty()) {
            rows.add(new SectionAdapter.Row(SectionAdapter.TYPE_EMPTY, "—", null, null, null));
        } else {
            for (String uid : deliveredUids) rows.add(memberRow(uid, deliveredBy.get(uid), R.drawable.ic_chat_tick_delivered));
        }

        // ── Pending section ────────────────────────────────────────────────
        List<String> pendingUids = new ArrayList<>();
        for (String uid : memberNames.keySet()) {
            if (!uid.equals(currentUid) && !readBy.containsKey(uid) && !deliveredBy.containsKey(uid))
                pendingUids.add(uid);
        }
        if (!pendingUids.isEmpty()) {
            rows.add(new SectionAdapter.Row(SectionAdapter.TYPE_HEADER,
                    "⏳ PENDING (" + pendingUids.size() + ")", null, null, null));
            for (String uid : pendingUids) rows.add(memberRow(uid, null, 0));
        }

        adapter.setRows(rows);
    }

    @Override protected void onDestroy() {
        super.onDestroy();
        if (observer != null) observer.detach();
    }

    @Override public boolean onOptionsItemSelected(MenuItem item) {
        if (item.getItemId() == android.R.id.home) { onBackPressed(); return true; }
        return super.onOptionsItemSelected(item);
    }

    // ── Flat-section RecyclerView adapter ────────────────────────────────

    static class SectionAdapter extends RecyclerView.Adapter<RecyclerView.ViewHolder> {

        static final int TYPE_HEADER = 0;
        static final int TYPE_MEMBER = 1;
        static final int TYPE_EMPTY  = 2;

        static class Row {
            final int type; final String label;
            /** Row-tier avatar URL (ChatAvatarBinder.rowUrl), null = no photo. */
            final String rowUrl;
            final Long timestamp; final String timeLabel; final Integer tickRes;
            final String uid;
            Row(int type, String label, String rowUrl, Long ts, Integer tick) {
                this(type, label, rowUrl, ts, null, tick, null);
            }
            Row(int type, String label, String rowUrl, Long ts, String timeLabel, Integer tick, String uid) {
                this.type = type; this.label = label; this.rowUrl = rowUrl;
                this.timestamp = ts; this.timeLabel = timeLabel; this.tickRes = tick; this.uid = uid;
            }
        }

        // Rows move between sections as ticks arrive live. Diffing keeps untouched rows (and their already
        // decoded avatars) as they are instead of rebinding the whole list on every tick.
        private static final androidx.recyclerview.widget.DiffUtil.ItemCallback<Row> DIFF =
                new androidx.recyclerview.widget.DiffUtil.ItemCallback<Row>() {
                    @Override public boolean areItemsTheSame(@NonNull Row a, @NonNull Row b) {
                        if (a.type != b.type) return false;
                        return a.type == TYPE_MEMBER ? java.util.Objects.equals(a.uid, b.uid)
                                : java.util.Objects.equals(a.label, b.label);
                    }
                    @Override public boolean areContentsTheSame(@NonNull Row a, @NonNull Row b) {
                        return java.util.Objects.equals(a.label, b.label)
                                && java.util.Objects.equals(a.rowUrl, b.rowUrl)
                                && java.util.Objects.equals(a.timeLabel, b.timeLabel)
                                && java.util.Objects.equals(a.tickRes, b.tickRes);
                    }
                };
        private final androidx.recyclerview.widget.AsyncListDiffer<Row> differ =
                new androidx.recyclerview.widget.AsyncListDiffer<>(this, DIFF);

        void setRows(List<Row> newRows) { differ.submitList(new ArrayList<>(newRows)); }

        @Override public int getItemViewType(int pos) { return differ.getCurrentList().get(pos).type; }
        @Override public int getItemCount() { return differ.getCurrentList().size(); }

        @NonNull @Override
        public RecyclerView.ViewHolder onCreateViewHolder(@NonNull ViewGroup p, int t) {
            LayoutInflater inf = LayoutInflater.from(p.getContext());
            if (t == TYPE_HEADER) {
                View v = inf.inflate(R.layout.item_message_info_header, p, false);
                return new HeaderVH(v);
            } else {
                View v = inf.inflate(R.layout.item_group_read_by_member, p, false);
                return new MemberVH(v);
            }
        }

        @Override public void onBindViewHolder(@NonNull RecyclerView.ViewHolder h, int pos) {
            Row row = differ.getCurrentList().get(pos);
            if (h instanceof HeaderVH) {
                ((HeaderVH) h).tvHeader.setText(row.label);
            } else if (h instanceof MemberVH) {
                ((MemberVH) h).bind(row);
            }
        }

        @Override public void onViewRecycled(@NonNull RecyclerView.ViewHolder h) {
            super.onViewRecycled(h);
            if (h instanceof MemberVH) ((MemberVH) h).avatar.cancel();
        }

        static class HeaderVH extends RecyclerView.ViewHolder {
            TextView tvHeader;
            HeaderVH(View v) { super(v); tvHeader = v.findViewById(R.id.tv_info_header); }
        }

        static class MemberVH extends RecyclerView.ViewHolder {
            final android.widget.ImageView ivAvatar;
            final com.callx.app.cache.RowAvatarTarget avatar;
            final TextView tvName, tvTime;
            final android.widget.ImageView ivTick;
            private int shownTick = -1;

            MemberVH(View v) {
                super(v);
                ivAvatar = v.findViewById(R.id.iv_avatar);
                avatar   = new com.callx.app.cache.RowAvatarTarget(ivAvatar, R.drawable.ic_person);
                tvName   = v.findViewById(R.id.tv_name);
                tvTime   = v.findViewById(R.id.tv_time);
                ivTick   = v.findViewById(R.id.iv_tick);
            }

            void bind(Row row) {
                tvName.setText(row.label);
                tvTime.setText(row.timeLabel);
                if (ivTick != null) {
                    final int tick = row.tickRes != null ? row.tickRes : 0;
                    if (tick != 0) {
                        ivTick.setVisibility(View.VISIBLE);
                        if (tick != shownTick) { ivTick.setImageResource(tick); shownTick = tick; }
                    } else {
                        ivTick.setVisibility(View.GONE);
                    }
                }
                // v1124: chat-list row pipeline (see RowAvatarTarget) — no Glide request, no CircleImageView shader.
                avatar.set(ivAvatar.getContext(), row.rowUrl);
            }
        }
    }
}
