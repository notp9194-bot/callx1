package com.callx.app.utils;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Matrix;
import android.net.Uri;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;

import androidx.exifinterface.media.ExifInterface;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * ImageCompressor — WhatsApp-level image compression
 *
 * FLOW: Original → EXIF fix → Resize → WebP compress
 *   ├── Thumbnail  (~80-180B, 8×8px)   ← chat bubble pre-download preview
 *   │                                     (rendered blurred — see
 *   │                                     TinyThumbBlurTransformation)
 *   └── Full image (~400KB, max 1280px)   ← full view (default/"Standard")
 *
 * Two quality tiers, same as WhatsApp's attach-sheet HD toggle — neither
 * one ever uploads the untouched original:
 *   STANDARD (HD off, default) — current 1280×1920 @ q80, ~800KB cap.
 *   HD       (HD toggle ON)    — still resized/compressed, just capped at
 *                                "HD" (1920×2560 @ q92, ~3MB) instead of the
 *                                small default, for sharper photos/screenshots.
 *
 * Usage:
 *   ImageCompressor.compress(ctx, uri, hdEnabled, new Callback() {
 *       public void onSuccess(Result r) { upload(r); }
 *       public void onError(Exception e) { showError(); }
 *   });
 */
public class ImageCompressor {

    private static final String TAG = "ImageCompressor";

    // ── Config: Standard tier (HD off — default) ─────────────────────────────
    private static final int  FULL_MAX_WIDTH   = 1280;
    private static final int  FULL_MAX_HEIGHT  = 1920;
    // 24-Sep-2026: was 200px/q65/50KB cap. Bubble only ever needs a blurred
    // color/mood preview before download (see TinyThumbBlurTransformation),
    // so shrunk further to cut thumbUrl size ~99% — 200px producing ~30-50KB
    // was already the mobile-data cost of a whole small image just for the
    // pre-download placeholder.
    // 16-Sep-2026: was 24px/q25/500B. TinyThumbBlurTransformation always
    // downscales its input to a 32px working size before blurring (see that
    // class's DOWNSCALE_PX) and upscales again with a filtered draw — so a
    // sharper-than-32px source buys zero extra fidelity in the rendered
    // result, only extra bytes on the wire. Shrunk once more (~99.99% below
    // the original 200px baseline, ~65% below the 24px/500B step) to the
    // smallest size that still gives the box-blur a real pixel neighborhood
    // to average (8px ≈ same color/mood signal a BlurHash 4x3 encode keeps
    // anyway — see BlurHash.encode). Quality/target dropped to match since
    // an 8px WebP has near-zero payload left to compress.
    private static final int  THUMB_SIZE       = 8;       // longest-side thumbnail px (aspect preserved, not square)
    private static final int  FULL_QUALITY     = 80;      // WebP quality
    private static final int  THUMB_QUALITY    = 20;
    private static final long FULL_TARGET_BYTES  = 800_000L; // 800 KB max
    private static final long THUMB_TARGET_BYTES =     180L; // 180 bytes max

    // ── Config: HD tier (HD toggle ON) ───────────────────────────────────────
    // Still resized + re-encoded (never the raw original) — just capped much
    // higher, matching WhatsApp's "HD" send: noticeably sharper text/detail
    // for screenshots and photos, at a bigger-but-still-bounded file size.
    private static final int  HD_MAX_WIDTH      = 1920;
    private static final int  HD_MAX_HEIGHT     = 2560;
    private static final int  HD_QUALITY        = 92;
    private static final long HD_TARGET_BYTES   = 3_000_000L; // 3 MB max

