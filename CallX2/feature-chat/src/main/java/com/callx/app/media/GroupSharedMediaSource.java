package com.callx.app.media;

import android.content.Context;
import android.os.Handler;
import android.os.Looper;
import android.util.SparseArray;

import androidx.annotation.NonNull;
import androidx.lifecycle.LiveData;
import androidx.lifecycle.LifecycleOwner;
import androidx.lifecycle.Observer;

import com.callx.app.db.AppDatabase;
import com.callx.app.db.SharedMediaRow;
import com.callx.app.db.dao.MessageDao;
import com.callx.app.utils.CloudinaryUploader;
import com.callx.app.utils.FirebaseUtils;
import com.callx.app.utils.MediaItemsJsonUtil;
import com.google.firebase.database.DataSnapshot;
import com.google.firebase.database.DatabaseError;
import com.google.firebase.database.Query;
import com.google.firebase.database.ValueEventListener;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Shared-media source for GroupInfoActivity (preview) and GroupMediaViewerActivity (all).
 *
 * Why this exists (replaces the per-activity raw Firebase queries):
 *  - DELETED MEDIA BUG: the old code read {@code mediaUrl} from Firebase without checking
 *    {@code deleted} (delete-for-everyone only writes deleted=true + text="" there), so deleted
 *    photos/videos stayed in the grid. Room tombstones (softDelete / hideForMe) already wipe
 *    mediaUrl and set deleted=1, and every query here excludes them.
 *  - SPEED: first paint comes from a lean, indexed, LIMITed Room query (LiveData, auto-refreshes
 *    on any change, no network). Firebase is then a ONE-SHOT, once-per-tab reconcile that only
 *    (a) drops messages Firebase says are deleted and (b) back-fills history Room never loaded.
 *    No always-on listener, no duplicate query, no leaked listeners on tab switch.
 *  - Room conversion/JSON album expansion runs off the main thread.
 */
public final class GroupSharedMediaSource {

    public static final int TAB_PHOTOS = 0, TAB_VIDEOS = 1, TAB_FILES = 2;

    public interface Listener { void onItems(@NonNull List<SharedMediaItem> items); }

    private static final ExecutorService IO = Executors.newSingleThreadExecutor();

    private final Context app;
    private final String groupId;
    private final int limit;
    private final LifecycleOwner owner;
    private final Listener listener;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final MessageDao dao;

    private int tab = -1;
    private int gen = 0;                       // bumps on every tab switch / destroy → stale callbacks dropped
    private boolean destroyed;

    private LiveData<List<SharedMediaRow>> live;
    private Observer<List<SharedMediaRow>> obs;

    private List<SharedMediaItem> roomItems = Collections.emptyList();
    private volatile Set<String> localDeleted = Collections.emptySet();
    private volatile boolean localDeletedLoaded;

    // Firebase reconcile throttle: when Room already fills the grid and this group/tab was reconciled
    // recently, skip the network round-trip entirely (Room is kept current by the open chat's sync).
    private static final String PREFS = "group_shared_media_reconcile";
    private static final long RECONCILE_TTL_MS = 10L * 60L * 1000L;
    private volatile Map<String, ?> reconcileTimes = Collections.emptyMap();

    private static final class Fb {
        final Map<String, SharedMediaItem> items = new LinkedHashMap<>();
        final Set<String> deleted = new HashSet<>();
        boolean done;
    }
    private final SparseArray<Fb> fbByTab = new SparseArray<>();

    private final List<Query> fbQueries = new ArrayList<>();
    private final List<ValueEventListener> fbListeners = new ArrayList<>();

    private List<SharedMediaItem> lastPublished;
    private boolean roomLoaded;               // first Room result for the current tab has arrived

    public GroupSharedMediaSource(@NonNull Context ctx, @NonNull LifecycleOwner owner,
                                  @NonNull String groupId, int limit, @NonNull Listener l) {
        this.app = ctx.getApplicationContext();
        this.owner = owner;
        this.groupId = groupId;
        this.limit = limit;
        this.listener = l;
        this.dao = AppDatabase.getInstance(app).messageDao();
        IO.execute(() -> {
            try {
                Set<String> ids = new HashSet<>(dao.getDeletedMediaIds(groupId));
                localDeleted = ids;
            } catch (Throwable ignored) {}
            try {
                reconcileTimes = new java.util.HashMap<>(
                        app.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getAll());
            } catch (Throwable ignored) {}
            localDeletedLoaded = true;
            main.post(this::maybeStartFirebase);
        });
    }

