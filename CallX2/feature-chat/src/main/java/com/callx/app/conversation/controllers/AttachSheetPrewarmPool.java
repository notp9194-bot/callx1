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
        Prebuilt(BottomSheetDialog dialog, View view) { this.dialog = dialog; this.view = view; }
    }

    private final AtomicReference<Prebuilt> ready = new AtomicReference<>();
    private AppCompatActivity host;
    private final AtomicBoolean inflating = new AtomicBoolean(false);
    private volatile boolean released;

    private HandlerThread thread;
    private Handler bg;
    private LayoutInflater inflater;

    /** Main thread. Starts the background inflate + recents/thumbnail warm-up. */
    public void start(AppCompatActivity activity, ExecutorService mediaExecutor) {
        if (thread != null || released) return;
        host = activity;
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
                    new Handler(Looper.getMainLooper()).post(() -> preloadThumbs(app, page, cellPx));
                });
                // ...folder scan on the background thread, behind nothing the user is waiting on.
                mediaExecutor.execute(() -> {
                    if (released) return;
                    RecentMediaCache.warmFolders(app, RecentMediaLoader.MEDIA_ALL);
                });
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
        if (released || h == null || inf == null || ready.get() != null) return;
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
                    if (!released && a != null && !a.isFinishing() && !a.isDestroyed()) {
                        BottomSheetDialog d = new BottomSheetDialog(a);
                        d.setContentView(inflated);
                        ready.set(new Prebuilt(d, inflated));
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

    /** Main thread. Pre-inflated sheet content, or null (caller inflates synchronously). Refills in the background. */
    public Prebuilt take() {
        Prebuilt v = ready.getAndSet(null);
        scheduleInflate();
        return v;
    }

    public void release() {
        released = true;
        ready.set(null);
        host = null;
        if (thread != null) {
            thread.quitSafely();
            thread = null;
        }
        bg = null;
        inflater = null;
    }
}