    // PERF: was Executors.newSingleThreadExecutor() — every photo in a
    // multi-image send (album/multi-media picker) queued up and compressed
    // one at a time, even on an 8-core phone. WhatsApp compresses several
    // images in parallel; this pool does the same, capped (not unbounded)
    // because each concurrent job holds a full ARGB_8888 decode + resized
    // bitmap in memory at once — uncapped parallelism on an 8-core device
    // sending a 10-photo album could spike memory hard on lower-RAM phones.
    // 2–4 threads matches WhatsApp's own observed concurrency for this and
    // keeps peak memory bounded regardless of core count.
    private static final int COMPRESS_THREADS =
            Math.max(2, Math.min(4, Runtime.getRuntime().availableProcessors() - 1));
    private static final ExecutorService BG = Executors.newFixedThreadPool(COMPRESS_THREADS, r -> {
        Thread t = new Thread(r, "ImageCompressor");
        // Background priority — several of these can run alongside UI work
        // (scrolling the chat, other sends) and shouldn't compete with it.
        t.setPriority(Thread.NORM_PRIORITY - 1);
        return t;
    });
    private static final Handler MAIN = new Handler(Looper.getMainLooper());

    // ── Public types ───────────────────────────────────────────────────────

    public interface Callback {
        void onSuccess(Result result);
        void onError(Exception e);
    }

    public static class Result {
        /** ~80-180B thumbnail — used in chat list and as placeholder */
        public final File thumbFile;
        /** ~400KB full image — uploaded to Cloudinary */
        public final File fullFile;
        public final long originalBytes;
        public final long thumbBytes;
        public final long fullBytes;
        // Pixel dimensions of fullFile (post EXIF-rotation-fix, post-resize —
        // i.e. exactly what the receiver will eventually decode) so the
        // caller can stamp Message.mediaWidth/mediaHeight before upload and
        // every chat bubble knows the real aspect ratio up front instead of
        // waiting for Glide to decode the image at display time.
        public final int fullWidth;
        public final int fullHeight;

        public Result(File thumb, File full, long orig, long thumbB, long fullB,
                      int fullW, int fullH) {
            this.thumbFile     = thumb;
            this.fullFile      = full;
            this.originalBytes = orig;
            this.thumbBytes    = thumbB;
            this.fullBytes     = fullB;
            this.fullWidth     = fullW;
            this.fullHeight    = fullH;
        }

        public String summary() {
            return String.format("%.1fMB → thumb %.0fKB + full %.0fKB",
                originalBytes / 1_000_000f, thumbBytes / 1000f, fullBytes / 1000f);
        }
    }

    // ── Public API ─────────────────────────────────────────────────────────

    /** Compress on background thread (Standard tier — HD off), callback on main thread */
    public static void compress(Context ctx, Uri imageUri, Callback callback) {
        compress(ctx, imageUri, false, callback);
    }

    /** Compress on background thread, callback on main thread.
     *  @param hd false = Standard tier (default, small/fast); true = HD tier
     *            (WhatsApp-style "HD" toggle — bigger cap, still compressed). */
    public static void compress(Context ctx, Uri imageUri, boolean hd, Callback callback) {
        BG.execute(() -> {
            try {
                Result r = compressSync(ctx, imageUri, hd);
                MAIN.post(() -> callback.onSuccess(r));
            } catch (Exception e) {
                Log.e(TAG, "Compression failed", e);
                MAIN.post(() -> callback.onError(e));
            }
        });
    }

    // ── Core (background thread) ───────────────────────────────────────────

    /** Standard tier (HD off). */
    public static Result compressSync(Context ctx, Uri uri) throws IOException {
        return compressSync(ctx, uri, false);
    }

    /** See ShareCompressCache#release. */
    public static void releaseShared(Uri uri, boolean hd) {
        ShareCompressCache.release(uri, "i" + hd);
    }

