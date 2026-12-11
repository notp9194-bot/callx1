package com.callx.app.conversation.controllers;

import android.content.Context;
import android.net.Uri;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.Looper;
import android.util.DisplayMetrics;
import android.view.LayoutInflater;
import android.view.View;

import androidx.appcompat.app.AppCompatActivity;

import com.bumptech.glide.Glide;
import com.google.android.material.bottomsheet.BottomSheetDialog;
import com.callx.app.chat.R;

import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Activity-scoped pre-inflated attach sheet (same idea as chatlist/ContactSheetPrewarmPool).
 *
 * What it warms, all OFF the first-tap path:
 *  1. bottom_sheet_attach.xml inflated on a background thread (the ~100-view inflate no longer
 *     happens inside the tap). take() hands the view out in O(1) and schedules a refill.
 *  2. RecentMediaCache first page + folder list (one MediaStore pass, only if media access granted).
 *  3. Glide pre-decode of the first {@link RecentMediaCache#PRELOAD_THUMBS} thumbnails with the SAME
 *     options/size the grid binds with, so the first open is a memory-cache hit (no placeholder flash).
 *
 * Timing (so none of this competes with chat open or with the sheet's own open animation):
 *  - callers start the pool ~{@link #START_DELAY_MS} after the chat is up (not at first idle);
 *  - the pool then stages inflate (bg) -> dialog build (idle) -> structural prebind (idle) -> media warm;
 *  - after a take() the refill waits until the sheet has been DISMISSED (+{@link #REFILL_DELAY_MS}), so the
 *    ~100-view inflate and the new Dialog window are never built during the open animation.
 *
 * The pooled view holds the Activity context, so the owner MUST call {@link #release()} from
 * onDestroy(). Falls back silently: if nothing is ready, callers just inflate synchronously.
 */
public final class AttachSheetPrewarmPool {

    public AttachSheetPrewarmPool() {}

    /**
     * A fully built, NOT-yet-shown sheet: the BottomSheetDialog (Window + theme + design_bottom_sheet
     * container already created) with the pre-inflated attach content already set. Callers must NOT call
     * setContentView again; they bind their listeners to {@link #view} and call dialog.show().
     */
    public static final class Prebuilt {
        public final BottomSheetDialog dialog;
        public final View view;
        /** Structural wiring already done at idle (null = not done yet / no prebinder: caller prebinds itself). */
        public volatile AttachSheetRecentMediaBinder.Bound bound;
        Prebuilt(BottomSheetDialog dialog, View view) { this.dialog = dialog; this.view = view; }
    }

    /** Structural bind of a freshly built dialog (see {@link AttachSheetRecentMediaBinder#prebind}). Runs on the main thread at idle. */
    public interface Prebinder {
        AttachSheetRecentMediaBinder.Bound prebind(BottomSheetDialog dialog, View content);
    }

    /** Callers wait this long after the chat is up before {@link #start}; most chats never need the sheet in the first second. */
    public static final long START_DELAY_MS = 1500L;
    /** The folder-list scan (dropdown only) starts this long after the pool does. */
    static final long FOLDER_WARM_DELAY_MS = 3000L;
    /** After a sheet is dismissed, wait this long before building the replacement. */
    static final long REFILL_DELAY_MS = 300L;

    // Thumbnails are pre-decoded once per MediaStore version per process; later chat opens skip it.
    private static volatile long thumbsPreloadedVersion = Long.MIN_VALUE;

    private final AtomicReference<Prebuilt> ready = new AtomicReference<>();
    private AppCompatActivity host;
    private final AtomicBoolean inflating = new AtomicBoolean(false);
    private volatile boolean released;
    /** Memory trim / backgrounded: nothing is built or kept until {@link #rearm()} (or the next take()). */
    private volatile boolean paused;
    private Prebinder prebinder;
    private final Handler main = new Handler(Looper.getMainLooper());

    private HandlerThread thread;
    private Handler bg;
    private LayoutInflater inflater;

    /** Main thread. Starts the background inflate + recents/thumbnail warm-up (no structural prebind). */
    public void start(AppCompatActivity activity, ExecutorService mediaExecutor) {
        start(activity, mediaExecutor, null);
    }

    /** Main thread. Like {@link #start(AppCompatActivity, ExecutorService)} but also prebinds each built dialog at idle. */
    public void start(AppCompatActivity activity, ExecutorService mediaExecutor, Prebinder binder) {
        if (thread != null || released) return;
        host = activity;
        prebinder = binder;
        thread = new HandlerThread("AttachSheetPrewarm", android.os.Process.THREAD_PRIORITY_BACKGROUND);
        thread.start();
        bg = new Handler(thread.getLooper());
        inflater = LayoutInflater.from(activity).cloneInContext(activity);
        scheduleInflate();

        if (AttachSheetRecentMediaBinder.hasMediaAccess(activity)) {
            final Context app = activity.getApplicationContext();
            final DisplayMetrics dm = activity.getResources().getDisplayMetrics();
            final int cellPx = Math.max(1, dm.widthPixels / 4);
            try {
                // First page on the priority thread (what the first tap waits for)...
                AttachMediaExecutors.priority().execute(() -> {
                    if (released) return;
                    RecentMediaCache.warmFirstPage(app, RecentMediaLoader.MEDIA_ALL);
                    final List<RecentMediaLoader.Item> page = RecentMediaCache.firstPage(RecentMediaLoader.MEDIA_ALL);
                    if (page == null || page.isEmpty() || released) return;
                    final long ver = RecentMediaCache.version();
                    if (ver == thumbsPreloadedVersion) return;   // same library state already pre-decoded in this process
                    thumbsPreloadedVersion = ver;
                    main.post(() -> preloadThumbs(app, page, cellPx));
                });
                // ...folder scan (only the "Recents ▾" dropdown needs it; the binder also warms it after open) on the
                // background thread, delayed so it never competes with the first page / thumbnail decodes / sheet build.
                main.postDelayed(() -> {
                    if (released) return;
                    try {
                        mediaExecutor.execute(() -> {
                            if (released) return;
                            RecentMediaCache.warmFolders(app, RecentMediaLoader.MEDIA_ALL);
                        });
                    } catch (Throwable ignored) { /* executor shut down */ }
                }, FOLDER_WARM_DELAY_MS);
            } catch (Throwable ignored) { /* executor already shut down — nothing to warm */ }
        }
    }

    private void preloadThumbs(Context app, List<RecentMediaLoader.Item> page, int cellPx) {
        if (released) return;
        int n = Math.min(RecentMediaCache.preloadThumbs(app), page.size());
        for (int i = 0; i < n; i++) {
            Uri u = page.get(i).uri;
            try {
                RecentMediaGridAdapter.thumbRequest(Glide.with(app), u, cellPx,
                        RecentMediaGridAdapter.thumbOptions(cellPx))
                        .preload(cellPx, cellPx);
            } catch (Throwable ignored) { /* Glide not ready / low memory — skip */ }
        }
    }

    private void scheduleInflate() {
        final Handler h = bg;
        final LayoutInflater inf = inflater;
        if (released || paused || h == null || inf == null || ready.get() != null) return;
        if (!inflating.compareAndSet(false, true)) return;
        h.post(() -> {
            View content = null;
            android.os.Trace.beginSection("AttachSheet#prewarmInflate");
            try {
                if (!released) content = inf.inflate(R.layout.bottom_sheet_attach, null, false);
            } catch (Throwable ignored) {
                // Falls back silently — the call site inflates normally.
            } finally {
                android.os.Trace.endSection();
            }
            final View inflated = content;
            if (inflated == null) { inflating.set(false); return; }
            // Dialog/Window creation must be on the main thread; do it when the main thread is idle so it
            // never competes with a frame. The tap then only has to bind + show().
            new Handler(Looper.getMainLooper()).post(() -> Looper.myQueue().addIdleHandler(() -> {
                android.os.Trace.beginSection("AttachSheet#prebuildDialog");
                try {
                    final AppCompatActivity a = host;
                    if (!released && !paused && a != null && !a.isFinishing() && !a.isDestroyed()) {
                        BottomSheetDialog d = new BottomSheetDialog(a);
                        d.setContentView(inflated);
                        final Prebuilt pb = new Prebuilt(d, inflated);
                        ready.set(pb);
                        scheduleBind(pb);
                    }
                } catch (Throwable ignored) {
                    // Falls back silently — the call site builds the dialog normally.
                } finally {
                    android.os.Trace.endSection();
                    inflating.set(false);
                }
                return false;
            }));
        });
    }

    /** Idle, main thread: structural bind of the pooled dialog, in its own idle slot (never in the same frame as the Dialog build). */
    private void scheduleBind(final Prebuilt pb) {
        final Prebinder binder = prebinder;
        if (binder == null) return;
        main.post(() -> Looper.myQueue().addIdleHandler(() -> {
            // Only if nobody took it in the meantime (take() and this both run on the main thread).
            if (released || ready.get() != pb) return false;
            final AppCompatActivity a = host;
            if (a == null || a.isFinishing() || a.isDestroyed()) return false;
            try {
                final AttachSheetRecentMediaBinder.Bound b = binder.prebind(pb.dialog, pb.view);
                pb.bound = b;
                // Stage 2 (Glide preloader, fling pause) gets its own idle slot so no single idle task is long.
                main.post(() -> Looper.myQueue().addIdleHandler(() -> {
                    if (!released && ready.get() == pb) {
                        try { b.finishPrebind(); } catch (Throwable ignored) { /* open() retries it */ }
                    }
                    return false;
                }));
                // Stage 3 (own idle slot): measure + lay out ONLY the chip grid (no RecyclerView, so nothing binds),
                // which warms the chips' paint/font metrics and label ellipsize; show() then re-measures cheaply.
                main.post(() -> Looper.myQueue().addIdleHandler(() -> {
                    if (!released && ready.get() == pb) warmChipGrid(pb.view);
                    return false;
                }));
            } catch (Throwable t) {
                // Half-wired content must never be handed out: drop it and build a clean one.
                ready.compareAndSet(pb, null);
                scheduleInflate();
            }
            return false;
        }));
    }

    private void warmChipGrid(View content) {
        final AppCompatActivity a = host;
        if (a == null) return;
        final View grid = content.findViewById(R.id.icon_grid_section);
        if (grid == null || grid.getLayoutParams() == null) return;
        android.os.Trace.beginSection("AttachSheet#warmChipGrid");
        try {
            final int w = a.getResources().getDisplayMetrics().widthPixels;
            grid.measure(View.MeasureSpec.makeMeasureSpec(w, View.MeasureSpec.EXACTLY),
                    View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED));
            grid.layout(0, 0, grid.getMeasuredWidth(), grid.getMeasuredHeight());
        } catch (Throwable ignored) {
            // purely a warm-up
        } finally {
            android.os.Trace.endSection();
        }
    }

    /**
     * Main thread. Pre-inflated sheet (dialog + content, usually already prebound), or null (caller builds
     * synchronously). The replacement is built only AFTER this sheet is dismissed, never during its open animation.
     */
    public Prebuilt take() {
        paused = false;   // the user is using the sheet: pooling is worth it again
        final Prebuilt v = ready.getAndSet(null);
        if (v == null) {
            // Nothing was ready (tap came early / pool cold): the caller builds synchronously now; build the
            // next one only after the open animation has settled.
            if (!released) main.postDelayed(this::scheduleInflate, REFILL_DELAY_MS + 500L);
            return null;
        }
        v.dialog.setOnDismissListener(d -> {
            if (!released) main.postDelayed(this::scheduleInflate, REFILL_DELAY_MS);
        });
        return v;
    }

    /**
     * Memory pressure: drop the pooled sheet (dialog Window + ~100 views + adapters) and stop building until
     * {@link #rearm()}. The next tap simply takes the cold path.
     */
    public void trim() {
        paused = true;
        main.removeCallbacksAndMessages(null);
        ready.set(null);
    }

    /** Back in the foreground / pressure gone: build a fresh pooled sheet (after a short settle). */
    public void rearm() {
        if (released || !paused) return;
        paused = false;
        main.postDelayed(this::scheduleInflate, REFILL_DELAY_MS + 500L);
    }

    public void release() {
        released = true;
        main.removeCallbacksAndMessages(null);
        ready.set(null);
        prebinder = null;
        host = null;
        if (thread != null) {
            thread.quitSafely();
            thread = null;
        }
        bg = null;
        inflater = null;
    }
}
