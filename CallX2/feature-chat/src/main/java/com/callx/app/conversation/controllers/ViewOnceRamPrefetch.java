package com.callx.app.conversation.controllers;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.drawable.Drawable;
import android.net.ConnectivityManager;
import android.os.SystemClock;
import android.view.View;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.recyclerview.widget.RecyclerView;

import com.bumptech.glide.Glide;
import com.bumptech.glide.load.engine.DiskCacheStrategy;
import com.bumptech.glide.request.target.CustomTarget;
import com.bumptech.glide.request.transition.Transition;
import com.callx.app.models.Message;

import java.lang.ref.WeakReference;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * v1372 PERF: RAM-only prefetch for received, un-opened view-once images.
 *
 * Before: the media download started only when the receiver TAPPED the bubble (Glide with
 * skipMemoryCache + DiskCacheStrategy.NONE), so the viewer dialog opened blank and waited on the network.
 * Now: when an un-opened received view-once image / first image of a grouped message is bound in the list,
 * its bitmap is fetched into THIS holder only (no Glide memory cache, no disk cache — privacy unchanged).
 * The dialog then takes the ready bitmap and shows it on the very first frame.
 *
 * Lifetime / privacy:
 *  - max {@link #MAX} bitmaps, oldest evicted;
 *  - a bitmap taken by the viewer is owned by the viewer and released when it closes;
 *  - released when the message turns opened/expired/revoked (adapter bind) and on chat destroy.
 *
 * v1373 gating (so scrolling history never turns into a download storm):
 *  - only while the message list is IDLE; binds during scroll/fling are deferred and flushed on idle,
 *    and only rows that are still attached + on screen then;
 *  - never on a metered network (mobile data / data saver) — the tap then loads exactly as before;
 *  - a failed or evicted key is skipped for {@link #COOLDOWN_MS} (no retry-on-every-bind / re-download thrash).
 *
 * All entry points are main-thread (adapter bind / dialog / onDestroy).
 */
public final class ViewOnceRamPrefetch {

    private ViewOnceRamPrefetch() {}

    private static final int MAX = 3;
    /** Insertion-ordered: eldest is evicted first. */
    private static final LinkedHashMap<String, Entry> ENTRIES = new LinkedHashMap<>();

    private static final long COOLDOWN_MS = 15_000L;
    /** key -> elapsedRealtime of the last failure/eviction. Guarded by ENTRIES. Capped at 16. */
    private static final LinkedHashMap<String, Long> COOLDOWN = new LinkedHashMap<String, Long>(16, 0.75f, false) {
        @Override protected boolean removeEldestEntry(Map.Entry<String, Long> eldest) { return size() > 16; }
    };

    private static boolean inCooldown(String key) {   // caller holds ENTRIES
        final Long t = COOLDOWN.get(key);
        return t != null && SystemClock.elapsedRealtime() - t < COOLDOWN_MS;
    }

    // ── metered-network check, cached 5 s (one binder call, not one per bind) ──
    private static volatile long meteredAt = -10_000L;
    private static volatile boolean meteredCached = true;

    private static boolean isMetered(Context app) {
        final long now = SystemClock.elapsedRealtime();
        if (now - meteredAt < 5_000L) return meteredCached;
        boolean metered = true;   // unknown -> be conservative, skip the prefetch
        try {
            final ConnectivityManager cm = (ConnectivityManager) app.getSystemService(Context.CONNECTIVITY_SERVICE);
            if (cm != null) metered = cm.isActiveNetworkMetered();
        } catch (Throwable ignored) { }
        meteredCached = metered;
        meteredAt = now;
        return metered;
    }

    // ── idle gating ────────────────────────────────────────────────────────
    private static final class Pending {
        final WeakReference<View> host;
        final Message msg;
        Pending(View host, Message msg) { this.host = new WeakReference<>(host); this.msg = msg; }
    }
    private static final ArrayList<Pending> PENDING = new ArrayList<>(4);
    private static WeakReference<RecyclerView> rvRef;

    private static final RecyclerView.OnScrollListener IDLE_LISTENER = new RecyclerView.OnScrollListener() {
        @Override public void onScrollStateChanged(@NonNull RecyclerView rv, int newState) {
            if (newState == RecyclerView.SCROLL_STATE_IDLE) flushPending(rv);
        }
    };

    /** Call once after the message list exists. */
    public static void attach(@Nullable RecyclerView rv) {
        if (rv == null) return;
        rvRef = new WeakReference<>(rv);
        rv.removeOnScrollListener(IDLE_LISTENER);
        rv.addOnScrollListener(IDLE_LISTENER);
    }

    /** Call from onDestroy. */
    public static void detach(@Nullable RecyclerView rv) {
        if (rv != null) rv.removeOnScrollListener(IDLE_LISTENER);
        rvRef = null;
        synchronized (PENDING) { PENDING.clear(); }
    }

    private static boolean listScrolling() {
        final WeakReference<RecyclerView> ref = rvRef;
        final RecyclerView rv = ref != null ? ref.get() : null;
        return rv != null && rv.getScrollState() != RecyclerView.SCROLL_STATE_IDLE;
    }

    private static void flushPending(@NonNull RecyclerView rv) {
        final ArrayList<Pending> work;
        synchronized (PENDING) {
            if (PENDING.isEmpty()) return;
            work = new ArrayList<>(PENDING);
            PENDING.clear();
        }
        for (Pending p : work) {
            final View v = p.host.get();
            // still attached and actually on screen after the scroll stopped
            if (v == null || !v.isAttachedToWindow()) continue;
            if (v.getBottom() <= 0 || v.getTop() >= rv.getHeight()) continue;
            if (ChatViewOnceController.isExpired(p.msg)) continue;
            start(v.getContext().getApplicationContext(), p.msg);
        }
    }

    /** Square decode size shared by the prefetch and the viewer dialog (75% of screen width). */
    public static int targetPx(@NonNull Context ctx) {
        return Math.max(1, Math.round(ctx.getResources().getDisplayMetrics().widthPixels * 0.75f));
    }

    public static final class Entry extends CustomTarget<Bitmap> {
        final String key;
        private final Context appCtx;
        private volatile Bitmap bitmap;
        private boolean failed;                 // main thread only
        @Nullable private Listener listener;    // main thread only (v1374)

        Entry(String key, Context appCtx, int px) {
            super(px, px);
            this.key = key;
            this.appCtx = appCtx;
        }

        /** v1374: lets the viewer join a still-loading prefetch instead of starting a 2nd download. */
        public interface Listener {
            void onReady(@NonNull Bitmap bitmap);
            void onFailed();
        }

        /** Main thread. Fires at once if the result is already known, else when the load finishes. */
        public void setListener(@Nullable Listener l) {
            listener = l;
            if (l == null) return;
            final Bitmap b = bitmap;
            if (b != null) l.onReady(b);
            else if (failed) l.onFailed();
        }

        /** The decoded bitmap, or null while still loading / after release. */
        @Nullable public Bitmap bitmap() { return bitmap; }

        /** Frees the bitmap back to Glide's pool. Callers must stop drawing it first. */
        public void release() {
            listener = null;
            try { Glide.with(appCtx).clear(this); } catch (Throwable ignored) { }
            bitmap = null;
        }

        @Override public void onResourceReady(@NonNull Bitmap resource, @Nullable Transition<? super Bitmap> t) {
            bitmap = resource;
            final Listener l = listener;
            if (l != null) l.onReady(resource);
        }

        @Override public void onLoadCleared(@Nullable Drawable placeholder) {
            bitmap = null;
        }

        @Override public void onLoadFailed(@Nullable Drawable errorDrawable) {
            failed = true;
            final Listener l = listener;
            if (l != null) l.onFailed();
            synchronized (ENTRIES) {
                if (ENTRIES.get(key) == this) ENTRIES.remove(key);
                COOLDOWN.put(key, SystemClock.elapsedRealtime());   // v1373: no retry on every bind
            }
        }
    }

    @Nullable
    private static String idOf(@NonNull Message m) {
        return m.messageId != null ? m.messageId : m.id;
    }

    /** Cheap + idempotent: call from the bind of a RECEIVED, un-opened view-once row. */
    public static void maybePrefetch(@NonNull Context ctx, @NonNull Message m, @Nullable View host) {
        final String id = idOf(m);
        if (id == null || urlOf(m) == null) return;
        synchronized (ENTRIES) {
            if (ENTRIES.containsKey(id + "#0")) return;   // already loading / ready
        }
        if (host != null && listScrolling()) {
            synchronized (PENDING) {
                if (PENDING.size() >= 8) PENDING.remove(0);
                PENDING.add(new Pending(host, m));
            }
            return;
        }
        start(ctx.getApplicationContext(), m);
    }

    @Nullable
    private static String urlOf(@NonNull Message m) {
        final String url;
        if ("image".equals(m.type)) {
            url = m.mediaUrl;
        } else if ("multi_media".equals(m.type) && m.mediaItems != null && !m.mediaItems.isEmpty()) {
            final Object u = m.mediaItems.get(0).get("url");
            url = (u instanceof String) ? (String) u : null;
        } else {
            return null;
        }
        return (url == null || url.isEmpty()) ? null : url;
    }

    private static void start(@NonNull Context app, @NonNull Message m) {
        final String id = idOf(m);
        final String url = urlOf(m);
        if (id == null || url == null) return;
        if (isMetered(app)) return;   // mobile data / data saver: load on tap, exactly as before

        final String key = id + "#0";
        final int px = targetPx(app);
        final Entry entry;
        synchronized (ENTRIES) {
            if (ENTRIES.containsKey(key) || inCooldown(key)) return;
            entry = new Entry(key, app, px);
            ENTRIES.put(key, entry);
            if (ENTRIES.size() > MAX) {
                final Iterator<Map.Entry<String, Entry>> it = ENTRIES.entrySet().iterator();
                final Map.Entry<String, Entry> eldest = it.next();
                it.remove();
                COOLDOWN.put(eldest.getKey(), SystemClock.elapsedRealtime());   // don't instantly re-download it
                eldest.getValue().release();
            }
        }
        try {
            Glide.with(app).asBitmap().load(url)
                    .skipMemoryCache(true)
                    .diskCacheStrategy(DiskCacheStrategy.NONE)
                    .override(px, px)
                    .fitCenter()
                    .into(entry);
        } catch (Throwable t) {
            synchronized (ENTRIES) { ENTRIES.remove(key); }
        }
    }

    /**
     * Hands a READY bitmap to the viewer (ownership moves to the caller, who must call
     * {@link Entry#release()} when the viewer closes). Returns null if nothing is ready yet.
     */
    @Nullable
    public static Entry take(@NonNull String msgId, int index) {
        final String key = msgId + "#" + index;
        synchronized (ENTRIES) {
            final Entry e = ENTRIES.get(key);
            if (e == null || e.bitmap() == null) return null;
            ENTRIES.remove(key);
            return e;
        }
    }

    /**
     * v1374: like {@link #take} but ALSO hands over an entry that is still loading, so the viewer
     * reuses the in-flight prefetch (no duplicate download). The caller attaches an
     * {@link Entry.Listener} and must {@link Entry#release()} it when the viewer closes.
     */
    @Nullable
    public static Entry claim(@NonNull String msgId, int index) {
        final String key = msgId + "#" + index;
        synchronized (ENTRIES) {
            return ENTRIES.remove(key);
        }
    }

    /** Drops + cancels everything held for this message (opened / expired / revoked / viewer closed). */
    public static void release(@Nullable String msgId) {
        if (msgId == null) return;
        final String prefix = msgId + "#";
        List<Entry> drop = null;
        synchronized (ENTRIES) {
            if (ENTRIES.isEmpty()) return;
            final Iterator<Map.Entry<String, Entry>> it = ENTRIES.entrySet().iterator();
            while (it.hasNext()) {
                final Map.Entry<String, Entry> me = it.next();
                if (me.getKey().startsWith(prefix)) {
                    if (drop == null) drop = new ArrayList<>(2);
                    drop.add(me.getValue());
                    it.remove();
                }
            }
        }
        if (drop != null) for (Entry e : drop) e.release();
    }

    /** Chat closed: nothing view-once may stay in RAM. */
    public static void clearAll() {
        synchronized (PENDING) { PENDING.clear(); }
        final List<Entry> drop;
        synchronized (ENTRIES) {
            if (ENTRIES.isEmpty()) return;
            drop = new ArrayList<>(ENTRIES.values());
            ENTRIES.clear();
        }
        for (Entry e : drop) e.release();
    }
}
