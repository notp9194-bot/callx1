package com.callx.app.conversation.controllers;

import android.content.ComponentCallbacks2;
import android.content.SharedPreferences;
import android.content.res.Configuration;
import android.os.Handler;
import android.os.Looper;
import android.view.LayoutInflater;
import android.view.View;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.appcompat.app.AppCompatActivity;
import androidx.lifecycle.Lifecycle;
import androidx.lifecycle.LifecycleEventObserver;

import com.callx.app.chat.R;
import com.google.android.material.bottomsheet.BottomSheetDialog;

import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.function.Supplier;

/**
 * The attach sheet for BOTH 1-1 chat (ChatMediaController) and group chat (GroupChatActivity).
 *
 * It used to exist twice (~100 lines each: ~12 click lambdas + findViewById on every tap). Now there is one
 * implementation; the surfaces only differ in what each chip DOES, which is the {@link Host}.
 *
 * Tap path (see {@link #show()}):
 *   take the prebuilt dialog -> (already prebound at idle: view lookups, listeners, adapters, preloader)
 *   -> Bound#open() (draft restore + first-page paint) -> dialog.show().
 * Everything else happens at idle, via {@link AttachSheetPrewarmPool}.
 *
 * Owner must call {@link #release()} from onDestroy().
 */
public final class AttachSheetController {

    /** What each chip / callback does on this surface. All calls arrive on the main thread, after the sheet was dismissed where applicable. */
    public interface Host {
        void onGallery();
        void onDocument();
        void onPdf();
        void onAudio();
        void onPoll();
        void onContact();
        void onLocation();
        void onPayment();
        void onEvent();
        void onAiImages();
        /** Camera tile of the Recents grid (sheet is already dismissed). */
        void onCamera();
        /** "More apps" row (the binder dismisses the sheet itself). */
        void onMoreApps();
        /** "See more" row (the binder dismisses the sheet itself). */
        void onSeeMore();
        void onMediaSend(List<RecentMediaLoader.Item> items, String caption, boolean isHD, boolean isViewOnce);
        void onMediaEdit(List<RecentMediaLoader.Item> items, String caption, boolean isHD);
    }

    private final AppCompatActivity activity;
    private final Supplier<ExecutorService> executor;
    private final AttachSheetRecentMediaBinder.Config config;
    private final Host host;
    private final Handler main = new Handler(Looper.getMainLooper());

    private AttachSheetPrewarmPool pool;
    private Runnable startTask;
    private boolean released;
    private boolean poolStarted;
    private long prewarmAtMs;
    private boolean warmSoonPosted;

    // Users who have never opened the attach sheet pay nothing (no inflate, no Dialog window, no MediaStore pass).
    // The first ever open is cold; after it the flag is persisted and every later chat open prewarms as usual.
    private static final String PREFS = "attach_sheet_perf";
    private static final String KEY_USED = "used";
    private static volatile Boolean usedCache;

    private boolean hasUsedBefore() {
        Boolean c = usedCache;
        if (c != null) return c;
        boolean v = false;
        try { v = activity.getSharedPreferences(PREFS, 0).getBoolean(KEY_USED, false); } catch (Throwable ignored) { }
        usedCache = v;
        return v;
    }

    private void markUsed() {
        if (Boolean.TRUE.equals(usedCache)) return;
        usedCache = Boolean.TRUE;
        try { activity.getSharedPreferences(PREFS, 0).edit().putBoolean(KEY_USED, true).apply(); } catch (Throwable ignored) { }
    }

    // Memory: real pressure (not just "UI hidden") drops the pooled sheet; low-end devices also drop it on every stop.
    private final ComponentCallbacks2 trimCallbacks = new ComponentCallbacks2() {
        @Override public void onTrimMemory(int level) {
            if (level >= ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW && level != ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN) {
                final AttachSheetPrewarmPool p = pool;
                if (p != null) p.trim();
            }
        }
        @Override public void onConfigurationChanged(@NonNull Configuration newConfig) { }
        @Override public void onLowMemory() {
            final AttachSheetPrewarmPool p = pool;
            if (p != null) p.trim();
        }
    };
    // Assigned in the constructor: a lambda field initializer cannot read the blank final `activity` (javac: "might not have been initialized").
    private final LifecycleEventObserver lifecycleObserver;

    public AttachSheetController(@NonNull AppCompatActivity activity,
                                 @NonNull Supplier<ExecutorService> mediaExecutor,
                                 @NonNull AttachSheetRecentMediaBinder.Config config,
                                 @NonNull Host host) {
        this.activity = activity;
        this.lifecycleObserver = (src, event) -> {
            final AttachSheetPrewarmPool p = pool;
            if (p == null) return;
            if (event == Lifecycle.Event.ON_STOP && RecentMediaCache.lowEnd(this.activity)) p.trim();
            else if (event == Lifecycle.Event.ON_START) p.rearm();
        };
        this.executor = mediaExecutor;
        this.config = config;
        this.host = host;
    }

    /**
     * Call once after the chat screen is up. Nothing is built here: the pool starts
     * {@link AttachSheetPrewarmPool#START_DELAY_MS} after the next idle, so chat open is never slowed by it.
     */
    public void prewarm() {
        if (pool != null || released) return;
        final AttachSheetPrewarmPool p = new AttachSheetPrewarmPool();
        pool = p;
        prewarmAtMs = android.os.SystemClock.uptimeMillis();
        Looper.myQueue().addIdleHandler(() -> {
            if (pool != p || released) return false;
            startTask = () -> {
                startTask = null;
                if (pool == p && !released && hasUsedBefore()) startPool(p);
            };
            main.postDelayed(startTask, AttachSheetPrewarmPool.START_DELAY_MS);
            return false; // one-shot
        });
    }