    /** Switch tab (Photos/Videos/Files). Cheap; safe to call repeatedly. */
    public void setTab(int newTab) {
        if (destroyed || newTab == tab) return;
        detachLive();
        tab = newTab;
        gen++;
        roomItems = Collections.emptyList();
        roomLoaded = false;
        lastPublished = null;

        // Instant paint: whatever Firebase already returned for this tab earlier.
        publish();

        final int myGen = gen;
        final int myTab = newTab;
        live = dao.observeSharedMedia(groupId, typesFor(newTab), limit + 24);
        obs = rows -> {
            if (rows == null || myGen != gen) return;
            IO.execute(() -> {
                final List<SharedMediaItem> conv = convert(rows, myTab);
                main.post(() -> {
                    if (myGen != gen || destroyed) return;
                    roomItems = conv;
                    roomLoaded = true;
                    publish();
                    maybeStartFirebase();
                });
            });
        };
        live.observe(owner, obs);
        maybeStartFirebase();
    }

    public void destroy() {
        destroyed = true;
        gen++;
        detachLive();
        for (int i = 0; i < fbQueries.size(); i++) {
            try { fbQueries.get(i).removeEventListener(fbListeners.get(i)); } catch (Throwable ignored) {}
        }
        fbQueries.clear();
        fbListeners.clear();
        main.removeCallbacksAndMessages(null);
    }

    // ── Room side ────────────────────────────────────────────────────────

    private void detachLive() {
        if (live != null && obs != null) {
            try { live.removeObserver(obs); } catch (Throwable ignored) {}
        }
        live = null; obs = null;
    }

    private static List<String> typesFor(int t) {
        switch (t) {
            case TAB_VIDEOS: return Arrays.asList("video", "multi_media");
            case TAB_FILES:  return Arrays.asList("file", "document", "pdf");
            default:         return Arrays.asList("image", "multi_media");
        }
    }

    private static String cellTypeFor(int t) {
        return t == TAB_VIDEOS ? "video" : t == TAB_FILES ? "file" : "image";
    }

    private static boolean has(String s) { return s != null && !s.isEmpty(); }

    private static final int THUMB_PX = 360; // ≈ 1/3 screen width on xxhdpi

    /** Grid thumbnail: stored thumbnailUrl if any, else a small Cloudinary variant of the image
     *  (was: the full-size image decoded for a ~120dp cell) / a poster frame for videos. */
    private static String thumbFor(String kind, String url, String stored) {
        if (has(stored)) return stored;
        if ("image".equals(kind)) return CloudinaryUploader.deriveThumbUrl(url, THUMB_PX, "webp");
        if ("video".equals(kind)) return videoPoster(url);
        return null;
    }

    private static String videoPoster(String url) {
        final String marker = "/video/upload/";
        int i = url.indexOf(marker);
        if (i < 0) return null;
        String base = url;
        int q = base.indexOf('?');
        if (q >= 0) base = base.substring(0, q);
        int dot = base.lastIndexOf('.');
        if (dot > base.lastIndexOf('/')) base = base.substring(0, dot);
        int ins = i + marker.length();
        return base.substring(0, ins) + "so_0,c_fill,w_" + THUMB_PX + ",h_" + THUMB_PX
                + ",q_auto,f_jpg/" + base.substring(ins) + ".jpg";
    }

    private List<SharedMediaItem> convert(List<SharedMediaRow> rows, int t) {
        final String want = cellTypeFor(t);
        List<SharedMediaItem> out = new ArrayList<>(rows.size());
        for (SharedMediaRow r : rows) {
            if (r == null || r.id == null) continue;
            if ("multi_media".equals(r.type)) {
                List<Map<String, Object>> items = MediaItemsJsonUtil.mediaItemsFromJson(r.mediaItemsJson);
                for (int i = 0; i < items.size(); i++) {
                    SharedMediaItem it = albumChild(r.id, i, items.get(i), r.timestamp, want);
                    if (it != null) out.add(it);
                }
            } else if (t == TAB_FILES) {
                if (has(r.mediaUrl)) out.add(new SharedMediaItem(r.id, r.id, r.mediaUrl, null, "file", r.timestamp, r.fileName));
            } else if (has(r.mediaUrl)) {
                out.add(new SharedMediaItem(r.id, r.id, r.mediaUrl,
                        thumbFor(want, r.mediaUrl, r.thumbnailUrl), want, r.timestamp, null));
            }
        }
        return out;
    }

    private static SharedMediaItem albumChild(String msgId, int idx, Map<String, Object> m, long ts, String want) {
        if (m == null) return null;
        Object up = m.get("uploading");
        if (up instanceof Boolean && (Boolean) up) return null;
        Object u = m.get("url");
        if (!(u instanceof String) || ((String) u).isEmpty()) return null;
        Object mt = m.get("mediaType");
        String kind = "video".equals(mt) ? "video" : "image";
        if (!kind.equals(want)) return null;
        Object th = m.get("thumbUrl");
        String thumb = thumbFor(kind, (String) u, th instanceof String ? (String) th : null);
        return new SharedMediaItem(msgId + "#" + idx, msgId, (String) u, thumb, kind, ts, null);
    }

    // ── Firebase one-shot reconcile ──────────────────────────────────────