    public static Result compressSync(Context ctx, Uri uri, boolean hd) throws IOException {
        // Attach sheet may already have compressed this exact (uri, tier) while the user was
        // still picking: hand that result out (exclusive ownership) instead of re-decoding.
        Result pre = takePrecompressed(uri, hd);
        if (pre != null) return pre;
        try {
            return ShareCompressCache.get(uri, "i" + hd, () -> {
                        // multi-chat URIs are tagged; the picker pre-compressed the untagged one
                        Result early = uri.getQuery() == null ? null
                                : takePrecompressed(uri.buildUpon().clearQuery().build(), hd);
                        if (early != null) return early;
                        long t0 = android.os.SystemClock.elapsedRealtime();
                        Result r = compressSyncImpl(ctx, uri, hd);
                        Log.i("ShareTiming", "image compress="
                                + (android.os.SystemClock.elapsedRealtime() - t0) + "ms");
                        return r;
                    },
                    new ShareCompressCache.Copier<Result>() {
                        @Override public Result copy(Result m) throws IOException {
                            return new Result(ShareCompressCache.copyFile(m.thumbFile),
                                    ShareCompressCache.copyFile(m.fullFile), m.originalBytes,
                                    m.thumbBytes, m.fullBytes, m.fullWidth, m.fullHeight);
                        }
                        @Override public void discard(Result m) {
                            ShareCompressCache.deleteFile(m.thumbFile);
                            ShareCompressCache.deleteFile(m.fullFile);
                        }
                    });
        } catch (IOException e) {
            throw e;
        } catch (Exception e) {
            throw new IOException(e);
        }
    }

    // ── Pre-compress (attach sheet selection) ──────────────────────────────
    // precompress() starts compressSyncImpl() on a low-priority thread the moment an image is
    // selected; compressSync() later takes the finished (or in-flight) result for the same
    // (uri, tier). A miss (HD flipped, deselected, expired, failed) just compresses as before.

    private static final class Pre {
        final java.util.concurrent.FutureTask<Result> task;
        final java.util.concurrent.atomic.AtomicBoolean started = new java.util.concurrent.atomic.AtomicBoolean(false);
        final long at = android.os.SystemClock.elapsedRealtime();
        volatile boolean discarded;
        /** Already-finished result (see {@link #offerPrecompressed}). */
        Pre(final Result ready) {
            task = new java.util.concurrent.FutureTask<>(() -> ready);
            started.set(true);
            task.run();
        }
        Pre(final Context app, final Uri uri, final boolean hd) {
            task = new java.util.concurrent.FutureTask<>(() -> {
                started.set(true);
                Result r = compressSyncImpl(app, uri, hd);
                if (discarded) { deleteResultFiles(r); return null; }
                return r;
            });
        }
    }

    private static final java.util.concurrent.ConcurrentHashMap<String, Pre> PRE =
            new java.util.concurrent.ConcurrentHashMap<>();
    private static final int  PRE_MAX    = 30;   // v1696: = max items of one share
    private static final long PRE_TTL_MS = 5 * 60_000L;
    private static final ExecutorService PRE_EXEC = Executors.newFixedThreadPool(
            Runtime.getRuntime().availableProcessors() >= 6 ? 2 : 1, r -> {
        Thread t = new Thread(r, "ImagePrecompress");
        t.setDaemon(true);
        t.setPriority(Thread.MIN_PRIORITY + 1);
        return t;
    });

    private static String preKey(Uri uri, boolean hd) { return (hd ? "H|" : "S|") + uri; }

    private static void deleteResultFiles(Result r) {
        if (r == null) return;
        try { if (r.fullFile != null) r.fullFile.delete(); } catch (Throwable ignored) { }
        try { if (r.thumbFile != null) r.thumbFile.delete(); } catch (Throwable ignored) { }
    }

    /** Starts compressing in the background (no-op if already queued/done, or the cache is full). */
    public static void precompress(Context ctx, Uri uri, boolean hd) {
        if (ctx == null || uri == null) return;
        prunePre();
        final String key = preKey(uri, hd);
        if (PRE.containsKey(key) || PRE.size() >= PRE_MAX) return;
        Pre p = new Pre(ctx.getApplicationContext(), uri, hd);
        if (PRE.putIfAbsent(key, p) != null) return;
        try { PRE_EXEC.execute(p.task); } catch (Throwable t) { PRE.remove(key, p); }
    }

