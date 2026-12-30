package com.callx.app.chatlist;

import android.content.Context;
import android.content.SharedPreferences;
import android.os.Handler;
import android.os.Looper;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import com.callx.app.db.AppDatabase;
import com.callx.app.db.entity.GroupEntity;
import com.callx.app.models.Group;
import com.callx.app.models.User;
import com.callx.app.utils.AppBgExecutor;
import com.callx.app.utils.FirebaseUtils;
import com.google.firebase.database.ChildEventListener;
import com.google.firebase.database.DataSnapshot;
import com.google.firebase.database.DatabaseError;
import com.google.firebase.database.DatabaseReference;
import com.callx.app.utils.PushNotify;
import com.google.firebase.database.ValueEventListener;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Feeds the user's groups into the unified Chats list.
 *
 * This is the data layer of the old Groups tab, moved out of the Fragment so
 * ChatsFragment can merge group rows with 1:1 rows in a single list:
 *   • Room first (instant, offline) → then Firebase membership ChildEventListener
 *     + one narrow ValueEventListener per group (only that row is replaced when
 *     a group changes — same as before).
 *   • Pin / archive stay viewer-local in the SAME SharedPreferences file the
 *     Groups tab used ("group_list_settings"), so existing pins/archives survive.
 *   • Each group is exposed as a User-shaped row (uid = "g:" + groupId,
 *     isGroup = true) so ChatListAdapter's canvas row, selection, pin, search
 *     and diffing are reused as-is. Real user uids can never collide with the
 *     "g:" prefix.
 *
 * All public methods must be called on the main thread. The listener is always
 * invoked on the main thread.
 */
public final class GroupChatListSource {

    public static final String UID_PREFIX = "g:";

    public interface Listener {
        /** Fresh, fully-built row list (new User instances — safe for DiffUtil). */
        void onGroupRowsChanged(@NonNull List<User> rows);
    }

    private static final String PREFS = "group_list_settings";
    private static final String KEY_PINNED = "pinned";
    private static final String KEY_ARCHIVED = "archived";
    /** Muted group ids — read by MainActivity so the Chats badge skips them. */
    private static final String KEY_MUTED_IDS = "muted_ids";

    private final Context appContext;
    private final Listener listener;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final SharedPreferences prefs;

    private final Map<String, Group> groups = new HashMap<>();
    private final Set<String> activeGroupIds = new HashSet<>();
    private final Map<String, DatabaseReference> groupRefs = new HashMap<>();
    // v1142: one narrow ChildEventListener per group (+ one first full read) instead of a whole-node ValueEventListener.
    private final Map<String, ChildEventListener> groupChildListeners = new HashMap<>();
    private final Map<String, ValueEventListener> groupFirstListeners = new HashMap<>();
    private final Set<String> groupReady = new HashSet<>();
    private final Map<String, Long> memberKidCount = new HashMap<>();

    // v1143: summary path. groupSummary/{gid} (tiny, server-written) + ONE listener on userGroupMeta/{me} for the
    // unread/muted of ALL groups, instead of a listener on the whole groups/{gid} node per group (members, presence,
    // audit log, everybody's unread counter ...). Groups with no groupSummary yet (not backfilled) or when the new
    // nodes are not readable fall back to the v1142 path, so deploy order can never blank the list.
    private final Map<String, DatabaseReference> summaryRefs = new HashMap<>();
    private final Map<String, ValueEventListener> summaryListeners = new HashMap<>();
    private final Set<String> summaryGroupIds = new HashSet<>();
    private final Map<String, Long> metaUnread = new HashMap<>();
    private final Set<String> metaMuted = new HashSet<>();
    private ChildEventListener metaListener;
    private ValueEventListener metaFirstListener;
    private DatabaseReference metaRef;
    private boolean metaReady;
    private boolean legacyOnly;

    private ChildEventListener membershipListener;
    private DatabaseReference userGroupsRef;
    private boolean started;
    private boolean stopped;
    private boolean roomLoaded;

    // Coalesces bursts (e.g. N groups all firing their first value event at
    // app start) into a single list rebuild + single DiffUtil pass.
    private static final long EMIT_DEBOUNCE_MS = 60L;
    private final Runnable emitRunnable = this::emitNow;
    private boolean emitScheduled;

    // Field on purpose: SharedPreferences holds its listeners weakly.
    private final SharedPreferences.OnSharedPreferenceChangeListener pendingListener = (p, key) -> scheduleEmit();