    private void maybeStartFirebase() {
        if (destroyed || !localDeletedLoaded || tab < 0 || !roomLoaded) return;
        Fb fb = fbByTab.get(tab);
        if (fb != null) return;                       // already fetched (or in flight) for this tab
        fb = new Fb();
        fbByTab.put(tab, fb);

        final String prefKey = groupId + ":" + tab;
        Object last = reconcileTimes.get(prefKey);
        if (roomItems.size() >= limit && last instanceof Long
                && System.currentTimeMillis() - (Long) last < RECONCILE_TTL_MS) {
            fb.done = true;                           // Room is full + recently verified → no network
            return;
        }

        final int myTab = tab;
        final Fb target = fb;
        final String[] types;
        switch (myTab) {
            case TAB_VIDEOS: types = new String[]{"video", "multi_media"}; break;
            case TAB_FILES:  types = new String[]{"file", "document", "pdf"}; break;
            default:         types = new String[]{"image", "multi_media"}; break;
        }
        final int perType = Math.max(12, Math.min(limit, 200));
        final int[] pending = { types.length };
        final String want = cellTypeFor(myTab);

        for (String type : types) {
            Query q = FirebaseUtils.getGroupMessagesRef(groupId)
                    .orderByChild("type").equalTo(type).limitToLast(perType);
            ValueEventListener l = new ValueEventListener() {
                @Override public void onDataChange(@NonNull DataSnapshot snap) {
                    if (destroyed) return;
                    for (DataSnapshot c : snap.getChildren()) {
                        String key = c.getKey();
                        if (key == null) continue;
                        if (Boolean.TRUE.equals(c.child("deleted").getValue(Boolean.class))) {
                            target.deleted.add(key);
                            continue;
                        }
                        if (Boolean.TRUE.equals(c.child("viewOnce").getValue(Boolean.class))) continue;
                        long ts = 0L;
                        Object tso = c.child("timestamp").getValue();
                        if (tso instanceof Number) ts = ((Number) tso).longValue();
                        if ("multi_media".equals(type)) {
                            int i = 0;
                            for (DataSnapshot ch : c.child("mediaItems").getChildren()) {
                                @SuppressWarnings("unchecked")
                                Map<String, Object> m = (Map<String, Object>) ch.getValue();
                                SharedMediaItem it = albumChild(key, i++, m, ts, want);
                                if (it != null) target.items.put(it.id, it);
                            }
                        } else {
                            String url = c.child("mediaUrl").getValue(String.class);
                            if (!has(url)) continue;
                            if (myTab == TAB_FILES) {
                                target.items.put(key, new SharedMediaItem(key, key, url, null, "file", ts,
                                        c.child("fileName").getValue(String.class)));
                            } else {
                                String th = thumbFor(want, url, c.child("thumbnailUrl").getValue(String.class));
                                target.items.put(key, new SharedMediaItem(key, key, url, th, want, ts, null));
                            }
                        }
                    }
                    if (--pending[0] <= 0) {
                        target.done = true;
                        app.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
                                .putLong(groupId + ":" + myTab, System.currentTimeMillis()).apply();
                    }
                    if (tab == myTab) publish();
                }
                @Override public void onCancelled(@NonNull DatabaseError e) {
                    if (--pending[0] <= 0) target.done = true;
                }
            };
            fbQueries.add(q);
            fbListeners.add(l);
            q.addListenerForSingleValueEvent(l);
        }
    }

    // ── Merge + deliver ──────────────────────────────────────────────────

    private void publish() {
        if (destroyed || tab < 0) return;
        Fb fb = fbByTab.get(tab);
        Map<String, SharedMediaItem> merged = new LinkedHashMap<>();
        Set<String> fbDeleted = fb != null ? fb.deleted : Collections.<String>emptySet();
        Set<String> gone = localDeleted;

        for (SharedMediaItem it : roomItems) {
            if (fbDeleted.contains(it.msgId)) continue;      // Firebase says deleted → drop stale Room row
            merged.put(it.id, it);
        }
        if (fb != null) {
            for (SharedMediaItem it : fb.items.values()) {
                if (merged.containsKey(it.id)) continue;
                if (gone.contains(it.msgId) || fbDeleted.contains(it.msgId)) continue;
                merged.put(it.id, it);
            }
        }
        List<SharedMediaItem> out = new ArrayList<>(merged.values());
        // Don't flash an empty state before Room has answered for this tab.
        if (out.isEmpty() && !roomLoaded) return;
        Collections.sort(out, (a, b) -> Long.compare(b.timestamp, a.timestamp));
        if (out.size() > limit) out = new ArrayList<>(out.subList(0, limit));

        if (lastPublished != null && lastPublished.size() == out.size()) {
            boolean same = true;
            for (int i = 0; i < out.size() && same; i++) {
                same = out.get(i).id.equals(lastPublished.get(i).id) && out.get(i).sameContent(lastPublished.get(i));
            }
            if (same) return;                                 // nothing visible changed
        }
        lastPublished = out;
        listener.onItems(out);
    }
}