    /**
     * Registers an already-compressed result for {@code uri}, so the next compressSync() for the same
     * (uri, tier) uses it without decoding or re-encoding. Ownership of the files moves to this cache.
     */
    public static void offerPrecompressed(Uri uri, boolean hd, Result result) {
        if (uri == null || result == null) return;
        prunePre();
        if (PRE.size() >= PRE_MAX || PRE.putIfAbsent(preKey(uri, hd), new Pre(result)) != null) {
            deleteResultFiles(result);
        }
    }

    /** {width, height} of a FINISHED pre-compress for this uri (either tier), else null. Never blocks. */
    public static int[] peekPrecompressedSize(Uri uri) {
        if (uri == null) return null;
        for (boolean hd : new boolean[]{false, true}) {
            Pre p = PRE.get(preKey(uri, hd));
            if (p == null || !p.task.isDone() || p.task.isCancelled()) continue;
            try {
                Result r = p.task.get();
                if (r != null) return new int[]{r.fullWidth, r.fullHeight};
            } catch (Exception ignored) { }
        }
        return null;
    }

    /** Drops the pre-compressed result for this uri at the given tier (deselected / tier flipped). */
    public static void discardPrecompressed(Uri uri, boolean hd) {
        if (uri == null) return;
        discardPre(PRE.remove(preKey(uri, hd)));
    }

    private static void discardPre(final Pre p) {
        if (p == null) return;
        p.discarded = true;
        if (!p.started.get()) { p.task.cancel(false); return; }
        // Running or finished: its files must be deleted once it completes.
        try {
            PRE_EXEC.execute(() -> {
                try { deleteResultFiles(p.task.get()); } catch (Throwable ignored) { }
            });
        } catch (Throwable ignored) { }
    }

    private static void prunePre() {
        final long now = android.os.SystemClock.elapsedRealtime();
        for (java.util.Map.Entry<String, Pre> e : PRE.entrySet()) {
            if (now - e.getValue().at > PRE_TTL_MS && PRE.remove(e.getKey(), e.getValue())) {
                discardPre(e.getValue());
            }
        }
    }

    private static Result takePrecompressed(Uri uri, boolean hd) {
        if (uri == null) return null;
        Pre p = PRE.remove(preKey(uri, hd));
        if (p == null) return null;
        // Still waiting in the queue: compressing right here is faster than waiting our turn.
        if (!p.started.get()) { p.discarded = true; p.task.cancel(false); return null; }
        try {
            Result r = p.task.get(20, java.util.concurrent.TimeUnit.SECONDS);
            if (r != null && r.fullFile != null && r.fullFile.exists()
                    && r.thumbFile != null && r.thumbFile.exists()) return r;
        } catch (Throwable t) {
            p.discarded = true;
        }
        return null;
    }

    private static Result compressSyncImpl(Context ctx, Uri uri, boolean hd) throws IOException {
        long originalBytes = getUriSize(ctx, uri);

        int maxW     = hd ? HD_MAX_WIDTH  : FULL_MAX_WIDTH;
        int maxH     = hd ? HD_MAX_HEIGHT : FULL_MAX_HEIGHT;
        int quality  = hd ? HD_QUALITY    : FULL_QUALITY;
        long target  = hd ? HD_TARGET_BYTES : FULL_TARGET_BYTES;

        // 1. Memory-safe decode (avoid OOM on huge images)
        float degrees = readRotationDegrees(ctx, uri);
        boolean sideways = degrees == 90f || degrees == 270f;
        // The box applies to the UPRIGHT image, so swap it for sideways sources before sampling.
        Bitmap bmp = decodeSampled(ctx, uri, sideways ? maxH : maxW, sideways ? maxW : maxH);

        // 2. Fix EXIF rotation (selfies often come sideways)
        bmp = rotate(bmp, degrees);

        // 3. Full image: resize + compress
        Bitmap fullBmp  = resize(bmp, maxW, maxH);
        int    fullW    = fullBmp.getWidth();
        int    fullH    = fullBmp.getHeight();
        File   fullFile = writeWebP(ctx, fullBmp, "full_", quality, target);

        // 4. Thumbnail: aspect-preserving downscale (no crop) + compress.
        // From fullBmp: resize() has already recycled bmp whenever it had to scale.
        Bitmap thumbBmp  = resizeKeepAspect(fullBmp, THUMB_SIZE);
        File   thumbFile = writeWebP(ctx, thumbBmp, "thumb_", THUMB_QUALITY, THUMB_TARGET_BYTES);

        // 5. Cleanup
        if (fullBmp != thumbBmp) fullBmp.recycle();
        thumbBmp.recycle();

        Result r = new Result(thumbFile, fullFile, originalBytes,
            thumbFile.length(), fullFile.length(), fullW, fullH);
        Log.i(TAG, r.summary());
        return r;
    }