    /**
     * Early-intent hook (finger down on the attach button, first focus of the input bar): starts the pool NOW
     * instead of waiting for a first completed open, so even a brand-new user's first sheet is mostly warm.
     * Cheap and idempotent: after the first call it is a boolean check. Main thread.
     */
    public void warmNow() {
        final AttachSheetPrewarmPool p = pool;
        if (p == null || poolStarted || released) return;
        if (startTask != null) { main.removeCallbacks(startTask); startTask = null; }
        startPool(p);
    }

    /**
     * Softer early-intent hook for input-bar focus (which can also happen right at chat open): same as
     * {@link #warmNow()} but never earlier than {@link AttachSheetPrewarmPool#START_DELAY_MS} after the chat came up.
     */
    public void warmSoon() {
        final AttachSheetPrewarmPool p = pool;
        if (p == null || poolStarted || released || warmSoonPosted) return;
        warmSoonPosted = true;
        final long wait = Math.max(0L, AttachSheetPrewarmPool.START_DELAY_MS
                - (android.os.SystemClock.uptimeMillis() - prewarmAtMs));
        main.postDelayed(() -> { if (pool == p) warmNow(); }, wait);
    }

    private void startPool(AttachSheetPrewarmPool p) {
        if (poolStarted || pool != p || released || activity.isFinishing() || activity.isDestroyed()) return;
        poolStarted = true;
        activity.registerComponentCallbacks(trimCallbacks);
        activity.getLifecycle().addObserver(lifecycleObserver);
        p.start(activity, executor.get(), this::prebindSheet);
    }

    public void show() {
        android.os.Trace.beginSection("AttachSheet#open");   // tap -> sheet.show() (see macrobenchmark AttachSheetBenchmark)
        try { showImpl(); } finally { android.os.Trace.endSection(); }
    }

    private void showImpl() {
        // A prebuilt sheet is a dialog + content that are already fully wired. Cold pool / early tap: build it now (old cost).
        final AttachSheetPrewarmPool.Prebuilt pre = pool != null ? pool.take() : null;
        final BottomSheetDialog sheet;
        final View content;
        AttachSheetRecentMediaBinder.Bound bound = null;
        if (pre != null) {
            sheet = pre.dialog;
            content = pre.view;
            bound = pre.bound;
        } else {
            sheet = new BottomSheetDialog(activity);
            content = LayoutInflater.from(activity).inflate(R.layout.bottom_sheet_attach, null);
            sheet.setContentView(content);
        }
        if (bound == null) bound = prebindSheet(sheet, content);   // tap came before the idle prebind
        bound.open();
        sheet.show();
        markUsed();   // every open counts (the pool may already have been started by an early-intent hook)
        if (!poolStarted && pool != null) {
            // First ever open: prewarm for next time, after this open animation has settled.
            final AttachSheetPrewarmPool p = pool;
            main.postDelayed(() -> startPool(p), 800L);
        }
    }

    public void release() {
        released = true;
        if (startTask != null) { main.removeCallbacks(startTask); startTask = null; }
        main.removeCallbacksAndMessages(null);
        if (poolStarted) {
            try { activity.unregisterComponentCallbacks(trimCallbacks); } catch (Throwable ignored) { }
            activity.getLifecycle().removeObserver(lifecycleObserver);
        }
        if (pool != null) { pool.release(); pool = null; }
    }

    // ---- structural wiring: runs once per dialog, at idle (or on a cold tap) --------------------------

    private AttachSheetRecentMediaBinder.Bound prebindSheet(BottomSheetDialog sheet, View v) {
        wireChips(sheet, v);
        return AttachSheetRecentMediaBinder.prebind(activity, sheet, v, executor.get(), config, callbacksFor(sheet));
    }

    private void wireChips(BottomSheetDialog sheet, View v) {
        chip(v, R.id.opt_gallery,  sheet, host::onGallery);
        chip(v, R.id.opt_document, sheet, host::onDocument);
        chip(v, R.id.opt_pdf,      sheet, host::onPdf);
        chip(v, R.id.opt_audio,    sheet, host::onAudio);
        chip(v, R.id.opt_poll,     sheet, host::onPoll);
        chip(v, R.id.opt_contact,  sheet, host::onContact);
        chip(v, R.id.opt_location, sheet, host::onLocation);
        chip(v, R.id.opt_payment,  sheet, host::onPayment);
        chip(v, R.id.opt_event,    sheet, host::onEvent);
        chip(v, R.id.opt_ai_images, sheet, host::onAiImages);
        // Camera is the first tile of the Recents grid (RecentMediaGridAdapter), not a chip.
    }

    private static void chip(View root, int id, BottomSheetDialog sheet, Runnable action) {
        final View chip = root.findViewById(id);
        if (chip != null) chip.setOnClickListener(x -> { sheet.dismiss(); action.run(); });
    }

    private AttachSheetRecentMediaBinder.Callbacks callbacksFor(BottomSheetDialog sheet) {
        return new AttachSheetRecentMediaBinder.Callbacks() {
            @Override public void onCameraTapped() { sheet.dismiss(); host.onCamera(); }
            @Override public void onMoreAppsRequested() { host.onMoreApps(); }
            @Override public void onSeeMoreRequested() { host.onSeeMore(); }
            @Override public void onMediaSend(List<RecentMediaLoader.Item> items, String caption,
                                              boolean isHD, boolean isViewOnce) {
                host.onMediaSend(items, caption, isHD, isViewOnce);
            }
            @Override public void onMediaEdit(List<RecentMediaLoader.Item> items, String caption, boolean isHD) {
                host.onMediaEdit(items, caption, isHD);
            }
        };
    }
}