    public GroupChatListSource(@NonNull Context context, @NonNull Listener listener) {
        this.appContext = context.getApplicationContext();
        this.listener = listener;
        this.prefs = appContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

    // ─────────────────────────────────────────────────────────────────────
    // Lifecycle
    // ─────────────────────────────────────────────────────────────────────

    /** Idempotent. Loads Room cache, then attaches the live Firebase listeners. */
    public void start() {
        if (started || stopped) return;
        String uid = FirebaseUtils.getCurrentUid();
        if (uid == null || uid.isEmpty()) return;
        started = true;
        loadFromRoom();
        com.callx.app.utils.PendingGroupShares.prefs(appContext)
                .registerOnSharedPreferenceChangeListener(pendingListener);
        attachMetaListener(uid);          // v1143: before membership, so its burst lands first
        attachMembershipListener(uid);
    }

    public void stop() {
        stopped = true;
        started = false;
        com.callx.app.utils.PendingGroupShares.prefs(appContext)
                .unregisterOnSharedPreferenceChangeListener(pendingListener);
        hasEmitted = false;
        main.removeCallbacks(emitRunnable);
        emitScheduled = false;
        if (userGroupsRef != null && membershipListener != null) {
            userGroupsRef.removeEventListener(membershipListener);
        }
        userGroupsRef = null;
        membershipListener = null;
        if (metaRef != null) {
            if (metaListener != null) metaRef.removeEventListener(metaListener);
            if (metaFirstListener != null) metaRef.removeEventListener(metaFirstListener);
        }
        metaRef = null; metaListener = null; metaFirstListener = null;
        metaReady = false; legacyOnly = false;
        metaUnread.clear(); metaMuted.clear();
        for (String id : new ArrayList<>(summaryRefs.keySet())) detachGroup(id);
        summaryGroupIds.clear();
        for (String id : new ArrayList<>(groupRefs.keySet())) detachGroup(id);
        groupRefs.clear();
        groupChildListeners.clear();
        groupFirstListeners.clear();
        groupReady.clear();
        memberKidCount.clear();
    }

    // ─────────────────────────────────────────────────────────────────────
    // Room (cold-start paint)
    // ─────────────────────────────────────────────────────────────────────

    private void loadFromRoom() {
        AppBgExecutor.execute(() -> {
            List<GroupEntity> cached;
            try {
                cached = AppDatabase.getInstance(appContext).groupDao().getAllGroupsSync();
            } catch (Exception e) {
                main.post(() -> { roomLoaded = true; if (!groups.isEmpty()) scheduleEmit(); });   // never block emits
                return;
            }
            if (cached == null || cached.isEmpty()) {
                main.post(() -> { roomLoaded = true; if (!groups.isEmpty()) scheduleEmit(); });
                return;
            }
            final List<Group> restored = new ArrayList<>();
            for (GroupEntity e : cached) {
                if (e.id == null || e.id.isEmpty()) continue;
                Group g = new Group();
                g.id = e.id;
                g.name = e.name;
                g.description = e.description;
                g.iconUrl = e.iconUrl;
                g.createdBy = e.createdBy;
                g.lastMessage = e.lastMessage;
                g.lastSenderName = e.lastSenderName;
                g.lastMessageAt = e.lastMessageAt;
                g.lastMessageType = e.lastMessageType;
                g.lastMessageStatus = e.lastMessageStatus;
                g.lastMessageSenderUid = e.lastMessageSenderUid;
                g.lastMessageId = e.lastMessageId;
                String me = FirebaseUtils.getCurrentUid();
                if (e.unread != null && me != null) g.unread.put(me, e.unread);
                g.localMuted = Boolean.TRUE.equals(e.muted);
                restored.add(g);
            }
            // v1004: decode the top group avatars into the row caches NOW (bg thread) so the rows paint with their
            // photo, not the group placeholder + late pop-in. Same pipeline/url/size the row bind uses.
            try {
                if (com.callx.app.utils.AppThermalManager.get(appContext).canBackgroundPreload()) {
                    int n = 0;
                    for (Group g : restored) {
                        if (g.iconUrl == null || g.iconUrl.isEmpty()) continue;
                        // v1117: the first rows are on the first frame -> HIGH priority + the group row key
                        // (GROUP_ROW_VERSION), so the bind's synchronous peek hits instead of drawing a placeholder.
                        if (n < 8) com.callx.app.cache.ChatAvatarBinder.warmRowHigh(appContext, g.iconUrl,
                                com.callx.app.cache.ChatAvatarBinder.GROUP_ROW_VERSION);
                        else com.callx.app.cache.ChatAvatarBinder.warmRow(appContext, g.iconUrl,
                                com.callx.app.cache.ChatAvatarBinder.GROUP_ROW_VERSION);
                        if (++n >= 14) break;
                    }
                }
            } catch (Throwable ignored) { }
            main.post(() -> {
                if (stopped) return;
                roomLoaded = true;
                // Live data that already arrived wins over the (older) Room copy.
                for (Group g : restored) {
                    if (!groups.containsKey(g.id)) groups.put(g.id, g);
                }
                scheduleEmit();
            });
        });
    }

    // Last persisted signature per group — skips redundant Room writes when a
    // Firebase event carries nothing the list row actually stores.
    private final Map<String, String> savedSig = new HashMap<>();

    private void saveGroup(Group g) {
        if (g == null || g.id == null) return;
        String sigUid = FirebaseUtils.getCurrentUid();
        Long sigUnread = (g.unread == null || sigUid == null) ? null : g.unread.get(sigUid);
        String sig = g.name + '\u0001' + g.description + '\u0001' + g.iconUrl + '\u0001'
                + g.lastMessage + '\u0001' + g.lastSenderName + '\u0001' + g.lastMessageAt
                + '\u0001' + g.lastMessageType + '\u0001' + g.lastMessageStatus
                + '\u0001' + g.lastMessageSenderUid + '\u0001' + g.lastMessageId
                + '\u0001' + sigUnread + '\u0001' + g.localMuted;
        if (sig.equals(savedSig.get(g.id))) return;
        savedSig.put(g.id, sig);
        final GroupEntity e = new GroupEntity();
        e.id = g.id;
        e.name = g.name;
        e.description = g.description;
        e.iconUrl = g.iconUrl;
        e.createdBy = g.createdBy;
        e.lastMessage = g.lastMessage;
        e.lastSenderName = g.lastSenderName;
        e.lastMessageAt = g.lastMessageAt;
        e.lastMessageType = g.lastMessageType;
        e.lastMessageStatus = g.lastMessageStatus;
        e.lastMessageSenderUid = g.lastMessageSenderUid;
        e.lastMessageId = g.lastMessageId;
        String uid = FirebaseUtils.getCurrentUid();
        Long u = (g.unread == null || uid == null) ? null : g.unread.get(uid);
        e.unread = u == null ? 0L : u;
        e.muted = g.localMuted;
        AppBgExecutor.execute(() -> {
            try { AppDatabase.getInstance(appContext).groupDao().insertGroup(e); }
            catch (Exception ignored) { }
        });
    }

    // ─────────────────────────────────────────────────────────────────────
    // Firebase
    // ─────────────────────────────────────────────────────────────────────

    private void attachMembershipListener(String uid) {
        userGroupsRef = FirebaseUtils.getUserGroupsRef(uid);
        membershipListener = new ChildEventListener() {
            @Override public void onChildAdded(@NonNull DataSnapshot snap, String prev) {
                String id = snap.getKey();
                if (id == null || id.isEmpty()) return;
                activeGroupIds.add(id);
                attachGroup(id);
            }
            @Override public void onChildChanged(@NonNull DataSnapshot snap, String prev) {
                String id = snap.getKey();
                if (id == null || id.isEmpty()) return;
                activeGroupIds.add(id);
                attachGroup(id);
            }
            @Override public void onChildRemoved(@NonNull DataSnapshot snap) {
                String id = snap.getKey();
                if (id == null) return;
                activeGroupIds.remove(id);
                detachGroup(id);
                removeLocal(id, true);
            }
            @Override public void onChildMoved(@NonNull DataSnapshot snap, String prev) { }
            @Override public void onCancelled(@NonNull DatabaseError error) { }
        };
        userGroupsRef.addChildEventListener(membershipListener);

        // One small membership snapshot prunes stale Room-restored rows
        // (groups the user was removed from while the app was closed).
        userGroupsRef.addListenerForSingleValueEvent(new ValueEventListener() {
            @Override public void onDataChange(@NonNull DataSnapshot snap) {
                if (stopped) return;
                activeGroupIds.clear();
                for (DataSnapshot child : snap.getChildren()) {
                    if (child.getKey() != null) activeGroupIds.add(child.getKey());
                }
                boolean changed = groups.keySet().removeIf(id -> !activeGroupIds.contains(id));
                if (changed) scheduleEmit();
            }
            @Override public void onCancelled(@NonNull DatabaseError error) { }
        });
    }

    /**
     * v1142 PERF: this used to be ONE whole-node ValueEventListener per group on groups/{gid}. That node also carries
     * memberPresence (written by a Cloud Function on every member's online/lastSeen/photo change), the per-member
     * unread map (every message bumps N counters), members, admins, auditLog, joinRequests, groupSettings ... so each
     * of those writes, from ANY member, re-ran Group.fromSnapshot (reflection + 4 map rebuilds + "no setter" log lines
     * for every unknown key) on the main thread of EVERY member's Chats tab, then a string-concat signature, then a
     * full rows rebuild for all groups — to change nothing the row shows.
     *
     * Now: ONE first full read (same parse as before, once per group) establishes the row state; afterwards a
     * ChildEventListener applies only the keys a row actually draws (name, iconUrl, last*, unread/{me},
     * mutedBy/{me}, member count). memberPresence / auditLog / joinRequests / groupSettings / admins events return
     * at the key switch: no parse, no allocation, no Room signature, no emit.
     */
    private void attachGroup(String groupId) {
        if (groupRefs.containsKey(groupId) || summaryRefs.containsKey(groupId)) return;
        if (legacyOnly) { attachLegacyGroup(groupId); return; }
        final DatabaseReference sref = FirebaseUtils.getGroupSummaryRef(groupId);
        ValueEventListener sl = new ValueEventListener() {
            @Override public void onDataChange(@NonNull DataSnapshot snap) {
                if (stopped || !activeGroupIds.contains(groupId)) return;
                if (!snap.hasChild("v")) {
                    // Not backfilled / partial node: keep reading the whole group like v1142 until the summary is complete.
                    summaryGroupIds.remove(groupId);
                    attachLegacyGroup(groupId);
                    return;
                }
                if (groupRefs.containsKey(groupId)) detachLegacy(groupId);   // summary became available -> narrow path
                applySummary(groupId, snap);
            }
            @Override public void onCancelled(@NonNull DatabaseError error) {
                // e.g. rules for groupSummary not deployed yet: never leave the row without live data.
                if (!stopped && activeGroupIds.contains(groupId)) { summaryGroupIds.remove(groupId); attachLegacyGroup(groupId); }
            }
        };
        summaryRefs.put(groupId, sref);
        summaryListeners.put(groupId, sl);
        sref.addValueEventListener(sl);
    }

    private static String strOf(DataSnapshot s) { Object v = s.getValue(); return v instanceof String ? (String) v : null; }
    private static Long numOf(DataSnapshot s) { Object v = s.getValue(); return v instanceof Number ? ((Number) v).longValue() : null; }

    /** groupSummary/{gid} -> row model (only what a row draws). Emits/saves only on a real change. */
    private void applySummary(String gid, DataSnapshot s) {
        Group g = groups.get(gid);
        boolean changed = false;
        if (g == null) { g = newSkeleton(gid); changed = true; }
        final String name = strOf(s.child("name")), desc = strOf(s.child("description")), icon = strOf(s.child("iconUrl"));
        final String adminUid = strOf(s.child("adminUid")), createdBy = strOf(s.child("createdBy"));
        final String lm = strOf(s.child("lastMessage")), lsn = strOf(s.child("lastSenderName"));
        final String lmt = strOf(s.child("lastMessageType")), lms = strOf(s.child("lastMessageStatus"));
        final String lmsu = strOf(s.child("lastMessageSenderUid")), lmid = strOf(s.child("lastMessageId"));
        final Long createdAt = numOf(s.child("createdAt")), lmAt = numOf(s.child("lastMessageAt"));
        final Long mc = numOf(s.child("memberCount"));
        final int cnt = mc == null ? -1 : (int) Math.max(0L, mc);
        changed |= !java.util.Objects.equals(g.name, name);                 g.name = name;
        changed |= !java.util.Objects.equals(g.description, desc);          g.description = desc;
        changed |= !java.util.Objects.equals(g.iconUrl, icon);              g.iconUrl = icon;
        changed |= !java.util.Objects.equals(g.adminUid, adminUid);         g.adminUid = adminUid;
        changed |= !java.util.Objects.equals(g.createdBy, createdBy);       g.createdBy = createdBy;
        changed |= !java.util.Objects.equals(g.createdAt, createdAt);       g.createdAt = createdAt;
        changed |= !java.util.Objects.equals(g.lastMessage, lm);            g.lastMessage = lm;
        changed |= !java.util.Objects.equals(g.lastSenderName, lsn);        g.lastSenderName = lsn;
        changed |= !java.util.Objects.equals(g.lastMessageType, lmt);       g.lastMessageType = lmt;
        changed |= !java.util.Objects.equals(g.lastMessageStatus, lms);     g.lastMessageStatus = lms;
        changed |= !java.util.Objects.equals(g.lastMessageSenderUid, lmsu); g.lastMessageSenderUid = lmsu;
        changed |= !java.util.Objects.equals(g.lastMessageId, lmid);        g.lastMessageId = lmid;
        changed |= !java.util.Objects.equals(g.lastMessageAt, lmAt);        g.lastMessageAt = lmAt;
        changed |= g.summaryMemberCount != cnt;                             g.summaryMemberCount = cnt;
        summaryGroupIds.add(gid);
        // First summary of a group that was shown from Room / v1142 data: always (re)save + emit once, like the old first read.
        final boolean first = groupReady.add(gid);
        if (metaReady) changed |= applyMeta(gid, g);   // otherwise keep the Room-restored unread/mute until meta lands
        if (changed || first) {
            saveGroup(g);
            scheduleEmit();
        }
    }

    /** Applies userGroupMeta/{me}/{gid} (absent == unread 0, unmuted) to a summary-mode group. */
    private boolean applyMeta(String gid, Group g) {
        final String me = FirebaseUtils.getCurrentUid();
        if (me == null) return false;
        final Long nv = metaUnread.get(gid);
        final long newU = nv == null ? 0L : Math.max(0L, nv);
        final boolean muted = metaMuted.contains(gid);
        final long oldU = unreadOf(g, me);
        boolean changed = false;
        if (g.unread == null) g.unread = new HashMap<>();
        final Long cur = g.unread.get(me);
        if (cur == null || cur != newU) { g.unread.put(me, newU); changed = true; }
        if (g.localMuted != muted) { g.localMuted = muted; changed = true; }
        // New unread message in an archived (unmuted) group -> bring it back to the main list.
        if (!g.localMuted && isArchived(gid) && newU > oldU) setArchivedInternal(gid, false);
        return changed;
    }

    private void attachMetaListener(String uid) {
        metaRef = FirebaseUtils.getUserGroupMetaRef(uid);
        metaListener = new ChildEventListener() {
            @Override public void onChildAdded(@NonNull DataSnapshot s, String prev) { onMetaChild(s, false); }
            @Override public void onChildChanged(@NonNull DataSnapshot s, String prev) { onMetaChild(s, false); }
            @Override public void onChildRemoved(@NonNull DataSnapshot s) { onMetaChild(s, true); }
            @Override public void onChildMoved(@NonNull DataSnapshot s, String prev) { }
            @Override public void onCancelled(@NonNull DatabaseError error) { fallBackToLegacy(); }
        };
        metaFirstListener = new ValueEventListener() {
            @Override public void onDataChange(@NonNull DataSnapshot snap) {   // raised after the child burst above
                if (stopped) return;
                metaReady = true;
                boolean any = false;
                for (String gid : new ArrayList<>(summaryGroupIds)) {
                    Group g = groups.get(gid);
                    if (g != null && applyMeta(gid, g)) { saveGroup(g); any = true; }
                }
                if (any) scheduleEmit();
            }
            @Override public void onCancelled(@NonNull DatabaseError error) { fallBackToLegacy(); }
        };
        metaRef.addChildEventListener(metaListener);
        metaRef.addListenerForSingleValueEvent(metaFirstListener);
    }

    private void onMetaChild(@NonNull DataSnapshot s, boolean removed) {
        final String gid = s.getKey();
        if (stopped || gid == null) return;
        final Long u = removed ? null : numOf(s.child("unread"));
        final boolean m = !removed && Boolean.TRUE.equals(s.child("muted").getValue());
        if (u == null || u <= 0) metaUnread.remove(gid); else metaUnread.put(gid, u);
        if (m) metaMuted.add(gid); else metaMuted.remove(gid);
        if (!metaReady || !summaryGroupIds.contains(gid)) return;
        Group g = groups.get(gid);
        if (g != null && applyMeta(gid, g)) { saveGroup(g); scheduleEmit(); }
    }

    /** userGroupMeta unreadable (rules not deployed / denied): every group goes back to the v1142 whole-group read. */
    private void fallBackToLegacy() {
        if (stopped || legacyOnly) return;
        legacyOnly = true;
        for (String id : new ArrayList<>(summaryRefs.keySet())) {
            ValueEventListener sl = summaryListeners.remove(id);
            DatabaseReference r = summaryRefs.remove(id);
            if (r != null && sl != null) r.removeEventListener(sl);
            summaryGroupIds.remove(id);
            if (activeGroupIds.contains(id)) attachLegacyGroup(id);
        }
    }

    private void attachLegacyGroup(String groupId) {
        if (groupRefs.containsKey(groupId)) return;
        DatabaseReference ref = FirebaseUtils.getGroupsRef().child(groupId);

        ChildEventListener cel = new ChildEventListener() {
            @Override public void onChildAdded(@NonNull DataSnapshot s, String prev) { onGroupChild(groupId, s, false); }
            @Override public void onChildChanged(@NonNull DataSnapshot s, String prev) { onGroupChild(groupId, s, false); }
            @Override public void onChildRemoved(@NonNull DataSnapshot s) { onGroupChild(groupId, s, true); }
            @Override public void onChildMoved(@NonNull DataSnapshot s, String prev) { }
            @Override public void onCancelled(@NonNull DatabaseError error) { }
        };
        ValueEventListener first = new ValueEventListener() {
            @Override public void onDataChange(@NonNull DataSnapshot snap) {
                groupFirstListeners.remove(groupId);
                if (stopped || !activeGroupIds.contains(groupId)) return;
                Group g = Group.fromSnapshot(snap);
                if (g == null) { groupReady.add(groupId); return; }
                if (g.id == null || g.id.isEmpty()) g.id = groupId;
                String me = FirebaseUtils.getCurrentUid();
                g.localMuted = me != null && g.mutedBy != null
                        && Boolean.TRUE.equals(g.mutedBy.get(me));
                // New unread message in an archived (unmuted) group -> bring it
                // back to the main list so the message is not missed.
                if (!g.localMuted && isArchived(g.id)
                        && unreadOf(g, me) > unreadOf(groups.get(g.id), me)) {
                    setArchivedInternal(g.id, false);
                }
                groups.put(g.id, g);
                memberKidCount.put(g.id, snap.child("members").getChildrenCount());
                groupReady.add(groupId);
                saveGroup(g);
                scheduleEmit();
            }
            @Override public void onCancelled(@NonNull DatabaseError error) { groupFirstListeners.remove(groupId); }
        };
        groupRefs.put(groupId, ref);
        groupChildListeners.put(groupId, cel);
        groupFirstListeners.put(groupId, first);
        ref.addChildEventListener(cel);               // initial child_added burst is ignored until `first` lands
        ref.addListenerForSingleValueEvent(first);    // raised after the burst; its snapshot already contains it
    }

    private static String str(DataSnapshot s) { Object v = s.getValue(); return v instanceof String ? (String) v : null; }
    private static Long num(DataSnapshot s) { Object v = s.getValue(); return v instanceof Number ? ((Number) v).longValue() : null; }

    /** Applies ONE changed top-level key of groups/{gid} to the row model. Cheap no-op for keys a row never draws. */
    private void onGroupChild(String gid, DataSnapshot s, boolean removed) {
        if (stopped || !groupReady.contains(gid) || !activeGroupIds.contains(gid)) return;
        final String key = s.getKey();
        if (key == null) return;
        Group g = groups.get(gid);
        boolean changed = false;
        final String me = FirebaseUtils.getCurrentUid();
        switch (key) {
            case "name": case "description": case "iconUrl": case "createdBy": case "adminUid":
            case "lastMessage": case "lastSenderName": case "lastMessageType": case "lastMessageStatus":
            case "lastMessageSenderUid": case "lastMessageId": {
                if (g == null) { if (removed) return; g = newSkeleton(gid); }
                final String v = removed ? null : str(s);
                final String old;
                switch (key) {
                    case "name":                 old = g.name;                 g.name = v; break;
                    case "description":          old = g.description;          g.description = v; break;
                    case "iconUrl":              old = g.iconUrl;              g.iconUrl = v; break;
                    case "createdBy":            old = g.createdBy;            g.createdBy = v; break;
                    case "adminUid":             old = g.adminUid;             g.adminUid = v; break;
                    case "lastMessage":          old = g.lastMessage;          g.lastMessage = v; break;
                    case "lastSenderName":       old = g.lastSenderName;       g.lastSenderName = v; break;
                    case "lastMessageType":      old = g.lastMessageType;      g.lastMessageType = v; break;
                    case "lastMessageStatus":    old = g.lastMessageStatus;    g.lastMessageStatus = v; break;
                    case "lastMessageSenderUid": old = g.lastMessageSenderUid; g.lastMessageSenderUid = v; break;
                    default:                     old = g.lastMessageId;        g.lastMessageId = v; break;
                }
                changed = !java.util.Objects.equals(old, v);
                break;
            }
            case "createdAt": case "lastMessageAt": {
                if (g == null) { if (removed) return; g = newSkeleton(gid); }
                final Long v = removed ? null : num(s);
                final Long old = "createdAt".equals(key) ? g.createdAt : g.lastMessageAt;
                if ("createdAt".equals(key)) g.createdAt = v; else g.lastMessageAt = v;
                changed = !java.util.Objects.equals(old, v);
                break;
            }
            case "unread": {
                if (g == null) { if (removed) return; g = newSkeleton(gid); }
                if (me == null) return;
                final Long nv = removed ? null : num(s.child(me));
                if (g.unread == null) g.unread = new HashMap<>();
                final Long cur = g.unread.get(me);
                if (java.util.Objects.equals(cur, nv)) return;   // somebody ELSE's counter moved: nothing to draw
                final long oldU = cur == null ? 0L : Math.max(0L, cur);
                if (nv == null) g.unread.remove(me); else g.unread.put(me, nv);
                if (!g.localMuted && isArchived(gid) && Math.max(0L, nv == null ? 0L : nv) > oldU) {
                    setArchivedInternal(gid, false);
                }
                changed = true;
                break;
            }
            case "mutedBy": {
                if (g == null) { if (removed) return; g = newSkeleton(gid); }
                if (me == null) return;
                final boolean m = !removed && Boolean.TRUE.equals(s.child(me).getValue());
                if (g.mutedBy == null) g.mutedBy = new HashMap<>();
                if (m) g.mutedBy.put(me, true); else g.mutedBy.remove(me);
                if (g.localMuted != m) { g.localMuted = m; changed = true; }
                break;
            }
            case "members": {
                if (g == null) { if (removed) return; g = newSkeleton(gid); }
                final long kids = removed ? 0L : s.getChildrenCount();
                final Long prevKids = memberKidCount.get(gid);
                if (prevKids != null && prevKids == kids) return;   // a member field (role/name/lastSeen) moved, not the count
                memberKidCount.put(gid, kids);
                final int oldCount = g.members == null ? 0 : g.members.size();
                final Map<String, Boolean> mm = new HashMap<>();
                if (!removed) {
                    for (DataSnapshot c : s.getChildren()) {
                        if (c.hasChildren()) continue;           // object-valued member entry (never a Boolean)
                        Object v = c.getValue();
                        if (v instanceof Boolean && c.getKey() != null) mm.put(c.getKey(), (Boolean) v);
                    }
                }
                g.members = mm;
                changed = mm.size() != oldCount;
                break;
            }
            default:
                return;   // memberPresence, auditLog, joinRequests, groupSettings, admins, inviteToken, topicsEnabled ...
        }
        if (changed) {
            saveGroup(g);
            scheduleEmit();
        }
    }

    private Group newSkeleton(String gid) {
        Group g = new Group();
        g.id = gid;
        groups.put(gid, g);
        return g;
    }

    private void detachGroup(String id) {
        DatabaseReference sref = summaryRefs.remove(id);
        ValueEventListener sl = summaryListeners.remove(id);
        if (sref != null && sl != null) sref.removeEventListener(sl);
        summaryGroupIds.remove(id);
        detachLegacy(id);
        groupReady.remove(id);
    }

    /** Detaches only the v1142 whole-group listeners (keeps the summary listener, if any). */
    private void detachLegacy(String id) {
        DatabaseReference ref = groupRefs.remove(id);
        ChildEventListener cel = groupChildListeners.remove(id);
        ValueEventListener first = groupFirstListeners.remove(id);
        if (ref != null && cel != null) ref.removeEventListener(cel);
        if (ref != null && first != null) ref.removeEventListener(first);
        memberKidCount.remove(id);
    }

    private void removeLocal(String id, boolean deleteFromRoom) {
        groups.remove(id);
        savedSig.remove(id);
        if (deleteFromRoom) {
            AppBgExecutor.execute(() -> {
                try { AppDatabase.getInstance(appContext).groupDao().deleteGroup(id); }
                catch (Exception ignored) { }
            });
        }
        scheduleEmit();
    }

    // ─────────────────────────────────────────────────────────────────────
    // Emit
    // ─────────────────────────────────────────────────────────────────────

    private void scheduleEmit() {
        // v1004: until the Room copy is restored, a live event (one group's ValueEventListener) would emit a PARTIAL
        // list that replaces the snapshot/Room groups -> groups vanish and re-appear one by one. Wait for Room;
        // loadFromRoom() always schedules the emit once it is done.
        if (!roomLoaded) return;
        if (stopped || emitScheduled) return;
        emitScheduled = true;
        main.postDelayed(emitRunnable, EMIT_DEBOUNCE_MS);
    }

    /** Force a rebuild now (after a local pin/archive/mute change). */
    private void emitNow() {
        emitScheduled = false;
        if (stopped) return;
        final List<User> rows = buildRows();
        // v1004: skip the callback when nothing the list shows has changed (a members/admins/unread-of-others tweak
        // on any group re-fired the whole chain: new User instances -> buildDisplayList -> sort -> DiffUtil).
        final int sig = rowsSignature(rows);
        if (hasEmitted && sig == lastEmitSig) return;
        hasEmitted = true;
        lastEmitSig = sig;
        listener.onGroupRowsChanged(rows);
    }

    private boolean hasEmitted;
    private int lastEmitSig;

    /** Everything ChatsFragment/ChatListAdapter read from a group row, plus the archived set (it filters the display). */
    private int rowsSignature(List<User> rows) {
        int h = 17;
        for (User u : rows) {
            h = h * 31 + (u.uid == null ? 0 : u.uid.hashCode());
            h = h * 31 + (u.name == null ? 0 : u.name.hashCode());
            h = h * 31 + (u.photoUrl == null ? 0 : u.photoUrl.hashCode());
            h = h * 31 + (u.lastMessage == null ? 0 : u.lastMessage.hashCode());
            h = h * 31 + (u.lastMessageType == null ? 0 : u.lastMessageType.hashCode());
            h = h * 31 + (u.lastMessageStatus == null ? 0 : u.lastMessageStatus.hashCode());
            h = h * 31 + (u.lastMessageSenderUid == null ? 0 : u.lastMessageSenderUid.hashCode());
            h = h * 31 + (u.lastMessageId == null ? 0 : u.lastMessageId.hashCode());
            h = h * 31 + (u.lastSenderName == null ? 0 : u.lastSenderName.hashCode());
            h = h * 31 + (u.lastMessageAt == null ? 0 : u.lastMessageAt.hashCode());
            h = h * 31 + (u.unread == null ? 0 : u.unread.hashCode());
            h = h * 31 + u.memberCount;
            h = h * 31 + (u.localPinned ? 1 : 0) + (u.localMuted ? 2 : 0);
        }
        h = h * 31 + prefs.getStringSet(KEY_ARCHIVED, Collections.emptySet()).hashCode();
        return h;
    }

    /** Current rows without waiting for the debounce. */
    public List<User> snapshotRows() { return buildRows(); }

    private void persistMutedIds() {
        Set<String> muted = new HashSet<>();
        for (Group g : groups.values()) if (g != null && g.id != null && g.localMuted) muted.add(g.id);
        if (!muted.equals(prefs.getStringSet(KEY_MUTED_IDS, Collections.emptySet()))) {
            prefs.edit().putStringSet(KEY_MUTED_IDS, muted).apply();
        }
    }

    /** Clock / failed overlay until the group's own row reaches the shared message. */
    private void applyPendingShare(User u, Group g, String me) {
        final SharedPreferences pending = com.callx.app.utils.PendingGroupShares.prefs(appContext);
        final String v = pending.getString(g.id, null);
        if (v == null) return;
        final String[] p = v.split("\\|", 4);
        final long at = Long.parseLong(p[1]);
        if ((g.lastMessageAt != null && g.lastMessageAt >= at)
                || System.currentTimeMillis() - at > 24L * 60 * 60 * 1000) {
            pending.edit().remove(g.id).apply();
            return;
        }
        u.lastMessageStatus = p[0];
        u.lastMessageAt = at;
        u.lastMessageType = p[2];
        u.lastMessage = p[3];
        u.lastMessageSenderUid = me;
        u.lastSenderName = null;
    }

    private List<User> buildRows() {
        persistMutedIds();
        Set<String> pinned = prefs.getStringSet(KEY_PINNED, Collections.emptySet());
        Set<String> archived = prefs.getStringSet(KEY_ARCHIVED, Collections.emptySet());
        String me = FirebaseUtils.getCurrentUid();
        List<User> rows = new ArrayList<>(groups.size());
        for (Group g : groups.values()) {
            if (g == null || g.id == null || isHidden(g)) continue;   // deleted chat, no new message yet
            User u = new User();
            u.isGroup = true;
            u.groupId = g.id;
            u.uid = UID_PREFIX + g.id;
            u.name = (g.name == null || g.name.isEmpty()) ? "Group" : g.name;
            u.photoUrl = g.iconUrl;
            u.thumbUrl = g.iconUrl;
            u.lastMessage = g.lastMessage;
            u.lastMessageType = g.lastMessageType;
            u.lastMessageStatus = g.lastMessageStatus;
            u.lastMessageSenderUid = g.lastMessageSenderUid;
            u.lastMessageId = g.lastMessageId;
            u.lastSenderName = g.lastSenderName;
            // Empty groups sort by creation time, exactly like the old tab.
            u.lastMessageAt = (g.lastMessageAt != null && g.lastMessageAt > 0)
                    ? g.lastMessageAt : g.createdAt;
            Long unread = (g.unread == null || me == null) ? null : g.unread.get(me);
            u.unread = unread == null ? 0L : Math.max(0L, unread);
            u.memberCount = g.summaryMemberCount >= 0 ? g.summaryMemberCount : (g.members == null ? 0 : g.members.size());
            u.localPinned = pinned.contains(g.id);
            u.localMuted = g.localMuted;
            // Archived groups are filtered by the caller via isArchived(); keep
            // a marker in `emoji` is avoided on purpose — see isArchived().
            applyPendingShare(u, g, me);
            rows.add(u);
        }
        return rows;
    }

    // ─────────────────────────────────────────────────────────────────────
    // Local state (pin / archive / mute / leave) — called by ChatsFragment
    // ─────────────────────────────────────────────────────────────────────

    public boolean isArchived(@Nullable String groupId) {
        return groupId != null
                && prefs.getStringSet(KEY_ARCHIVED, Collections.emptySet()).contains(groupId);
    }

    public int archivedCount() {
        Set<String> archived = prefs.getStringSet(KEY_ARCHIVED, Collections.emptySet());
        int n = 0;
        for (String id : archived) if (groups.containsKey(id)) n++;
        return n;
    }

    private static long unreadOf(@Nullable Group g, @Nullable String me) {
        if (g == null || g.unread == null || me == null) return 0L;
        Long u = g.unread.get(me);
        return u == null ? 0L : Math.max(0L, u);
    }

    private void setArchivedInternal(String groupId, boolean archive) {
        Set<String> archived = new HashSet<>(prefs.getStringSet(KEY_ARCHIVED, Collections.emptySet()));
        if (archive ? archived.add(groupId) : archived.remove(groupId)) {
            prefs.edit().putStringSet(KEY_ARCHIVED, archived).apply();
        }
    }

    /** Total unread messages sitting in archived, unmuted groups (Archived chip dot). */
    public long archivedUnreadCount() {
        Set<String> archived = prefs.getStringSet(KEY_ARCHIVED, Collections.emptySet());
        String me = FirebaseUtils.getCurrentUid();
        long n = 0;
        for (String id : archived) {
            Group g = groups.get(id);
            if (g != null && !g.localMuted) n += unreadOf(g, me);
        }
        return n;
    }

    /** Number of pinned groups that still exist (for the shared pin limit). */
    public int pinnedCount() {
        Set<String> pinned = prefs.getStringSet(KEY_PINNED, Collections.emptySet());
        int n = 0;
        for (String id : pinned) if (groups.containsKey(id)) n++;
        return n;
    }

    public boolean isPinned(@Nullable String groupId) {
        return groupId != null
                && prefs.getStringSet(KEY_PINNED, Collections.emptySet()).contains(groupId);
    }

    /** Pins every id if any is unpinned, otherwise unpins all (WhatsApp toggle). */
    public void togglePinned(Collection<String> groupIds) {
        if (groupIds.isEmpty()) return;
        Set<String> pinned = new HashSet<>(prefs.getStringSet(KEY_PINNED, Collections.emptySet()));
        boolean pin = false;
        for (String id : groupIds) if (!pinned.contains(id)) { pin = true; break; }
        for (String id : groupIds) { if (pin) pinned.add(id); else pinned.remove(id); }
        prefs.edit().putStringSet(KEY_PINNED, pinned).apply();
        emitNow();
    }

    /** Explicit pin/unpin of exactly these ids (used for mixed chat+group selections). */
    public void setPinned(Collection<String> groupIds, boolean pin) {
        if (groupIds.isEmpty()) return;
        Set<String> pinned = new HashSet<>(prefs.getStringSet(KEY_PINNED, Collections.emptySet()));
        for (String id : groupIds) { if (pin) pinned.add(id); else pinned.remove(id); }
        prefs.edit().putStringSet(KEY_PINNED, pinned).apply();
        emitNow();
    }

    /** Archives every id if any is not archived, otherwise unarchives all. */
    public boolean toggleArchived(Collection<String> groupIds) {
        if (groupIds.isEmpty()) return false;
        Set<String> archived = new HashSet<>(prefs.getStringSet(KEY_ARCHIVED, Collections.emptySet()));
        boolean archive = false;
        for (String id : groupIds) if (!archived.contains(id)) { archive = true; break; }
        for (String id : groupIds) { if (archive) archived.add(id); else archived.remove(id); }
        prefs.edit().putStringSet(KEY_ARCHIVED, archived).apply();
        emitNow();
        return archive;
    }

    /** Mutes every id if any is unmuted, otherwise unmutes all. Writes mutedBy/{me}. */
    public boolean toggleMuted(Collection<String> groupIds) {
        String me = FirebaseUtils.getCurrentUid();
        if (me == null || groupIds.isEmpty()) return false;
        boolean mute = false;
        for (String id : groupIds) {
            Group g = groups.get(id);
            if (g != null && !g.localMuted) { mute = true; break; }
        }
        for (String id : groupIds) {
            Group g = groups.get(id);
            if (g == null) continue;
            g.localMuted = mute;
            if (g.mutedBy == null) g.mutedBy = new HashMap<>();
            DatabaseReference ref = FirebaseUtils.getGroupsRef().child(id).child("mutedBy").child(me);
            if (mute) { g.mutedBy.put(me, true); ref.setValue(true); }
            else { g.mutedBy.remove(me); ref.removeValue(); }
            // v1143: also the per-user mirror the Chats tab listens to, so an unrelated meta event (unread tick) that
            // lands before the Cloud Function mirror cannot flip the mute back for a moment.
            if (mute) metaMuted.add(id); else metaMuted.remove(id);
            FirebaseUtils.getUserGroupMetaRef(me).child(id).child("muted").setValue(mute ? Boolean.TRUE : null);
            saveGroup(g);
        }
        emitNow();
        return mute;
    }

    /**
     * "Delete chat" for groups: hides the row and keeps the membership. The row comes back as soon as the
     * group's lastMessageAt moves past the value it had when deleted. (Exit Group lives in Group Info.)
     */
    public void hide(Collection<String> groupIds) {
        String me = FirebaseUtils.getCurrentUid();
        if (me == null || groupIds.isEmpty()) return;
        Set<String> pinned = new HashSet<>(prefs.getStringSet(KEY_PINNED, Collections.emptySet()));
        Set<String> archived = new HashSet<>(prefs.getStringSet(KEY_ARCHIVED, Collections.emptySet()));
        SharedPreferences.Editor editor = prefs.edit();
        Map<String, Object> upd = new HashMap<>();
        for (String id : groupIds) {
            Group g = groups.get(id);
            long seen = g == null || g.lastMessageAt == null ? System.currentTimeMillis() : g.lastMessageAt;
            editor.putLong(hiddenKey(me, id), seen);
            pinned.remove(id);
            archived.remove(id);
            // a deleted chat must not keep counting in the unread badge
            upd.put("groups/" + id + "/unread/" + me, null);
            upd.put("userGroupMeta/" + me + "/" + id + "/unread", null);
            if (g != null && g.unread != null) g.unread.remove(me);
        }
        editor.putStringSet(KEY_PINNED, pinned).putStringSet(KEY_ARCHIVED, archived).apply();
        FirebaseUtils.db().getReference().updateChildren(upd);
        emitNow();
    }

    private static String hiddenKey(String uid, String groupId) {
        return "hidden_" + uid + "_" + groupId;
    }

    private boolean isHidden(Group g) {
        String me = FirebaseUtils.getCurrentUid();
        if (me == null || g == null || g.id == null) return false;
        long seen = prefs.getLong(hiddenKey(me, g.id), -1L);
        return seen >= 0 && (g.lastMessageAt == null || g.lastMessageAt <= seen);
    }

    /**
     * Real leave (same writes as GroupInfoActivity#doLeaveGroup): removes us
     * from members/admins/mutedBy/unread, drops the userGroups entry, posts
     * the "left the group" system message and asks remaining members to
     * rotate the sender key. Then clears all local state for the group.
     */
    public void leave(Collection<String> groupIds) {
        String me = FirebaseUtils.getCurrentUid();
        if (me == null || groupIds.isEmpty()) return;
        String myName = FirebaseUtils.getCurrentName();
        String myPhoto = FirebaseUtils.getCurrentPhotoUrl();
        Set<String> pinned = new HashSet<>(prefs.getStringSet(KEY_PINNED, Collections.emptySet()));
        Set<String> archived = new HashSet<>(prefs.getStringSet(KEY_ARCHIVED, Collections.emptySet()));
        for (String id : groupIds) {
            Map<String, Object> upd = new HashMap<>();
            upd.put("groups/" + id + "/members/" + me, null);
            upd.put("groups/" + id + "/admins/" + me, null);
            upd.put("groups/" + id + "/mutedBy/" + me, null);
            upd.put("groups/" + id + "/unread/" + me, null);
            upd.put("userGroupMeta/" + me + "/" + id, null);   // v1143
            upd.put("userGroups/" + me + "/" + id, null);
            FirebaseUtils.db().getReference().updateChildren(upd);

            DatabaseReference sysRef = FirebaseUtils.getGroupMessagesRef(id).push();
            Map<String, Object> sys = new HashMap<>();
            sys.put("id", sysRef.getKey());
            sys.put("senderId", "system");
            sys.put("senderName", "System");
            sys.put("text", (myName == null ? "Someone" : myName) + " left the group");
            sys.put("type", "system");
            sys.put("timestamp", System.currentTimeMillis());
            sys.put("eventUid", me);
            if (myPhoto != null && !myPhoto.isEmpty()) sys.put("eventPhoto", myPhoto);
            sysRef.setValue(sys);
            PushNotify.notifyGroupKeyRotate(id, me);

            activeGroupIds.remove(id);
            detachGroup(id);
            groups.remove(id);
            savedSig.remove(id);
            pinned.remove(id);
            archived.remove(id);
            AppBgExecutor.execute(() -> {
                try { AppDatabase.getInstance(appContext).groupDao().deleteGroup(id); }
                catch (Exception ignored) { }
            });
        }
        prefs.edit().putStringSet(KEY_PINNED, pinned).putStringSet(KEY_ARCHIVED, archived).apply();
        emitNow();
    }
}