    /**
     * FAST PATH for callers that already hold the final pixels in memory (e.g. the status composer's
     * baked story canvas): skips the JPEG-encode -> file -> decode -> EXIF round trip that
     * {@link #compressSync(Context, Uri, boolean)} needs, and avoids one extra lossy generation.
     * Same tiers, same WebP writer and same Result shape as the Uri path.
     *
     * Never recycles {@code src} (the caller owns it); only bitmaps it creates itself are recycled.
     */
    public static Result compressBitmapSync(Context ctx, Bitmap src, boolean hd) throws IOException {
        return compressBitmapSync(ctx, src, hd, 0, 0L);
    }

    /**
     * Same as above with an optional quality / size-cap override (0 = tier default). Used by Status so a
     * photo-on-blur canvas keeps its crisp photo edge (lossy WebP smears the sharp/blur boundary at q92).
     */
    public static Result compressBitmapSync(Context ctx, Bitmap src, boolean hd,
                                            int qualityOverride, long targetBytesOverride) throws IOException {
        int maxW     = hd ? HD_MAX_WIDTH  : FULL_MAX_WIDTH;
        int maxH     = hd ? HD_MAX_HEIGHT : FULL_MAX_HEIGHT;
        int quality  = qualityOverride > 0 ? qualityOverride : (hd ? HD_QUALITY : FULL_QUALITY);
        long target  = targetBytesOverride > 0 ? targetBytesOverride : (hd ? HD_TARGET_BYTES : FULL_TARGET_BYTES);

        Bitmap fullBmp = src;
        int w = src.getWidth(), h = src.getHeight();
        if (w > maxW || h > maxH) {
            float scale = Math.min((float) maxW / w, (float) maxH / h);
            fullBmp = Bitmap.createScaledBitmap(src, Math.round(w * scale), Math.round(h * scale), true);
        }
        int fullW = fullBmp.getWidth(), fullH = fullBmp.getHeight();
        File fullFile = writeWebP(ctx, fullBmp, "full_", quality, target);

        // Thumbnail from the (already small) full bitmap — cheaper than scaling from the original.
        Bitmap thumbBmp = resizeKeepAspect(fullBmp, THUMB_SIZE);
        File thumbFile = writeWebP(ctx, thumbBmp, "thumb_", THUMB_QUALITY, THUMB_TARGET_BYTES);
        if (thumbBmp != fullBmp) thumbBmp.recycle();
        if (fullBmp != src) fullBmp.recycle();

        Result r = new Result(thumbFile, fullFile, 0L, thumbFile.length(), fullFile.length(), fullW, fullH);
        Log.i(TAG, r.summary());
        return r;
    }

    // ── Step 1: Memory-safe decode ─────────────────────────────────────────

    private static Bitmap decodeSampled(Context ctx, Uri uri, int reqW, int reqH)
        throws IOException {
        BitmapFactory.Options opts = new BitmapFactory.Options();
        opts.inJustDecodeBounds = true;
        try (InputStream in = ctx.getContentResolver().openInputStream(uri)) {
            BitmapFactory.decodeStream(in, null, opts);
        }
        opts.inSampleSize    = calcSampleSize(opts.outWidth, opts.outHeight, reqW, reqH);
        opts.inJustDecodeBounds = false;
        opts.inPreferredConfig  = Bitmap.Config.ARGB_8888;
        try (InputStream in = ctx.getContentResolver().openInputStream(uri)) {
            Bitmap bmp = BitmapFactory.decodeStream(in, null, opts);
            if (bmp == null) throw new IOException("Failed to decode bitmap");
            return bmp;
        }
    }

