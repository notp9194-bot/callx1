package com.callx.app.conversation.controllers;

import android.content.Context;
import android.graphics.BitmapFactory;
import android.graphics.Bitmap;
import android.net.Uri;
import android.util.Log;
import android.view.ContextThemeWrapper;
import android.view.View;

import androidx.asynclayoutinflater.appcompat.AsyncAppCompatFactory;
import androidx.asynclayoutinflater.view.AsyncLayoutInflater;

import com.bumptech.glide.Glide;
import com.callx.app.chat.R;

/**
 * PERF (advanced optimization #7): pre-inflates MediaEditActivity's root
 * layout (activity_media_edit.xml) on a background thread the moment a
 * camera capture finishes, instead of leaving that inflate to happen
 * synchronously on the main thread inside MediaEditActivity#onCreate() —
 * exactly when the capture→edit transition animation is trying to run.
 *
 * activity_media_edit.xml is a big screen (top toolbar, media preview
 * surface, filter strip, draw tools, emoji row, sticker layer, bottom bar,
 * thumb strip...) so its first inflate is real, one-shot, main-thread work.
 * The tree itself doesn't depend on which photo/video was captured — that's
 * bound in afterwards from Intent extras in onCreate() — so it's safe to
 * build ahead of time and just hand the finished View to the real Activity.
 *
 * Uses androidx.asynclayoutinflater's AppCompat-aware factory (NOT plain
 * android.view.AsyncLayoutInflater with no factory). AsyncLayoutInflater
 * itself lives in androidx.asynclayoutinflater.view (the base artifact);
 * androidx.asynclayoutinflater.appcompat only ships the AsyncAppCompatFactory
 * that gets handed to it — passing that factory in is what installs
 * AppCompat's own view-inflation factory on the background inflate. Without
 * it, widgets like <Button>/<ImageView> would come back as their raw
 * framework versions instead of the tinted AppCompat/Material equivalents
 * setContentView() normally swaps them for.
 *
 * ChatCameraActivity and MediaEditActivity already share the exact same
 * manifest theme (Theme.AppCompat.NoActionBar), so pre-inflating against
 * that theme via an application-Context ContextThemeWrapper — before a real
 * MediaEditActivity Context even exists — resolves attrs/styles identically
 * to how MediaEditActivity's own setContentView() would.
 */
public final class MediaEditPreloadCache {

    private static final String TAG = "MediaEditPreloadCache";

    private static volatile View cachedRoot;
    private static volatile boolean warming;

    private MediaEditPreloadCache() {}

    /** Call as soon as a capture (photo or video) has finished — see
     *  ChatCameraActivity#finishWithResult() — so the inflate gets the
     *  longest possible head start before MediaEditActivity actually
     *  starts. Safe to call more than once; only one warm-up is ever in
     *  flight, and an already-cached, not-yet-consumed tree is left alone. */
    public static void warmUp(Context context) {
        if (cachedRoot != null || warming) return;
        synchronized (MediaEditPreloadCache.class) {
            if (cachedRoot != null || warming) return;
            warming = true;
            try {
                Context themed = new ContextThemeWrapper(
                        context.getApplicationContext(), R.style.Theme_AppCompat_NoActionBar);
                new AsyncLayoutInflater(themed, new AsyncAppCompatFactory()).inflate(
                        R.layout.activity_media_edit, null,
                        (view, resid, parent) -> {
                            cachedRoot = view;
                            warming = false;
                            Log.d(TAG, "activity_media_edit pre-inflated off-thread");
                        });
            } catch (Exception e) {
                // A warm-up failure should never affect the real flow —
                // onCreate() just falls back to its normal synchronous
                // inflate via take() returning null.
                Log.w(TAG, "pre-inflate failed, MediaEditActivity will inflate normally", e);
                warming = false;
            }
        }
    }

    /** MediaEditActivity#onCreate() calls this instead of going straight to
     *  setContentView(R.layout.activity_media_edit). Returns the pre-built
     *  tree if the warm-up finished in time, else null (caller falls back
     *  to a normal synchronous inflate — e.g. MediaEditActivity opened from
     *  the gallery-attach flow instead of a fresh camera capture, or the
     *  async inflate just hadn't finished yet). Consumes the cached tree —
     *  a given pre-inflated View is never handed out twice. */
    public static View take() {
        View root = cachedRoot;
        cachedRoot = null;
        return root;
    }

