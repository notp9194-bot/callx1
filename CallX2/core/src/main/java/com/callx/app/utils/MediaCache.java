package com.callx.app.utils;

import android.content.Context;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.security.MessageDigest;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * MediaCache — Local disk cache for audio, video, and file messages.
 *
 * How it works:
 *   1. URL ka MD5 hash bana ke filename banata hai
 *   2. App ke cache folder mein check karta hai — file hai to seedha return
 *   3. File nahi hai to background mein download karta hai, phir callback deta hai
 *
 * Result: Pehli baar sirf download hota hai. Baar baar kholo — zero data use.
 */
public class MediaCache {

    private static final String TAG       = "MediaCache";
    private static final String DIR_NAME  = "callx_media_cache";
    private static final long   MAX_CACHE = 200L * 1024 * 1024; // 200 MB soft limit: evicts UNPINNED files only
    private static final long   HARD_CAP  = 2048L * 1024 * 1024; // v1497: pinned (played) songs are touched only beyond 2 GB

    private static final ExecutorService sPool =
            Executors.newFixedThreadPool(3);
    private static final Handler sMain =
            new Handler(Looper.getMainLooper());

    // v1493: songs get their own single low-priority download thread (a big song never holds the 3 shared threads that
    // images / voice notes need), and pin()/adopt() run on a light single thread instead of queueing behind downloads.
    private static final java.util.concurrent.ThreadFactory BG_FACTORY = r -> new Thread(() -> {
        try { android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_BACKGROUND); } catch (Throwable ignored) { }
        r.run();
    }, "mc-bg");
    // v1494: 2 threads - one can sit in a long background RESUME of a big song while the other still serves new song downloads.
    private static final ExecutorService sMusicPool = Executors.newFixedThreadPool(2, BG_FACTORY);
    private static final ExecutorService sLight = Executors.newSingleThreadExecutor(BG_FACTORY);

    // v7 PERF: one physical download per cache identity. Viewer, bubble,
    // preload and manual-download paths can all request the same URL in the
    // same frame; they now join one operation instead of competing for the
    // three shared pool threads and writing the same .tmp file.
    private interface DownloadWaiter {
        boolean wantsProgress();
        void onProgress(int percent);
        void onPartial(android.graphics.Bitmap partial);
        void onReady(File file);
        void onError(String reason);
    }

    private static final Object sDownloadLock = new Object();
    private static final java.util.HashMap<String, java.util.ArrayList<DownloadWaiter>>
            sDownloadPending = new java.util.HashMap<>();

    /**
     * The cache URL is the stable identity even when callers use different
     * delivery-transform URLs. Decryption material is part of the identity so
     * a plaintext/recipient-specific request can never join the wrong flight.
     */
    private static String downloadIdentity(String cacheKeyUrl, byte[] decryptKey,
                                           byte[] expectedDigest) {
        return cacheKeyUrl + '\u0000'
                + java.util.Arrays.toString(decryptKey) + '\u0000'
                + java.util.Arrays.toString(expectedDigest);
    }

    private static void dispatchDownloadProgress(String identity, int percent) {
        java.util.ArrayList<DownloadWaiter> waiters;
        synchronized (sDownloadLock) {
            java.util.ArrayList<DownloadWaiter> current = sDownloadPending.get(identity);
            waiters = current == null
                    ? null : new java.util.ArrayList<>(current);
        }
        if (waiters != null) {
            for (DownloadWaiter waiter : waiters) {
                waiter.onProgress(percent);
            }
        }
    }

    private static void dispatchDownloadPartial(String identity,
                                                 android.graphics.Bitmap partial) {
        java.util.ArrayList<DownloadWaiter> waiters;
        synchronized (sDownloadLock) {
            java.util.ArrayList<DownloadWaiter> current = sDownloadPending.get(identity);
            waiters = current == null
                    ? null : new java.util.ArrayList<>(current);
        }
        if (waiters != null) {
            for (DownloadWaiter waiter : waiters) {
                waiter.onPartial(partial);
            }
        }
    }

    private static boolean hasProgressWaiter(String identity) {
        synchronized (sDownloadLock) {
            java.util.ArrayList<DownloadWaiter> waiters = sDownloadPending.get(identity);
            if (waiters != null) {
                for (DownloadWaiter waiter : waiters) {
                    if (waiter.wantsProgress()) return true;
                }
            }
        }
        return false;
    }

    private static void enqueueDownload(Context ctx, String cacheKeyUrl, String fetchUrl,
                                        byte[] decryptKey, byte[] expectedDigest,
                                        DownloadWaiter waiter) {
        enqueueDownload(ctx, cacheKeyUrl, fetchUrl, decryptKey, expectedDigest, waiter, false);
    }

    private static void enqueueDownload(Context ctx, String cacheKeyUrl, String fetchUrl,
                                        byte[] decryptKey, byte[] expectedDigest,
                                        DownloadWaiter waiter, boolean music) {
        final String identity = downloadIdentity(cacheKeyUrl, decryptKey, expectedDigest);
        boolean start = false;
        synchronized (sDownloadLock) {
            java.util.ArrayList<DownloadWaiter> waiters = sDownloadPending.get(identity);
            if (waiters == null) {
                waiters = new java.util.ArrayList<>(2);
                sDownloadPending.put(identity, waiters);
                start = true;
            }
            if (waiter != null) waiters.add(waiter);
        }
        if (!start) return;

        (music ? sMusicPool : sPool).execute(() -> {
            File result = null;
            try {
                result = downloadWithProgress(ctx, cacheKeyUrl, fetchUrl, decryptKey,
                        expectedDigest, new ProgressTick() {
                            @Override public void onTick(int percent) {
                                dispatchDownloadProgress(identity, percent);
                            }
                            @Override public void onPartial(android.graphics.Bitmap partial) {
                                dispatchDownloadPartial(identity, partial);
                            }
                            @Override public boolean wantsPartial() {
                                return hasProgressWaiter(identity);
                            }
                        });
            } catch (Exception e) {
                Log.e(TAG, "Shared download error: " + e.getMessage());
            }

            java.util.ArrayList<DownloadWaiter> waiters;
            synchronized (sDownloadLock) {
                waiters = sDownloadPending.remove(identity);
            }
            if (waiters == null) return;
            if (result != null && result.exists()) {
                for (DownloadWaiter pending : waiters) {
                    pending.onReady(result);
                }
            } else {
                for (DownloadWaiter pending : waiters) {
                    pending.onError("Download failed or storage issue");
                }
            }
        });
    }

    public interface Callback {
        void onReady(File file);
        void onError(String reason);
    }

    /** Used by the WhatsApp-style manual-download pill (image bubbles). */
    public interface ProgressCallback {
        void onProgress(int percent);
        /**
         * Optional: a coarse-to-sharp preview decoded from the file WHILE it
         * is still downloading (progressive-JPEG full images only — see
         * {@link CloudinaryUploader#deriveProgressiveFullUrl}). Fires zero or
         * more times, always before {@link #onReady}, each call sharper than
         * the last. Default no-op so every existing plain/video/audio/file
         * caller (which never gets this — see {@link #downloadWithProgress}
         * for exactly which path fires it) needs no changes.
         */
        default void onPartialBitmap(android.graphics.Bitmap partial) {}
        void onReady(File file);
        void onError(String reason);
    }

    public interface SizeCallback {
        void onSize(long bytes);
        void onError(String reason);
    }

    /** Advance #5 — callback for {@link #fetchEarlyPreview}. Always invoked
     *  on the main thread, and only ever called when a bitmap actually
     *  decoded (never fired with null — a failed/empty attempt just never
     *  calls back at all, so callers don't need a null check). */
    public interface EarlyPreviewCallback {
        void onPreview(android.graphics.Bitmap bitmap);
    }

    // Advance #5: how much of the progressive-JPEG full image to pull for
    // the early Range preview. A progressive JPEG's first scans (DC/low-
    // frequency AC) land in the first several KB of the file — enough for a
    // genuinely sharper-than-ThumbHash preview frame — long before the real
    // download (below) reaches its own first partial-decode milestone (see
    // downloadWithProgress's 20/45/70% ladder). Deliberately small: this is
    // a throwaway parallel fetch, not the real download.
    private static final int EARLY_PREVIEW_RANGE_BYTES = 28 * 1024;

    /**
     * Advance #5 — fires a tiny HTTP Range request (first
     * {@link #EARLY_PREVIEW_RANGE_BYTES} bytes only) against a
     * progressive-JPEG full-image URL (see
     * {@link CloudinaryUploader#deriveProgressiveFullUrl}) and, if enough
     * scan data landed inside that range to decode anything, hands back an
     * early sharp(er) preview — runs fully in parallel with, and
     * independently of, the real {@link #getWithProgress} download below;
     * the bytes read here are never written to the on-disk cache file, this
     * is a decode-and-discard preview read only.
     *
     * Best-effort by construction, matching the milestone partial-decode in
     * {@link #downloadWithProgress}: a CDN that ignores the Range header
     * (serves 200 with the full body — still fine, this just stops reading
     * once the cap is hit) or scan data that's truncated mid-frame and
     * fails to decode simply means the callback never fires; the caller's
     * existing ThumbHash placeholder / download-progress partials cover
     * that case exactly as before this method existed. Never call this for
     * a Media-E2E URL — same restriction as deriveProgressiveFullUrl
     * (ciphertext isn't decodable Cloudinary-side or client-side before the
     * full GCM tag verifies).
     */
    public static void fetchEarlyPreview(String url, EarlyPreviewCallback cb) {
        if (url == null || url.isEmpty() || cb == null) return;
        sPool.execute(() -> {
            HttpURLConnection conn = null;
            try {
                conn = (HttpURLConnection) new URL(url).openConnection();
                conn.setRequestProperty("Range", "bytes=0-" + (EARLY_PREVIEW_RANGE_BYTES - 1));
                conn.setConnectTimeout(8_000);
                conn.setReadTimeout(8_000);
                conn.setInstanceFollowRedirects(true);
                conn.connect();
                int code = conn.getResponseCode();
                // 206 = server honored Range (Cloudinary does); 200 = server
                // ignored it and is sending the whole file from the start —
                // either way just read up to the cap below and stop there.
                if (code != HttpURLConnection.HTTP_PARTIAL && code != HttpURLConnection.HTTP_OK) return;
                byte[] buf = new byte[EARLY_PREVIEW_RANGE_BYTES];
                int total = 0;
                try (InputStream in = conn.getInputStream()) {
                    int n;
                    while (total < buf.length && (n = in.read(buf, total, buf.length - total)) != -1) {
                        total += n;
                    }
                }
                if (total <= 0) return;
                android.graphics.BitmapFactory.Options opts = new android.graphics.BitmapFactory.Options();
                opts.inSampleSize = 4; // cheap decode — transient preview, not the final render
                android.graphics.Bitmap partial =
                        android.graphics.BitmapFactory.decodeByteArray(buf, 0, total, opts);
                if (partial != null) {
                    sMain.post(() -> cb.onPreview(partial));
                }
            } catch (Exception ignored) {
                // Best-effort — see javadoc above. The real download's own
                // progress/partial/onReady path is completely unaffected.
            } finally {
                if (conn != null) conn.disconnect();
            }
        });
    }

    // In-memory only — avoids a HEAD request every time a bubble rebinds
    // during scroll. Cleared naturally on process death.
    private static final java.util.concurrent.ConcurrentHashMap<String, Long> sRemoteSizeCache =
            new java.util.concurrent.ConcurrentHashMap<>();

    // v426 PERF: in-flight HEAD dedupe. Several rows (or the same row bound
    // twice before the first HEAD returns) asking for the same URL used to
    // each fire their own HEAD request. Now the first one goes out and every
    // other caller just joins its waiter list. Guarded by its own monitor.
    private static final java.util.HashMap<String, java.util.ArrayList<SizeCallback>> sSizePending =
            new java.util.HashMap<>();

    // v426 PERF: bumped whenever this class deletes cache files (invalidate,
    // clearAll, LRU eviction). Lets callers keep an in-memory "this URL is
    // already on disk" positive cache (see MessagePagingAdapter#getCachedFileFast)
    // and drop it the moment any file may have disappeared, instead of
    // re-stat()ing the disk on every bind "just in case".
    private static final java.util.concurrent.atomic.AtomicInteger sGeneration =
            new java.util.concurrent.atomic.AtomicInteger();

    /** Changes every time cache files may have been deleted. */
    public static int generation() { return sGeneration.get(); }

    /**
     * Fetches the remote file size (Content-Length) for the "139 kB"-style
     * label shown on the un-downloaded media pill, without downloading the
     * file itself. Cached in memory per URL.
     */
    public static void getRemoteSize(Context ctx, String url, SizeCallback cb) {
        if (url == null || url.isEmpty()) {
            if (cb != null) cb.onError("Invalid URL");
            return;
        }
        Long cached = sRemoteSizeCache.get(url);
        if (cached != null) {
            if (cb != null) cb.onSize(cached);
            return;
        }
        File already = getCached(ctx, url);
        if (already != null) {
            long len = already.length();
            sRemoteSizeCache.put(url, len);
            if (cb != null) cb.onSize(len);
            return;
        }
        synchronized (sSizePending) {
            java.util.ArrayList<SizeCallback> waiters = sSizePending.get(url);
            if (waiters != null) {           // same URL already in flight — just join it
                if (cb != null) waiters.add(cb);
                return;
            }
            waiters = new java.util.ArrayList<>(2);
            if (cb != null) waiters.add(cb);
            sSizePending.put(url, waiters);
        }
        sPool.execute(() -> {
            HttpURLConnection conn = null;
            long len = -1L;
            String err = null;
            try {
                conn = (HttpURLConnection) new URL(url).openConnection();
                conn.setRequestMethod("HEAD");
                conn.setConnectTimeout(10_000);
                conn.setReadTimeout(10_000);
                conn.setInstanceFollowRedirects(true);
                conn.connect();
                len = conn.getContentLengthLong();
                if (len > 0) sRemoteSizeCache.put(url, len);
            } catch (Exception e) {
                err = e.getMessage();
            } finally {
                if (conn != null) conn.disconnect();
            }
            final long finalLen = len;
            final String finalErr = err;
            final java.util.ArrayList<SizeCallback> waiters;
            synchronized (sSizePending) { waiters = sSizePending.remove(url); }
            if (waiters == null || waiters.isEmpty()) return;
            sMain.post(() -> {
                for (SizeCallback w : waiters) {
                    if (finalErr != null) w.onError(finalErr);
                    else if (finalLen > 0) w.onSize(finalLen);
                    else w.onError("Unknown size");
                }
            });
        });
    }

    /**
     * Same as {@link #get} but reports live percentage while downloading —
     * powers the manual-download pill on received image bubbles. If already
     * cached, jumps straight to onReady (no progress callbacks).
     */
    public static void getWithProgress(Context ctx, String url, ProgressCallback cb) {
        getWithProgress(ctx, url, null, cb);
    }

    /** Media E2E (image) variant of {@link #getWithProgress(Context, String, ProgressCallback)} —
     *  see {@link #get(Context, String, byte[], Callback)} for what {@code decryptKey} does. */
    public static void getWithProgress(Context ctx, String url, byte[] decryptKey, ProgressCallback cb) {
        getWithProgress(ctx, url, decryptKey, null, cb);
    }

    /**
     * Media E2E variant that also verifies a WhatsApp-style ciphertext
     * SHA-256 digest (see MediaE2ECrypto.KeyEnvelope#fullDigest /
     * #thumbDigest) as the bytes come off the network, BEFORE the caller
     * ever sees the decrypted file. On a mismatch — a corrupted or tampered
     * download — this fails cleanly via {@code onError} instead of letting
     * the caller silently trust a bad file (GCM would eventually catch it
     * too, but only after fully decrypting; this catches it immediately
     * with a clear reason). Pass null for {@code expectedDigest} to skip
     * this check (e.g. a legacy v1 message that never carried one).
     */
    public static void getWithProgress(Context ctx, String url, byte[] decryptKey,
                                        byte[] expectedDigest, ProgressCallback cb) {
        getWithProgress(ctx, url, url, decryptKey, expectedDigest, cb);
    }

    /**
     * Same as {@link #getWithProgress(Context, String, byte[], byte[], ProgressCallback)}
     * but downloads from a DIFFERENT url ({@code fetchUrl}) than the one used
     * to key the on-disk cache / dedupe ({@code cacheKeyUrl}) — lets a caller
     * request a Cloudinary delivery-transform variant (e.g.
     * {@link CloudinaryUploader#deriveProgressiveFullUrl}) for the actual
     * network bytes while every other lookup in the app (MediaCache.getCached,
     * the in-memory bitmap pool, downloadingMediaUrls dedupe, the
     * tap-to-view/MediaViewerActivity intent, etc.) keeps using the message's
     * real, stable {@code mediaUrl} as the key — so switching the delivery
     * transform never causes a cache miss/re-download loop against code that
     * still looks things up by the original URL. Pass {@code cacheKeyUrl}
     * for both if there's no separate delivery variant (that's what every
     * other overload above does).
     */
    public static void getWithProgress(Context ctx, String cacheKeyUrl, String fetchUrl,
                                        byte[] decryptKey, byte[] expectedDigest, ProgressCallback cb) {
        if (ctx == null || cacheKeyUrl == null || cacheKeyUrl.isEmpty()) {
            if (cb != null) cb.onError("Invalid URL");
            return;
        }
        File cached = cacheFileFor(ctx, cacheKeyUrl);
        if (cached != null && cached.exists() && cached.length() > 0) {
            if (cb != null) cb.onReady(cached);
            return;
        }
        String actualFetchUrl = (fetchUrl == null || fetchUrl.isEmpty()) ? cacheKeyUrl : fetchUrl;
        enqueueDownload(ctx, cacheKeyUrl, actualFetchUrl, decryptKey, expectedDigest,
                new DownloadWaiter() {
            @Override public boolean wantsProgress() { return true; }
            @Override public void onProgress(int percent) {
                if (cb != null) sMain.post(() -> cb.onProgress(percent));
            }
            @Override public void onPartial(android.graphics.Bitmap partial) {
                if (cb != null) sMain.post(() -> cb.onPartialBitmap(partial));
            }
            @Override public void onReady(File result) {
                sMain.post(() -> { if (cb != null) cb.onReady(result); });
            }
            @Override public void onError(String reason) {
                sMain.post(() -> { if (cb != null) cb.onError(reason); });
            }
        });
    }

    private interface ProgressTick {
        void onTick(int percent);
        /** Default no-op — only the plaintext image path (see
         *  {@link #downloadWithProgress}) ever calls this. */
        default void onPartial(android.graphics.Bitmap partial) {}
        /** Avoids partial bitmap decodes when only non-progress callers joined. */
        default boolean wantsPartial() { return false; }
    }

    // PERF: ~30fps ceiling on progress ticks. The percent-changed dedupe
    // below already caps this at ~100 calls per download total, but on a
    // fast LAN/wifi connection all 100 of those percent jumps can land
    // within a couple hundred ms — a burst of onProgress() calls (each one
    // a sMain.post() + a canvas invalidate()) far above the display's real
    // refresh rate, which the UI can never actually show anyway. Gating
    // ticks to one every ~33ms throttles that burst to something the
    // screen can actually render, with zero visible difference (the eye
    // can't tell 30 progress updates/sec from 300). percent == 100 (or the
    // dedupe's implicit "final tick") is never throttled — completion must
    // always land immediately so onReady()'s swap-in isn't preceded by a
    // stale percentage frozen mid-throttle-window.
    private static final long PROGRESS_TICK_MIN_INTERVAL_MS = 33L;

    /**
     * Sabse pehle local cache check karta hai.
     * Agar file exist karti hai — turant callback (zero network).
     * Agar nahi hai — background mein download karke callback deta hai.
     */
    public static void get(Context ctx, String url, Callback cb) {
        get(ctx, url, null, cb);
    }

    /**
     * Media E2E (image): same as {@link #get(Context, String, Callback)},
     * but when {@code decryptKey} is non-null the downloaded bytes are
     * streamed through {@link MediaE2ECrypto#decryptStream} before ever
     * touching disk — the cache file on disk holds only the decrypted
     * plaintext image, the ciphertext only ever exists transiently as it
     * comes off the network socket. Everything downstream (Glide loading
     * from the returned File, the bitmap pool, etc.) needs no changes at
     * all, since it just sees a normal decoded-image file either way.
     * Pass null for every non-encrypted message (audio/video/file/gif/
     * sticker, or an image sent before this feature existed) — unchanged
     * behavior.
     */
    public static void get(Context ctx, String url, byte[] decryptKey, Callback cb) {
        get(ctx, url, decryptKey, null, cb);
    }

    /** Digest-verifying variant of {@link #get(Context, String, byte[], Callback)} —
     *  see {@link #getWithProgress(Context, String, byte[], byte[], ProgressCallback)}
     *  for what {@code expectedDigest} does. Pass null to skip verification. */
    public static void get(Context ctx, String url, byte[] decryptKey, byte[] expectedDigest, Callback cb) {
        if (ctx == null || url == null || url.isEmpty()) {
            if (cb != null) cb.onError("Invalid URL");
            return;
        }

        File cached = cacheFileFor(ctx, url);
        if (cached != null && cached.exists() && cached.length() > 0) {
            Log.d(TAG, "Cache HIT: " + cached.getName() + " (" + cached.length() + " bytes)");
            if (cb != null) cb.onReady(cached);
            return;
        }

        Log.d(TAG, "Cache MISS — downloading: " + url);
        enqueueDownload(ctx, url, url, decryptKey, expectedDigest, new DownloadWaiter() {
            @Override public boolean wantsProgress() { return false; }
            @Override public void onProgress(int percent) {}
            @Override public void onPartial(android.graphics.Bitmap partial) {}
            @Override public void onReady(File result) {
                Log.d(TAG, "Download succeeded, file: " + result.getAbsolutePath());
                sMain.post(() -> {
                    if (cb != null) cb.onReady(result);
                });
            }
            @Override public void onError(String reason) {
                Log.e(TAG, reason);
                sMain.post(() -> {
                    if (cb != null) cb.onError(reason);
                });
            }
        });
    }

    /** v1493: background song download (any key / none) on the dedicated low-priority song thread. */
    public static void getMusic(Context ctx, String url, byte[] decryptKey, Callback cb) {
        if (ctx == null || url == null || url.isEmpty()) {
            if (cb != null) cb.onError("Invalid URL");
            return;
        }
        final File cached = cacheFileFor(ctx, url);
        if (cached != null && cached.exists() && cached.length() > 0) {
            if (cb != null) sMain.post(() -> cb.onReady(cached));
            return;
        }
        enqueueDownload(ctx, url, url, decryptKey, null, new DownloadWaiter() {
            @Override public boolean wantsProgress() { return false; }
            @Override public void onProgress(int percent) {}
            @Override public void onPartial(android.graphics.Bitmap partial) {}
            @Override public void onReady(File result) { sMain.post(() -> { if (cb != null) cb.onReady(result); }); }
            @Override public void onError(String reason) { sMain.post(() -> { if (cb != null) cb.onError(reason); }); }
        }, true);
    }

    /** v1497: where partial songs (tee file + bitmap) live - filesDir, so the OS does not wipe them with the cache. Never null. */
    public static File songTeeDir(Context ctx) {
        try {
            final File d = new File(ctx.getApplicationContext().getFilesDir(), "callx_song_tee");
            if (d.isDirectory() || d.mkdirs()) return d;
        } catch (Throwable ignored) { }
        return ctx.getApplicationContext().getCacheDir();
    }

    /** v1494: deletes a song tee temp file together with its bitmap sidecar. */
    public static void deleteSongTee(File tmp) {
        if (tmp == null) return;
        tmp.delete();
        SongTee.mapFileFor(tmp).delete();
    }

    /** v1494: long-running song work (background resume of a partial song) - never on the shared 4-thread AppBgExecutor. */
    public static void runSong(Runnable task) {
        if (task == null) return;
        try { sMusicPool.execute(task); } catch (Throwable ignored) { }
    }

    /**
     * v1494: removes orphaned song tee files ({@code songtee_*.tmp} + their {@code .map} bitmaps in the app cache root)
     * that were not touched for 24 h - left behind by an app kill or a failed resume. A file that is still being written
     * has a fresh timestamp and is never touched. At most once per 6 h per process; runs on the light thread.
     */
    private static volatile long sLastSweepAt = 0L;
    private static void sweepSongTmp(Context ctx) {
        final long nowMs = android.os.SystemClock.elapsedRealtime();
        if (sLastSweepAt != 0L && nowMs - sLastSweepAt < 6L * 3600_000L) return;
        sLastSweepAt = nowMs;
        final Context app = ctx.getApplicationContext();
        sLight.execute(() -> {
            try {
                final long now = System.currentTimeMillis();
                // v1497: partials live in filesDir and survive 14 days untouched (was 24 h in cacheDir)
                final File[] list = songTeeDir(app).listFiles((d, n) -> n.startsWith("songtee_"));
                if (list != null) for (File f : list) if (f.lastModified() < now - 14L * 24 * 3600_000L) f.delete();
                // legacy v1493-v1495 partials in the cache root are no longer used by anyone
                final File root = app.getCacheDir();
                final File[] old = root == null ? null : root.listFiles((d, n) -> n.startsWith("songtee_"));
                if (old != null) for (File f : old) if (f.lastModified() < now - 24L * 3600_000L) f.delete();
            } catch (Throwable ignored) { }
        });
    }

    /**
     * v1493: hands a COMPLETE plaintext temp file to the cache by rename (same filesystem) instead of copying every byte
     * again; falls back to {@link #put} when the rename is refused. {@code onDone} runs on the light thread either way.
     */
    public static void adopt(Context ctx, String url, File src, Runnable onDone) {
        if (ctx == null || url == null || url.isEmpty() || src == null || !src.exists()) {
            if (onDone != null) onDone.run();
            return;
        }
        final Context app = ctx.getApplicationContext();
        sLight.execute(() -> {
            boolean moved = false;
            try {
                if (!src.exists()) { if (onDone != null) onDone.run(); return; }   // another pass already adopted it - never delete its result
                evictIfNeeded(app);
                final File out = cacheFileFor(app, url);
                if (out != null && src.length() > 0) {
                    if (out.exists()) out.delete();
                    moved = src.renameTo(out);
                }
            } catch (Throwable ignored) { }
            if (moved) { if (onDone != null) { try { onDone.run(); } catch (Throwable ignored) { } } }
            else put(app, url, android.net.Uri.fromFile(src), onDone);   // copy fallback; onDone runs after it
        });
    }

    /**
     * Sirf check karo — download mat karo.
     * Returns null agar cached nahi hai.
     */
    public static File getCached(Context ctx, String url) {
        if (ctx == null || url == null || url.isEmpty()) return null;
        // v1058: hot path (chat bind / warm): memoized dir + memoized file name, ONE stat (length() is 0 for a
        // missing file). Was: cacheDir() = ~5 syscalls + 4 Log.d concats, URL parse, MD5 w/ String.format, 2 stats.
        File f = lookupFileFor(ctx, url);
        return (f != null && f.length() > 0) ? f : null;
    }

    /**
     * Deletes the cached copy of {@code url} (plus any half-written .tmp).
     * Used when a "cached" file turns out to be undecodable — truncated, or
     * ciphertext that an old key-less prefetch saved as if it were the image —
     * so it stops passing {@link #getCached}'s "is it downloaded?" test (which
     * made the chat bubble show it as downloaded and the viewer open to a
     * black screen forever). After this the media simply reads as "not
     * downloaded" again and can be re-fetched properly.
     */
    public static boolean invalidate(Context ctx, String url) {
        if (ctx == null || url == null || url.isEmpty()) return false;
        File f = cacheFileFor(ctx, url);
        if (f == null) return false;
        boolean deleted = f.exists() && f.delete();
        File tmp = new File(f.getParentFile(), f.getName() + ".tmp");
        if (tmp.exists()) tmp.delete();
        sRemoteSizeCache.remove(url);
        sGeneration.incrementAndGet(); // v426: any positive "is cached" memo is now stale
        Log.w(TAG, "invalidate(): dropped undecodable cache entry " + f.getName() + " deleted=" + deleted);
        return deleted;
    }

    /**
     * Seeds the cache with a LOCAL file for a given remote URL — used right
     * after a successful upload so the sender can immediately self-play
     * their own just-sent media without re-downloading it (and, for
     * E2E-encrypted media, without needing to decrypt it — the sender
     * already has the plaintext locally, and {@link #get} intentionally
     * never derives the decrypt key for the sender's own outgoing message).
     * No-op (silently) on any failure — self-playback just falls back to
     * the normal decrypt/download path if seeding didn't happen.
     */
    public static void put(Context ctx, String url, android.net.Uri sourceUri) {
        put(ctx, url, sourceUri, null);
    }

    /** Same as {@link #put(Context, String, android.net.Uri)}; {@code onDone} runs on the pool thread
     *  after the copy finished (or failed) — lets the caller delete a temp source file only once it is safe. */
    public static void put(Context ctx, String url, android.net.Uri sourceUri, Runnable onDone) {
        if (ctx == null || url == null || url.isEmpty() || sourceUri == null) {
            if (onDone != null) onDone.run();
            return;
        }
        sPool.execute(() -> {
            File tmp = null;
            try {
                evictIfNeeded(ctx);
                File out = cacheFileFor(ctx, url);
                if (out == null) return;
                tmp = new File(out.getParentFile(), out.getName() + ".seed.tmp");
                try (InputStream in = ctx.getContentResolver().openInputStream(sourceUri);
                     FileOutputStream fos = new FileOutputStream(tmp)) {
                    if (in == null) return;
                    byte[] buf = new byte[65536];
                    int n;
                    while ((n = in.read(buf)) != -1) fos.write(buf, 0, n);
                    fos.flush();
                    /* v1255 PERF: no fsync - re-downloadable cache file, tmp+rename keeps it atomic (fsync cost 50-300 ms per song) */
                }
                if (tmp.exists() && tmp.length() > 0) {
                    if (out.exists()) out.delete();
                    if (!tmp.renameTo(out)) tmp.delete();
                }
            } catch (Exception e) {
                Log.w(TAG, "put() seed-cache failed for " + url + ": " + e.getMessage());
            } finally {
                if (tmp != null && tmp.exists()) tmp.delete();
                if (onDone != null) { try { onDone.run(); } catch (Exception ignored) {} }
            }
        });
    }

    /**
     * Cache size check (bytes mein).
     */
    public static long getCacheSizeBytes(Context ctx) {
        // v1255 PERF: no per-file Log.d (one string concat + logcat IPC per cached file, on EVERY download).
        File dir = cacheDir(ctx);
        if (dir == null) return 0;
        long total = 0;
        File[] files = dir.listFiles();
        if (files != null) for (File f : files) total += f.length();
        return total;
    }

    /**
     * Poora media cache saaf karo.
     */
    public static void clearAll(Context ctx) {
        sPool.execute(() -> {
            File dir = cacheDir(ctx);
            if (dir == null) return;
            File[] files = dir.listFiles();
            if (files != null) for (File f : files) f.delete();
            sGeneration.incrementAndGet(); // v426: see generation()
            Log.d(TAG, "Media cache cleared");
        });
    }

    private static File download(Context ctx, String urlStr) {
        return download(ctx, urlStr, null, null);
    }

    /** @param decryptKey non-null for a Media-E2E image — bytes are decrypted
     *  (see {@link MediaE2ECrypto#decryptStream}) as they're written, so the
     *  cache file on disk ends up holding plaintext, never ciphertext.
     *  @param expectedDigest optional WhatsApp-style ciphertext SHA-256 (see
     *  MediaE2ECrypto.KeyEnvelope) — when non-null, the raw bytes read off
     *  the network are hashed as they stream through decryptStream, and
     *  compared against this once the stream ends; a mismatch is treated as
     *  a failed download (deletes the partial file, returns null) rather
     *  than silently caching a corrupted/tampered result. */
    private static File download(Context ctx, String urlStr, byte[] decryptKey, byte[] expectedDigest) {
        HttpURLConnection conn = null;
        try {
            evictIfNeeded(ctx);

            URL url = new URL(urlStr);
            conn = (HttpURLConnection) url.openConnection();
            conn.setConnectTimeout(15_000);
            conn.setReadTimeout(60_000);
            conn.setInstanceFollowRedirects(true);
            conn.connect();

            int code = conn.getResponseCode();
            if (code != HttpURLConnection.HTTP_OK) {
                Log.w(TAG, "HTTP " + code + " for " + urlStr);
                return null;
            }

            File out = cacheFileFor(ctx, urlStr);
            if (out == null) {
                Log.e(TAG, "Could not determine cache file path");
                return null;
            }

            // Clear existing partial file
            if (out.exists()) out.delete();

            File tmpDir = out.getParentFile();
            if (tmpDir == null || !tmpDir.exists()) {
                Log.e(TAG, "Cache directory does not exist: " + tmpDir);
                return null;
            }

            File tmp = new File(tmpDir, out.getName() + ".tmp");
            if (tmp.exists()) tmp.delete();

            java.security.DigestInputStream digestIn = null;
            try (InputStream rawIn = conn.getInputStream();
                 FileOutputStream fos = new FileOutputStream(tmp)) {
                InputStream in = rawIn;
                if (decryptKey != null && expectedDigest != null) {
                    // Hash the CIPHERTEXT bytes as they're read for decryption
                    // (not the plaintext being written out) — that's what the
                    // sender's digest in the envelope was computed over.
                    digestIn = new java.security.DigestInputStream(rawIn, MessageDigest.getInstance("SHA-256"));
                    in = digestIn;
                }
                if (decryptKey != null) {
                    MediaE2ECrypto.decryptStream(in, fos, decryptKey);
                } else {
                    byte[] buf = new byte[65536];
                    int n;
                    while ((n = in.read(buf)) != -1) fos.write(buf, 0, n);
                }
                fos.flush();
                /* v1255 PERF: no fsync - re-downloadable cache file, tmp+rename keeps it atomic (fsync cost 50-300 ms per song) */
            }

            if (digestIn != null) {
                byte[] actual = digestIn.getMessageDigest().digest();
                if (!MediaE2ECrypto.digestsEqual(actual, expectedDigest)) {
                    Log.w(TAG, "Digest mismatch for " + urlStr + " — corrupted or tampered download, discarding");
                    if (tmp.exists()) tmp.delete();
                    return null;
                }
            }

            if (tmp.exists() && tmp.length() > 0) {
                if (tmp.renameTo(out)) {
                    Log.d(TAG, "Cached: " + out.getAbsolutePath() + " (" + out.length() + " bytes)");
                    return out;
                } else {
                    Log.w(TAG, "Failed to rename temp to final: " + tmp.getAbsolutePath() + " → " + out.getAbsolutePath());
                    if (tmp.exists()) tmp.delete();
                    return null;
                }
            } else {
                Log.w(TAG, "Temp file empty or not created: " + tmp.getAbsolutePath());
                if (tmp.exists()) tmp.delete();
            }
            return null;

        } catch (Exception e) {
            Log.e(TAG, "Download error: " + e.getMessage());
            return null;
        } finally {
            if (conn != null) conn.disconnect();
        }
    }

    private static File downloadWithProgress(Context ctx, String cacheKeyUrl, String fetchUrl, ProgressTick tick) {
        return downloadWithProgress(ctx, cacheKeyUrl, fetchUrl, null, null, tick);
    }

    private static File downloadWithProgress(Context ctx, String cacheKeyUrl, String fetchUrl,
                                              byte[] decryptKey, ProgressTick tick) {
        return downloadWithProgress(ctx, cacheKeyUrl, fetchUrl, decryptKey, null, tick);
    }

    /** @param cacheKeyUrl determines the on-disk cache filename (via
     *  {@link #cacheFileFor}) — always the message's real, stable URL.
     *  @param fetchUrl the URL actually opened over the network — normally
     *  the same as {@code cacheKeyUrl}, but callers can pass a Cloudinary
     *  delivery-transform variant instead (see the
     *  {@link #getWithProgress(Context, String, String, byte[], byte[], ProgressCallback)}
     *  overload's doc).
     *  @param expectedDigest see {@link #download(Context, String, byte[], byte[])} —
     *  same WhatsApp-style ciphertext SHA-256 check, applied here too. */
    private static File downloadWithProgress(Context ctx, String cacheKeyUrl, String fetchUrl, byte[] decryptKey,
                                              byte[] expectedDigest, ProgressTick tick) {
        HttpURLConnection conn = null;
        try {
            evictIfNeeded(ctx);

            URL url = new URL(fetchUrl);
            conn = (HttpURLConnection) url.openConnection();
            conn.setConnectTimeout(15_000);
            conn.setReadTimeout(60_000);
            conn.setInstanceFollowRedirects(true);
            conn.connect();

            int code = conn.getResponseCode();
            if (code != HttpURLConnection.HTTP_OK) {
                Log.w(TAG, "HTTP " + code + " for " + fetchUrl);
                return null;
            }

            long total = conn.getContentLengthLong(); // -1 if unknown
            if (total > 0) sRemoteSizeCache.put(cacheKeyUrl, total);

            File out = cacheFileFor(ctx, cacheKeyUrl);
            if (out == null) return null;
            if (out.exists()) out.delete();

            File tmpDir = out.getParentFile();
            if (tmpDir == null || !tmpDir.exists()) return null;

            File tmp = new File(tmpDir, out.getName() + ".tmp");
            if (tmp.exists()) tmp.delete();

            java.security.DigestInputStream digestIn = null;
            try (InputStream rawIn = conn.getInputStream();
                 FileOutputStream fos = new FileOutputStream(tmp)) {
                if (decryptKey != null) {
                    // Hash the CIPHERTEXT bytes as they're read for decryption
                    // when an expected digest was supplied — same file-hash
                    // check as the plain download() path, just layered under
                    // the progress-counting wrapper below.
                    InputStream hashSource = rawIn;
                    if (expectedDigest != null) {
                        digestIn = new java.security.DigestInputStream(rawIn, MessageDigest.getInstance("SHA-256"));
                        hashSource = digestIn;
                    }
                    // Progress is tracked off ciphertext bytes read (the chunk
                    // length/tag framing overhead is negligible — a few dozen
                    // bytes per 64KB — so this tracks real download progress
                    // closely enough for the UI's percentage pill).
                    long[] downloadedHolder = {0};
                    int[] lastPercentHolder = {-1};
                    long[] lastTickAtHolder = {0L};
                    InputStream counting = new java.io.FilterInputStream(hashSource) {
                        @Override public int read(byte[] b, int off, int len) throws IOException {
                            int n = super.read(b, off, len);
                            if (n > 0) {
                                downloadedHolder[0] += n;
                                if (total > 0 && tick != null) {
                                    int percent = (int) Math.min(99, (downloadedHolder[0] * 100) / total);
                                    if (percent != lastPercentHolder[0]) {
                                        long now = android.os.SystemClock.elapsedRealtime();
                                        // 99 is the last tick this loop ever reports (100 comes
                                        // from the caller after the stream closes) — never throttle it.
                                        boolean isFinal = percent >= 99;
                                        if (isFinal || now - lastTickAtHolder[0] >= PROGRESS_TICK_MIN_INTERVAL_MS) {
                                            lastPercentHolder[0] = percent;
                                            lastTickAtHolder[0] = now;
                                            tick.onTick(percent);
                                        }
                                    }
                                }
                            }
                            return n;
                        }
                    };
                    MediaE2ECrypto.decryptStream(counting, fos, decryptKey);
                } else {
                    long downloaded = 0;
                    int lastPercent = -1;
                    long lastTickAt = 0L;
                    // Progressive-JPEG partial-decode preview: only reachable
                    // on this plaintext (non-E2E) path — an E2E download runs
                    // through the decryptKey branch above instead, and never
                    // gets partial previews (see deriveProgressiveFullUrl's
                    // doc: partially-decrypted ciphertext can't be trusted or
                    // even correctly decoded before the GCM auth tag at the
                    // very end verifies — this is a security boundary, not
                    // just a missing feature). A handful of fixed percentage
                    // milestones is enough to feel "progressively sharpening"
                    // without spending a decode on every single progress
                    // tick; each attempt is wrapped in try/catch because a
                    // progressive JPEG cut off mid-scan is a normal, expected
                    // failure mode (not every milestone will successfully
                    // decode, especially the earliest one) — just skip that
                    // preview and let the next milestone (or the final
                    // onReady decode) take over.
                    int nextPartialIdx = 0;
                    final int[] partialMilestones = {20, 45, 70};
                    byte[] buf = new byte[65536];
                    int n;
                    while ((n = rawIn.read(buf)) != -1) {
                        fos.write(buf, 0, n);
                        downloaded += n;
                        if (total > 0 && tick != null) {
                            int percent = (int) Math.min(100, (downloaded * 100) / total);
                            if (percent != lastPercent) {
                                long now = android.os.SystemClock.elapsedRealtime();
                                boolean isFinal = percent >= 100;
                                if (isFinal || now - lastTickAt >= PROGRESS_TICK_MIN_INTERVAL_MS) {
                                    lastPercent = percent;
                                    lastTickAt = now;
                                    tick.onTick(percent);
                                }
                                if (nextPartialIdx < partialMilestones.length
                                        && percent >= partialMilestones[nextPartialIdx]
                                        && tick.wantsPartial()) {
                                    nextPartialIdx++;
                                    try {
                                        fos.flush();
                                        android.graphics.BitmapFactory.Options opts =
                                                new android.graphics.BitmapFactory.Options();
                                        opts.inSampleSize = 4; // cheap decode — transient preview, not the final render
                                        android.graphics.Bitmap partial =
                                                android.graphics.BitmapFactory.decodeFile(tmp.getAbsolutePath(), opts);
                                        if (partial != null) tick.onPartial(partial);
                                    } catch (Exception ignored) {
                                        // Truncated progressive JPEG mid-scan — expected, just skip this milestone
                                    }
                                }
                            }
                        }
                    }
                }
                fos.flush();
                /* v1255 PERF: no fsync - re-downloadable cache file, tmp+rename keeps it atomic (fsync cost 50-300 ms per song) */
            }

            if (digestIn != null) {
                byte[] actual = digestIn.getMessageDigest().digest();
                if (!MediaE2ECrypto.digestsEqual(actual, expectedDigest)) {
                    Log.w(TAG, "Digest mismatch for " + cacheKeyUrl + " — corrupted or tampered download, discarding");
                    if (tmp.exists()) tmp.delete();
                    return null;
                }
            }

            if (tmp.exists() && tmp.length() > 0) {
                if (tmp.renameTo(out)) {
                    if (tick != null) tick.onTick(100);
                    return out;
                } else {
                    if (tmp.exists()) tmp.delete();
                    return null;
                }
            }
            if (tmp.exists()) tmp.delete();
            return null;

        } catch (Exception e) {
            Log.e(TAG, "Download (progress) error: " + e.getMessage());
            return null;
        } finally {
            if (conn != null) conn.disconnect();
        }
    }

    private static File cacheFileFor(Context ctx, String url) {
        File dir = cacheDir(ctx);
        if (dir == null) return null;
        return new File(dir, nameFor(url));
    }

    // v1058: read-only lookups don't need the dir-exists/canWrite checks (a missing dir simply means "not cached");
    // writers keep using cacheFileFor()/cacheDir() which still create + verify it.
    private static volatile File sDirMemo;
    private static final android.util.LruCache<String, String> NAME_MEMO = new android.util.LruCache<>(1024);

    private static File lookupFileFor(Context ctx, String url) {
        File dir = sDirMemo;
        if (dir == null) {
            dir = cacheDir(ctx);   // also fills sDirMemo
            if (dir == null) return null;
        }
        return new File(dir, nameFor(url));
    }

    /** md5(url) + extension, memoized (URL parse + digest + hex were recomputed on every probe). */
    private static String nameFor(String url) {
        String n = NAME_MEMO.get(url);
        if (n == null) {
            n = md5(url) + extensionFor(url);
            NAME_MEMO.put(url, n);
        }
        return n;
    }

    private static final char[] HEX = "0123456789abcdef".toCharArray();

    private static File cacheDir(Context ctx) {
        try {
            // v1497: lives in filesDir (Android never wipes it under storage pressure, unlike getCacheDir()) - WhatsApp-style:
            // a downloaded song stays until the user clears it. One-time migration = rename (same filesystem, no copy).
            File dir = new File(ctx.getFilesDir(), DIR_NAME);
            if (!dir.exists()) {
                final File old = new File(ctx.getCacheDir(), DIR_NAME);
                if (old.isDirectory()) { try { old.renameTo(dir); } catch (Throwable ignored) { } }
            }
            if (!dir.exists() && !dir.mkdirs() && !dir.isDirectory()) {
                Log.e(TAG, "Failed to create cache directory!");
                return null;
            }
            if (!dir.isDirectory()) return null;
            sDirMemo = dir;
            return dir;
        } catch (Exception e) {
            Log.e(TAG, "Cache dir error: " + e.getMessage(), e);
            return null;
        }
    }

    private static String extensionFor(String url) {
        try {
            String path = new URL(url).getPath();
            int dot = path.lastIndexOf('.');
            if (dot >= 0 && dot < path.length() - 1) {
                String ext = path.substring(dot).toLowerCase();
                if (ext.length() <= 5) return ext;
            }
        } catch (Exception ignored) {}
        return ".bin";
    }

    private static String md5(String input) {
        try {
            MessageDigest md = MessageDigest.getInstance("MD5");
            byte[] bytes = md.digest(input.getBytes("UTF-8"));
            char[] out = new char[bytes.length * 2];
            for (int i = 0; i < bytes.length; i++) {
                out[i * 2] = HEX[(bytes[i] >> 4) & 0xF];
                out[i * 2 + 1] = HEX[bytes[i] & 0xF];
            }
            return new String(out);
        } catch (Exception e) {
            return String.valueOf(input.hashCode());
        }
    }

    // v1492: songs the user played are "pinned": eviction removes every unpinned file (oldest first) before it ever
    // touches a pinned one, and a play refreshes the file's timestamp (real LRU, was write-time FIFO).
    private static final java.util.Set<String> sPins = java.util.Collections.newSetFromMap(
            new java.util.concurrent.ConcurrentHashMap<String, Boolean>());   // newKeySet() needs API 24
    private static volatile boolean sPinsLoaded;
    private static final int MAX_PINS = 400;
    private static final java.util.concurrent.ConcurrentHashMap<String, Long> sPinTouchedAt =
            new java.util.concurrent.ConcurrentHashMap<>();

    private static void loadPins(Context ctx) {
        if (sPinsLoaded) return;
        synchronized (sPins) {
            if (sPinsLoaded) return;
            try {
                java.util.Set<String> s = ctx.getApplicationContext()
                        .getSharedPreferences("media_cache_pins", Context.MODE_PRIVATE).getStringSet("n", null);
                if (s != null) sPins.addAll(s);
            } catch (Throwable ignored) { }
            sPinsLoaded = true;
        }
    }

    /** Off-thread, idempotent, cheap. Call when a song is played or fully cached. */
    public static void pin(Context ctx, String url) {
        if (ctx == null || url == null || url.isEmpty()) return;
        final long now = android.os.SystemClock.elapsedRealtime();
        final Long last = sPinTouchedAt.get(url);
        if (last != null && now - last < 300_000L) return;   // touched in the last 5 min: nothing to do
        if (sPinTouchedAt.size() > 300) sPinTouchedAt.clear();
        sPinTouchedAt.put(url, now);
        final Context app = ctx.getApplicationContext();
        sLight.execute(() -> {
            try {
                File f = lookupFileFor(app, url);
                if (f == null || f.length() <= 0) return;
                f.setLastModified(System.currentTimeMillis());
                loadPins(app);
                if (sPins.size() < MAX_PINS && sPins.add(f.getName())) {
                    app.getSharedPreferences("media_cache_pins", Context.MODE_PRIVATE).edit()
                            .putStringSet("n", new java.util.HashSet<>(sPins)).apply();
                }
            } catch (Throwable ignored) { }
        });
    }

    // v1255 PERF: evictIfNeeded() used to list + stat the whole cache dir before EVERY download (voice note, song,
    // image...). Now at most once per 20 s; the 200 MB cap is soft anyway.
    private static volatile long sLastEvictCheckAt = 0L;

    /** v1496: one stat per file, taken before the sort (the comparator never touches the disk). */
    private static final class EvictEntry {
        final File file; final long len; final long mtime; final boolean pinned;
        EvictEntry(File file, long len, long mtime, boolean pinned) { this.file = file; this.len = len; this.mtime = mtime; this.pinned = pinned; }
    }

    private static void evictIfNeeded(Context ctx) {
        sweepSongTmp(ctx);   // v1494: own 6 h throttle
        final long nowMs = android.os.SystemClock.elapsedRealtime();
        if (nowMs - sLastEvictCheckAt < 20_000L) return;
        sLastEvictCheckAt = nowMs;
        File dir = cacheDir(ctx);
        if (dir == null) return;
        File[] files = dir.listFiles();   // v1493: ONE listing for the size check and the eviction (was two)
        if (files == null) return;
        // v1496: every file is stat'ed ONCE (was: length() in the size loop, then lastModified() twice per COMPARISON in the sort)
        final long[] lens = new long[files.length];
        long total = 0;
        for (int i = 0; i < files.length; i++) { lens[i] = files[i].length(); total += lens[i]; }
        if (total < MAX_CACHE) return;
        loadPins(ctx);
        final EvictEntry[] es = new EvictEntry[files.length];
        for (int i = 0; i < files.length; i++) {
            es[i] = new EvictEntry(files[i], lens[i], files[i].lastModified(), sPins.contains(files[i].getName()));
        }
        java.util.Arrays.sort(es, (x, y) -> {
            if (x.pinned != y.pinned) return x.pinned ? 1 : -1;   // v1492: pinned songs go last
            return Long.compare(x.mtime, y.mtime);
        });
        long freed = 0;
        long target = MAX_CACHE / 4;
        for (EvictEntry e : es) {   // v1497: unpinned first (oldest first); a pinned song is never dropped by the soft limit
            if (e.pinned) break;
            freed += e.len;
            e.file.delete();
            if (freed >= target) break;
        }
        long remaining = total - freed;
        if (remaining > HARD_CAP) {   // only a really huge library loses played songs, oldest first
            for (EvictEntry e : es) {
                if (!e.pinned) continue;
                remaining -= e.len; freed += e.len;
                e.file.delete();
                if (remaining <= HARD_CAP / 10 * 8) break;
            }
        }
        if (freed <= 0) return;   // nothing removable (all pinned): keep memos valid
        sGeneration.incrementAndGet(); // v426: see generation()
        Log.d(TAG, "Evicted " + freed / 1024 + " KB from media cache");
    }
}