    private static int calcSampleSize(int w, int h, int reqW, int reqH) {
        // Largest power of two that still decodes at or above the final aspect-fit size.
        float shrink = Math.max((float) w / reqW, (float) h / reqH);
        int sample = 1;
        while (sample * 2 <= shrink) sample *= 2;
        return sample;
    }

    // ── Step 2: EXIF rotation fix ──────────────────────────────────────────

    /**
     * ExifInterface alone can read differently depending on the URI's
     * authority — a raw MediaStore content:// uri (attach sheet's
     * RecentMediaLoader) vs a system Photo Picker content:// uri (old
     * Gallery-button PickMultipleVisualMedia flow) don't always expose the
     * same EXIF stream reliably, which showed up as the two entry points
     * producing differently-cropped grouped-media bubbles for the exact
     * same photo. MediaStore's own ORIENTATION column is queried as a
     * cross-check/fallback so both URI sources normalize to the same
     * rotation regardless of which flow supplied the uri.
     */
    private static float readRotationDegrees(Context ctx, Uri uri) {
        float degrees = readExifDegrees(ctx, uri);
        return degrees != 0f ? degrees : readMediaStoreOrientation(ctx, uri);
    }

    private static Bitmap rotate(Bitmap src, float degrees) {
        if (degrees == 0f) return src;
        Matrix m = new Matrix();
        m.postRotate(degrees);
        Bitmap rotated = Bitmap.createBitmap(src, 0, 0,
            src.getWidth(), src.getHeight(), m, true);
        src.recycle();
        return rotated;
    }

    private static float readExifDegrees(Context ctx, Uri uri) {
        try (InputStream in = ctx.getContentResolver().openInputStream(uri)) {
            if (in == null) return 0f;
            ExifInterface exif = new ExifInterface(in);
            int orientation = exif.getAttributeInt(
                ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL);
            switch (orientation) {
                case ExifInterface.ORIENTATION_ROTATE_90:  return  90f;
                case ExifInterface.ORIENTATION_ROTATE_180: return 180f;
                case ExifInterface.ORIENTATION_ROTATE_270: return 270f;
                default: return 0f;
            }
        } catch (Exception e) {
            Log.w(TAG, "EXIF fix skipped: " + e.getMessage());
            return 0f;
        }
    }

    /** Fallback for URI authorities where ExifInterface can't read rotation
     *  reliably (e.g. picker vs raw MediaStore) — MediaStore.Images.Media
     *  .ORIENTATION is only present for its own "external/images/media"
     *  authority, so this silently no-ops (returns 0) for anything else,
     *  same as ExifInterface's own graceful fallback above. */
    private static float readMediaStoreOrientation(Context ctx, Uri uri) {
        String[] projection = {android.provider.MediaStore.Images.Media.ORIENTATION};
        try (android.database.Cursor c = ctx.getContentResolver()
                .query(uri, projection, null, null, null)) {
            if (c != null && c.moveToFirst()) {
                int idx = c.getColumnIndex(android.provider.MediaStore.Images.Media.ORIENTATION);
                if (idx >= 0) return c.getInt(idx);
            }
        } catch (Exception e) {
            // Column not present for this uri's authority (e.g. Photo Picker) — fine, no-op.
        }
        return 0f;
    }

    // ── Step 3: Resize keeping aspect ratio ───────────────────────────────

    private static Bitmap resize(Bitmap src, int maxW, int maxH) {
        int w = src.getWidth(), h = src.getHeight();
        if (w <= maxW && h <= maxH) return src;
        float scale = Math.min((float) maxW / w, (float) maxH / h);
        int nw = Math.round(w * scale), nh = Math.round(h * scale);
        Bitmap out = Bitmap.createScaledBitmap(src, nw, nh, true);
        if (out != src) src.recycle();
        return out;
    }