    /**
     * Companion to warmUp() — call alongside it right after a capture
     * finishes (see ChatCameraActivity#finishWithResult()). Speculatively
     * populates Glide's memory cache with the captured photo/video at the
     * exact two sizes MediaEditActivity will actually request it at once
     * it opens:
     *
     *  - MediaEditActivity#filterThumbSizePx() — the filter-strip thumbs
     *    (refreshFilterThumbs(), one Glide load per filter, all sharing
     *    this one decode once cached) — only paid the first time the user
     *    opens the filter panel, but that first open is exactly when a
     *    cold multi-thumbnail decode would otherwise show up as a stutter.
     *  - MediaEditActivity.THUMB_STRIP_SIZE_PX — the bottom multi-item
     *    thumb strip (rebuildThumbStrip()), built once on onCreate itself.
     *
     * Both call sites use the identical .centerCrop().override(size, size)
     * combo used here — the whole Uri+transformation+size triple has to
     * match exactly for Glide's cache to actually hit, not just the Uri.
     * Fire-and-forget: preload() only populates the cache, never touches
     * an ImageView, and a failed/slow preload simply means those loads
     * fall back to a normal fresh decode later — never blocks anything.
     */
    public static void preloadThumbnails(Context context, Uri uri) {
        try {
            Context app = context.getApplicationContext();
            int filterSizePx = MediaEditActivity.filterThumbSizePx(app);
            Glide.with(app).load(uri).centerCrop()
                    .override(filterSizePx, filterSizePx).preload();
            Glide.with(app).load(uri).centerCrop()
                    .override(MediaEditActivity.THUMB_STRIP_SIZE_PX, MediaEditActivity.THUMB_STRIP_SIZE_PX)
                    .preload();
        } catch (Exception e) {
            Log.w(TAG, "thumbnail preload failed, will decode normally on demand", e);
        }
    }

    // ── v1382: capture-time pre-decode of the editor's first preview bitmap ─────────────────────────────────
    // MediaEditActivity gates its (postponed) enter transition on the first preview, and that preview is a
    // BitmapFactory decode at 1080 on its own bg thread. Starting that decode at capture time (here, off-main) lets
    // it overlap with ChatCameraActivity finishing + ChatActivity building the hero + the editor's launch/onCreate.
    private static final long PRE_DECODE_TTL_MS = 30_000L;
    private static volatile Uri preDecodeUri;
    private static volatile long preDecodeAt;
    private static volatile java.util.concurrent.FutureTask<Bitmap> preDecodeTask;

    /** Same decode the editor does (1080 max side, mutable - the editor's bake path requires a mutable bitmap). */
    private static Bitmap decode1080(android.content.ContentResolver cr, Uri uri) throws Exception {
        final int maxDim = 1080;
        BitmapFactory.Options b = new BitmapFactory.Options();
        b.inJustDecodeBounds = true;
        try (java.io.InputStream in = cr.openInputStream(uri)) { BitmapFactory.decodeStream(in, null, b); }
        int sample = 1;
        while ((b.outWidth / sample) > maxDim || (b.outHeight / sample) > maxDim) sample *= 2;
        b.inJustDecodeBounds = false;
        b.inSampleSize = sample;
        b.inMutable = true;
        try (java.io.InputStream in = cr.openInputStream(uri)) {
            Bitmap bmp = BitmapFactory.decodeStream(in, null, b);
            if (bmp == null) throw new IllegalStateException("decode returned null");
            return bmp;
        }
    }

    public static void preDecodePreview(Context context, final Uri uri) {
        try {
            final android.content.ContentResolver cr = context.getApplicationContext().getContentResolver();
            final java.util.concurrent.FutureTask<Bitmap> t =
                    new java.util.concurrent.FutureTask<>(() -> decode1080(cr, uri));
            preDecodeUri = uri;
            preDecodeAt = android.os.SystemClock.elapsedRealtime();
            preDecodeTask = t;
            com.callx.app.utils.AppBgExecutor.execute(t);
        } catch (Throwable th) {
            preDecodeTask = null;
        }
    }

    /**
     * Editor side (call from ITS background thread, never main): returns the pre-decoded bitmap for exactly this uri
     * (waiting briefly if the decode is still running, so the work is not done twice), else null -> decode normally.
     * One-shot: the bitmap is handed out once (the editor mutates it).
     */
    public static Bitmap takePreDecoded(Uri uri) {
        final java.util.concurrent.FutureTask<Bitmap> t = preDecodeTask;
        if (t == null || uri == null || !uri.equals(preDecodeUri)) return null;
        preDecodeTask = null;
        preDecodeUri = null;
        if (android.os.SystemClock.elapsedRealtime() - preDecodeAt > PRE_DECODE_TTL_MS) { t.cancel(false); return null; }
        try {
            return t.get(1500, java.util.concurrent.TimeUnit.MILLISECONDS);
        } catch (Throwable th) {
            t.cancel(false);
            return null;
        }
    }

    /**
     * v1382: fixed-size (screen) decode of the captured frame for ChatMediaController's shared-element hero. The
     * hero request and this preload use the SAME override + transform, so the Glide key matches regardless of the
     * hero view's measured size (previously only thumb sizes were preloaded -> the hero load was a real decode).
     */
    public static void preloadHero(Context context, Uri uri) {
        try {
            Context app = context.getApplicationContext();
            android.util.DisplayMetrics dm = app.getResources().getDisplayMetrics();
            Glide.with(app).load(uri).override(dm.widthPixels, dm.heightPixels).fitCenter().dontAnimate().preload();
        } catch (Exception e) {
            Log.w(TAG, "hero preload failed, hero will decode normally", e);
        }
    }
}
