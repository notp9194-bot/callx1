package com.callx.app.official;

import android.content.Context;
import android.content.SharedPreferences;
import androidx.annotation.NonNull;
import com.google.firebase.auth.FirebaseAuth;
import com.google.firebase.database.*;
import java.util.*;

/**
 * One shared, in-memory source for official/messages + official/direct/{uid}.
 * Row, chat and info screens share the same two listeners. Offline copy comes from
 * Firebase disk persistence (enabled in CallxApp). Main thread only.
 */
public final class OfficialStore {
    public static final String CHAT_ID = "callx_official";
    public static final String NAME = "CallX";
    public static final String TOPIC = "official_all";
    private static final int PAGE = 20, MAX = 200;

    public static final class Msg {
        public String id, title, body, mediaUrl, mediaType, buttonText, buttonLink;
        public long createdAt, duration;

        boolean sameAs(Msg o) {
            return createdAt == o.createdAt && duration == o.duration && title.equals(o.title)
                    && body.equals(o.body) && mediaUrl.equals(o.mediaUrl) && mediaType.equals(o.mediaType)
                    && buttonText.equals(o.buttonText) && buttonLink.equals(o.buttonLink);
        }
    }

    public interface Listener { void onMessages(List<Msg> oldestFirst); }

    private static OfficialStore instance;

    public static OfficialStore get() {
        String uid = FirebaseAuth.getInstance().getUid();
        if (uid == null) uid = "";
        if (instance == null || !instance.uid.equals(uid)) {
            if (instance != null) instance.detach();
            instance = new OfficialStore(uid);
        }
        return instance;
    }

    public static SharedPreferences prefs(Context c) {
        return c.getSharedPreferences("official_" + FirebaseAuth.getInstance().getUid(), Context.MODE_PRIVATE);
    }

    private final String uid;
    private final Set<Listener> listeners = new LinkedHashSet<>();
    private List<Msg> latest;
    private int limit = PAGE;
    private boolean hasMore, loading;
    private Source all, direct;

    private OfficialStore(String uid) { this.uid = uid; }

    /** Delivers the in-memory list at once, then live updates. */
    public void subscribe(@NonNull Listener l) {
        listeners.add(l);
        if (latest != null) l.onMessages(latest);
        if (all == null) attach();
    }

    public void unsubscribe(Listener l) {
        listeners.remove(l);
        if (listeners.isEmpty()) detach();
    }

    public boolean hasMore() { return hasMore; }

    public void loadOlder() { if (!loading) setLimit(limit + PAGE); }

    /** Search needs more than the first page. */
    public void loadForSearch() { setLimit(MAX); }

    public void resetLimit() { setLimit(PAGE); }

    private void setLimit(int wanted) {
        int next = Math.min(wanted, MAX);
        if (next == limit) return;
        limit = next;
        if (all != null) attach();
    }

    private void attach() {
        if (uid.isEmpty()) return;
        Source oldAll = all, oldDirect = direct;
        loading = true;
        DatabaseReference root = FirebaseDatabase.getInstance().getReference("official");
        all = new Source(root.child("messages").orderByKey().limitToLast(limit));
        direct = new Source(root.child("direct").child(uid).orderByKey().limitToLast(limit));
        all.start();
        direct.start();
        // Removed after the new ones are added, so the synced data stays in use.
        if (oldAll != null) oldAll.stop();
        if (oldDirect != null) oldDirect.stop();
    }

    private void detach() {
        if (all != null) all.stop();
        if (direct != null) direct.stop();
        all = direct = null;
        loading = false;
    }

    private void publish() {
        // Wait for both, so a half-loaded result is never shown.
        if (all == null || direct == null || all.items == null || direct.items == null) return;
        List<Msg> out = new ArrayList<>(all.items);
        out.addAll(direct.items);
        Collections.sort(out, (a, b) -> Long.compare(a.createdAt, b.createdAt));
        // Newest "limit" of the merge is gap-free because each source holds its newest "limit".
        hasMore = limit < MAX && (out.size() > limit
                || all.items.size() == limit || direct.items.size() == limit);
        if (out.size() > limit) out = new ArrayList<>(out.subList(out.size() - limit, out.size()));
        latest = Collections.unmodifiableList(out);
        loading = false;
        for (Listener l : new ArrayList<>(listeners)) l.onMessages(latest);
    }

    private final class Source implements ValueEventListener {
        private final Query query;
        List<Msg> items;

        Source(Query query) { this.query = query; }

        void start() { query.addValueEventListener(this); }

        void stop() { query.removeEventListener(this); }

        @Override public void onDataChange(@NonNull DataSnapshot snap) {
            if (this != all && this != direct) return;
            List<Msg> list = new ArrayList<>();
            for (DataSnapshot s : snap.getChildren()) {
                Msg m = new Msg();
                m.id = s.getKey();
                m.title = str(s, "title");
                m.body = str(s, "body");
                m.mediaUrl = str(s, "mediaUrl");
                m.mediaType = str(s, "mediaType");
                m.buttonText = str(s, "buttonText");
                m.buttonLink = str(s, "buttonLink");
                m.createdAt = num(s, "createdAt");
                m.duration = num(s, "duration");
                list.add(m);
            }
            items = list;
            publish();
        }

        @Override public void onCancelled(@NonNull DatabaseError e) {
            android.util.Log.w("OfficialStore", e.getMessage());
            items = new ArrayList<>();
            publish();
        }
    }

    private static String str(DataSnapshot s, String k) {
        Object v = s.child(k).getValue();
        return v == null ? "" : String.valueOf(v);
    }

    private static long num(DataSnapshot s, String k) {
        Object v = s.child(k).getValue();
        return v instanceof Number ? ((Number) v).longValue() : 0L;
    }
}