    // ── Step 4: Aspect-preserving thumbnail resize ────────────────────────
    // FIX: was centerCropSquare() — forced a square thumb regardless of the
    // media's real aspect ratio, but the bubble (MessageBubbleCanvasView)
    // renders in the ORIGINAL aspect ratio. A square source stretched/cropped
    // into a non-square bubble by Glide's centerCrop() distorted or
    // wrong-cropped the preview. Now: scale the longest side down to `size`,
    // keep both dimensions proportional (no crop) — matches WhatsApp, whose
    // pre-download preview is also ratio-preserved, not square.
    //
    // BUG FIX (extreme aspect ratio / screenshot images): scaling purely by
    // the LONGEST side means an extreme-ratio source (a phone screenshot,
    // ~0.46 ratio, or a long scroll-capture, ~0.15-0.2) collapses its SHORT
    // side down to just 1-4px at longSide=8. ThumbHash.encode()'s DCT needs
    // multiple samples across both axes to produce meaningful AC
    // coefficients — at 1-4px there's essentially no real spatial data left,
    // so the resulting hash comes out blank/degenerate (sometimes the WebP
    // encode/decode round-trip on that few-px bitmap fails outright,
    // returning null). Net effect: blurHash ends up null/malformed for
    // exactly these extreme-ratio images, so the receiver has nothing to
    // decode and the ThumbHash placeholder never shows — normal ~4:3/16:9
    // photos never hit this because their short side still keeps 6-8px.
    //
    // Fix: enforce a floor on the SHORT side too. If scaling to longSide
    // would push the short side below MIN_SHORT_SIDE, re-scale so the short
    // side hits the floor instead (long side grows past `longSide` in that
    // case — still a handful of KB at most, one-time cost at send). This is
    // ratio-agnostic: it guarantees ThumbHash always gets a real pixel
    // neighborhood to encode, whatever the source's width/height shape.
    private static final int MIN_THUMB_SHORT_SIDE = 8;

    private static Bitmap resizeKeepAspect(Bitmap src, int longSide) {
        int w = src.getWidth(), h = src.getHeight();
        float scale = longSide / (float) Math.max(w, h);
        int nw = Math.max(1, Math.round(w * scale));
        int nh = Math.max(1, Math.round(h * scale));

        int shortSide = Math.min(nw, nh);
        if (shortSide < MIN_THUMB_SHORT_SIDE) {
            float boost = MIN_THUMB_SHORT_SIDE / (float) Math.max(1, shortSide);
            nw = Math.max(1, Math.round(nw * boost));
            nh = Math.max(1, Math.round(nh * boost));
        }
        return Bitmap.createScaledBitmap(src, nw, nh, true);
    }

    // ── Step 5: WebP write with adaptive quality ──────────────────────────

    private static File writeWebP(Context ctx, Bitmap bmp, String prefix,
                                  int quality, long targetBytes) throws IOException {
        File dir = new File(ctx.getCacheDir(), "img_compress");
        //noinspection ResultOfMethodCallIgnored
        dir.mkdirs();
        File out = new File(dir, prefix + UUID.randomUUID() + ".webp");

        int q = quality;
        for (int tries = 0; tries < 5; tries++) {
            try (FileOutputStream fos = new FileOutputStream(out)) {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                    bmp.compress(Bitmap.CompressFormat.WEBP_LOSSY, q, fos);
                } else {
                    //noinspection deprecation
                    bmp.compress(Bitmap.CompressFormat.WEBP, q, fos);
                }
            }
            if (out.length() <= targetBytes || q <= 30) break;
            q -= 10;
        }
        Log.d(TAG, prefix + out.length() / 1000 + "KB (q=" + q + ")");
        return out;
    }

    // ── Util ──────────────────────────────────────────────────────────────

    private static long getUriSize(Context ctx, Uri uri) {
        try (InputStream in = ctx.getContentResolver().openInputStream(uri)) {
            return in != null ? in.available() : 0;
        } catch (Exception e) {
            return 0;
        }
    }
}
