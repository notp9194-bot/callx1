package com.callx.app.utils;

import android.content.Context;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;

import okhttp3.*;
import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.util.Arrays;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

/**
 * VideoUploader v24 — Chunked Cloudinary upload with pause/resume/cancel + internal stats.
 *
 * BACKWARD COMPATIBLE: UploadCallback.onSuccess() keeps original 5-param signature.
 * Stats (compressionSummary, savingsPercent) are recorded internally via
 * VideoQualityPreferences.recordCompression() — callers don't need to change.
 *
 * NEW:
 *  ✅ Chunked upload (5 MB chunks) — resumable on slow networks
 *  ✅ pause() / resume() / cancel() support
 *  ✅ Internal compression stats tracking (no API change for callers)
 *  ✅ Exponential backoff retry (3x)
 *  ✅ Sequential thumb → video (no race conditions)
 *  ✅ Automatic temp file cleanup after success
 */
public class VideoUploader {

    private static final String TAG        = "VideoUploader";
    private static final int    MAX_RETRY  = 3;
    private static final long   CHUNK_SIZE = 5L * 1024 * 1024; // 5 MB per chunk
    private static final Handler MAIN      = new Handler(Looper.getMainLooper());

    private static final OkHttpClient HTTP = new OkHttpClient.Builder()
        .connectTimeout(30,  TimeUnit.SECONDS)
        .readTimeout(240,    TimeUnit.SECONDS) // bumped 120→240: HLS eager transform
        .writeTimeout(300,   TimeUnit.SECONDS) // (adaptive streaming) runs synchronously
        .build();                              // before Cloudinary responds to the last chunk

    /**
     * Cloudinary eager transformation string requesting an HLS adaptive
     * streaming manifest using the predefined "full_hd" profile — bundles
     * 240p/360p/480p/720p/1080p renditions as segments under ONE .m3u8, so
     * ExoPlayer can switch quality mid-playback without re-downloading and
     * CacheDataSource caches under one manifest regardless of resolution
     * watched. Requires Cloudinary's Adaptive Streaming add-on to be enabled
     * on the account — if it isn't, Cloudinary simply omits `eager` from the
     * response and upload still succeeds; see parseEagerHlsUrl().
     */
    private static final String EAGER_HLS = "sp_full_hd/m3u8";

    /**
     * BACKWARD-COMPATIBLE callback — same 5-param onSuccess as v23.
     * compressionSummary and savingsPercent are stored internally.
     */
    public interface UploadCallback {
        void onProgress(int percent);
        void onSuccess(String thumbUrl, String videoUrl,
                       int durationMs, int width, int height);
        /** Called with adaptive quality URLs — override to use them */
        default void onSuccessWithQualities(String thumbUrl, String videoUrl,
                       String video480, String video720, String video1080,
                       int durationMs, int width, int height) {
            onSuccess(thumbUrl, videoUrl, durationMs, width, height);
        }
        /**
         * Called with the HLS master playlist URL alongside everything
         * onSuccessWithQualities() gives — override this for the new
         * single-manifest ABR flow. hlsManifestUrl is "" (not null) when
         * Cloudinary didn't return an eager HLS variant (add-on not enabled
         * on the account, or eager transform failed) — callers should treat
         * empty as "fall back to video480/720/1080 like before".
         * Default just forwards to onSuccessWithQualities so existing
         * overrides that don't know about HLS keep working unchanged.
         */
        default void onSuccessWithHls(String thumbUrl, String videoUrl, String hlsManifestUrl,
                       String video480, String video720, String video1080,
                       int durationMs, int width, int height) {
            onSuccessWithQualities(thumbUrl, videoUrl, video480, video720, video1080,
                durationMs, width, height);
        }
        void onError(Exception e);
    }

    // ── Generate Cloudinary transformation URLs ────────────────────────────
    public static String cloudinaryQualityUrl(String originalUrl, int widthPx, int heightPx) {
        if (originalUrl == null || originalUrl.isEmpty()) return originalUrl;
        // Insert transformation after /upload/
        // e.g. https://res.cloudinary.com/dvqqgqdls/video/upload/callx/videos/file/abc.mp4
        // → https://res.cloudinary.com/dvqqgqdls/video/upload/q_auto,w_854,h_480,c_limit/callx/videos/file/abc.mp4
        String marker = "/upload/";
        int idx = originalUrl.indexOf(marker);
        if (idx < 0) return originalUrl;
        String transform = "q_auto,w_" + widthPx + ",h_" + heightPx + ",c_limit/";
        return originalUrl.substring(0, idx + marker.length())
             + transform
             + originalUrl.substring(idx + marker.length());
    }

    // pause / cancel flags
    private volatile boolean paused    = false;
    private volatile boolean cancelled = false;
    /** v873: true => no separate thumbnail upload (inline JPEG poster is used instead). */
    private volatile boolean skipThumb = false;
    /** v1137: chat/group send — no HLS eager transform (nothing in chat reads the manifest, and Cloudinary runs it
     *  synchronously before answering the last chunk) and the thumbnail uploads IN PARALLEL with the video. */
    private volatile boolean chatFast = false;

    private static VideoUploader activeUploader;

    /** Progress and stop signal for {@link #uploadBlocking}. */
    public interface Monitor {
        void onProgress(int percent);
        boolean stopped();
    }

    /**
     * Chunked upload on the calling thread (background send and share). A failed chunk is re-sent on its own;
     * {@code stopped()} is honoured between chunks. Plain video only, no thumbnail, no HLS.
     */
    public static String uploadBlocking(File file, Monitor monitor) throws Exception {
        return uploadBlocking(file, monitor, null);
    }

    /** @param resume if not null, progress is kept there and a later call continues from the last chunk. */
    public static String uploadBlocking(File file, Monitor monitor, File resume) throws Exception {
        final VideoUploader u = new VideoUploader();
        u.resumeState = resume;
        if (monitor.stopped()) throw new IOException("Upload cancelled");
        return u.uploadVideoChunked(file, "callx/videos/file", null, percent -> {
            monitor.onProgress(percent);
            if (monitor.stopped()) u.cancelled = true;
        }, null);
    }

    /** Start upload. Returns the uploader instance for pause/cancel control. */
    public static VideoUploader upload(Context ctx, VideoCompressor.Result compressed,
                                       UploadCallback callback) {
        return upload(ctx, compressed, null, "image", callback);
    }

    /**
     * Media E2E (video, thumbnail-only): same as {@link #upload(Context, VideoCompressor.Result, UploadCallback)}
     * but lets the caller substitute an already-encrypted thumbnail file
     * (and override the Cloudinary resource_type used to upload it — pass
     * "raw" alongside an encrypted file). The video file itself is always
     * uploaded as-is (plaintext) — HLS transcoding / adaptive quality
     * variants require Cloudinary to be able to decode the actual video,
     * so full video E2E is out of scope; only the thumbnail (which is what
     * would otherwise leak a content preview) can be end-to-end encrypted.
     * See ChatMediaController#doStartVideoUploadWork.
     *
     * @param thumbFileOverride if non-null, uploaded INSTEAD of
     *        {@code compressed.thumbFile} — the caller owns cleaning this
     *        file up (in onSuccess/onError), same as the encrypted temp
     *        files in the image E2E path. {@code compressed.thumbFile}
     *        itself (the plaintext original) is still deleted as normal
     *        once the upload completes either way.
     */
    public static VideoUploader upload(Context ctx, VideoCompressor.Result compressed,
                                       File thumbFileOverride, String thumbResourceType,
                                       UploadCallback callback) {
        VideoUploader uploader = new VideoUploader();
        activeUploader = uploader;
        new Thread(() -> uploader.doUpload(ctx, compressed, thumbFileOverride, thumbResourceType, callback, 1)).start();
        return uploader;
    }

    /**
     * v1137: fast path for chat / group video sends. Same result as {@link #upload(Context, VideoCompressor.Result,
     * UploadCallback)} for callers that only use onSuccess(): no eager HLS transform (saves the synchronous
     * transcode wait on the last chunk) and the small thumbnail uploads concurrently instead of before the video.
     * A thumbnail failure is non-fatal here (thumbUrl == null; chat bubbles already fall back to the video frame).
     */
    public static VideoUploader uploadForChat(Context ctx, VideoCompressor.Result compressed,
                                              UploadCallback callback) {
        VideoUploader uploader = new VideoUploader();
        uploader.chatFast = true;
        activeUploader = uploader;
        new Thread(() -> uploader.doUpload(ctx, compressed, null, "image", callback, 1)).start();
        return uploader;
    }

    /**
     * v873: upload ONLY the video — the thumbnail travels inline inside the
     * message (see Message#inlineThumbB64), so there is no thumb upload round
     * trip. onSuccess receives thumbUrl == null.
     */
    public static VideoUploader uploadWithoutThumb(Context ctx, VideoCompressor.Result compressed,
                                                   UploadCallback callback) {
        VideoUploader uploader = new VideoUploader();
        uploader.skipThumb = true;
        uploader.chatFast = true;   // no eager HLS: chat never uses it, and it delays the last chunk
        activeUploader = uploader;
        new Thread(() -> uploader.doUpload(ctx, compressed, null, "image", callback, 1)).start();
        return uploader;
    }

    /**
     * Video note FULL E2E: uploads an already-encrypted file (ciphertext) as a Cloudinary "raw"
     * resource - Cloudinary can't (and must not) decode it. Single direct request, 3 retries with
     * backoff. onSuccess gets thumbUrl == null / videoUrl == the raw URL; w/h/duration are 0 (the
     * caller already knows them). The caller owns deleting {@code encFile}.
     */
    public static void uploadEncryptedRaw(Context ctx, File encFile, UploadCallback callback) {
        new Thread(() -> {
            if (!NetworkUtils.isOnline(ctx)) {
                MAIN.post(() -> callback.onError(new Exception("No internet connection")));
                return;
            }
            VideoUploader u = new VideoUploader();
            Exception last = null;
            for (int attempt = 1; attempt <= MAX_RETRY; attempt++) {
                try {
                    MAIN.post(() -> callback.onProgress(0));
                    final String url = u.uploadDirect(encFile, "raw", "callx/videos/note",
                            pct -> MAIN.post(() -> callback.onProgress(pct)));
                    MAIN.post(() -> {
                        callback.onProgress(100);
                        callback.onSuccess(null, url, 0, 0, 0);
                    });
                    return;
                } catch (Exception e) {
                    last = e;
                    Log.e(TAG, "Encrypted raw upload attempt " + attempt + " failed: " + e.getMessage());
                    if (attempt < MAX_RETRY) {
                        try { Thread.sleep((long) Math.pow(2, attempt) * 1000L); }
                        catch (InterruptedException ignored) { }
                    }
                }
            }
            final Exception fe = last != null ? last : new Exception("Upload failed");
            MAIN.post(() -> callback.onError(fe));
        }, "vnote-e2e-upload").start();
    }

    /**
     * Overload: upload with a custom videoFile (e.g. the audio-mixed output).
     * All other metadata (dimensions, duration, thumb) comes from {@code compressed}.
     */
    public static VideoUploader upload(Context ctx, VideoCompressor.Result compressed,
                                       File videoOverride, UploadCallback callback) {
        if (videoOverride == null || !videoOverride.exists()) {
            // Fallback to normal upload if override is invalid
            return upload(ctx, compressed, callback);
        }
        VideoUploader uploader = new VideoUploader();
        activeUploader = uploader;
        new Thread(() -> uploader.doUploadWithOverride(ctx, compressed, videoOverride, callback, 1)).start();
        return uploader;
    }

    /** Same as doUpload but uses videoOverride as the video file to upload. */
    private void doUploadWithOverride(Context ctx, VideoCompressor.Result r,
                                      File videoOverride,
                                      UploadCallback cb, int attempt) {
        paused = false;
        try {
            MAIN.post(() -> cb.onProgress(5));

            String thumbUrl = r.thumbFile != null && r.thumbFile.exists()
                ? uploadDirect(r.thumbFile, "image", "callx/videos/thumb",
                    pct -> MAIN.post(() -> cb.onProgress(5 + pct / 5)))
                : "";

            MAIN.post(() -> cb.onProgress(25));

            final JSONObject[] lastVideoResponseJson = new JSONObject[1];
            String videoUrl = uploadVideoChunked(videoOverride, "callx/videos/file", EAGER_HLS,
                pct -> MAIN.post(() -> cb.onProgress(25 + (pct * 70 / 100))), lastVideoResponseJson);

            MAIN.post(() -> cb.onProgress(98));

            VideoCompressor.safeDelete(r.thumbFile);
            // Do NOT delete videoOverride — AudioMixHelper cache cleanup handled separately.

            final String fThumb = thumbUrl, fVideo = videoUrl;
            final String fVideo480  = cloudinaryQualityUrl(videoUrl, 854,  480);
            final String fVideo720  = cloudinaryQualityUrl(videoUrl, 1280, 720);
            final String fVideo1080 = cloudinaryQualityUrl(videoUrl, 1920, 1080);
            final String fHlsUrl    = parseEagerHlsUrl(lastVideoResponseJson[0]);
            MAIN.post(() -> cb.onSuccessWithHls(fThumb, fVideo, fHlsUrl,
                fVideo480, fVideo720, fVideo1080, r.durationMs, r.width, r.height));

        } catch (Exception e) {
            if (cancelled) return;
            if (attempt < MAX_RETRY) {
                Log.w(TAG, "Upload attempt " + attempt + " failed, retrying…", e);
                doUploadWithOverride(ctx, r, videoOverride, cb, attempt + 1);
            } else {
                MAIN.post(() -> cb.onError(e));
            }
        }
    }

    public void pause()  { paused    = true;  }
    public void resume() { paused    = false; }
    public void cancel() { cancelled = true;  }

    public static void cancelActive() {
        if (activeUploader != null) activeUploader.cancel();
    }

    // ── Upload logic ───────────────────────────────────────────────────────

    private void doUpload(Context ctx, VideoCompressor.Result r,
                          UploadCallback cb, int attempt) {
        doUpload(ctx, r, null, "image", cb, attempt);
    }

    private void doUpload(Context ctx, VideoCompressor.Result r, File thumbFileOverride,
                          String thumbResourceType, UploadCallback cb, int attempt) {
        if (cancelled) {
            MAIN.post(() -> cb.onError(new Exception("Upload cancelled")));
            return;
        }
        if (!NetworkUtils.isOnline(ctx)) {
            MAIN.post(() -> cb.onError(new Exception("No internet connection")));
            return;
        }

        try {
            MAIN.post(() -> cb.onProgress(0));

            // 1. Thumbnail (0–20%) — small, direct upload. When
            // thumbFileOverride is set (Media E2E video thumbnail), upload
            // THAT (the encrypted temp file) with the given resourceType
            // ("raw") instead of the plaintext r.thumbFile.
            File thumbToUpload = (thumbFileOverride != null) ? thumbFileOverride : r.thumbFile;
            final boolean parallelThumb = chatFast && !skipThumb;
            final String[] parallelThumbUrl = new String[1];
            Thread thumbThread = null;
            String thumbUrl = null;
            if (parallelThumb) {
                thumbThread = new Thread(() -> {
                    try {
                        if (thumbToUpload != null && thumbToUpload.exists()) {
                            parallelThumbUrl[0] = uploadDirect(thumbToUpload, thumbResourceType,
                                    "callx/videos/thumb", pct -> { });
                        }
                    } catch (Exception te) {
                        Log.w(TAG, "Parallel thumb upload failed (non-fatal): " + te.getMessage());
                    }
                }, "video-thumb-upload");
                thumbThread.start();
            } else if (!skipThumb) {
                thumbUrl = uploadDirect(thumbToUpload, thumbResourceType, "callx/videos/thumb",
                    pct -> MAIN.post(() -> cb.onProgress((int)(pct * 0.20f))));
            }
            final boolean fullRangeProgress = skipThumb || parallelThumb;

            // 2. Video (20–100%) — chunked for large files.
            // lastVideoResponseJson[] is filled in by uploadVideoChunked()/uploadDirect()
            // with the raw Cloudinary JSON of the FINAL request, so we can pull the
            // `eager` HLS manifest out of it without changing every call site's
            // return type from String → object.
            final JSONObject[] lastVideoResponseJson = new JSONObject[1];
            String videoUrl = uploadVideoChunked(r.videoFile, "callx/videos/file", chatFast ? null : EAGER_HLS,
                pct -> MAIN.post(() -> cb.onProgress(fullRangeProgress ? (int) pct : 20 + (int)(pct * 0.80f))), lastVideoResponseJson);
            if (thumbThread != null) {
                try { thumbThread.join(60_000L); } catch (InterruptedException ignored) {}
                thumbUrl = parallelThumbUrl[0];
            }

            // 3. Record compression stats internally (no API change needed)
            try {
                new VideoQualityPreferences(ctx)
                    .recordCompression(r.originalBytes, r.compressedBytes);
            } catch (Exception ignored) {}

            // 4. Cleanup
            VideoCompressor.safeDelete(r.thumbFile);
            VideoCompressor.safeDelete(r.videoFile);

            // Generate Cloudinary adaptive quality URLs (no extra upload needed)
            // — kept as fallback for pre-HLS reels / accounts without the
            // Adaptive Streaming add-on.
            final String fVideo480  = cloudinaryQualityUrl(videoUrl, 854,  480);
            final String fVideo720  = cloudinaryQualityUrl(videoUrl, 1280, 720);
            final String fVideo1080 = cloudinaryQualityUrl(videoUrl, 1920, 1080);
            final String fHlsUrl    = parseEagerHlsUrl(lastVideoResponseJson[0]);
            final String fThumbUrl  = thumbUrl;

            MAIN.post(() -> {
                cb.onProgress(100);
                cb.onSuccessWithHls(fThumbUrl, videoUrl, fHlsUrl,
                    fVideo480, fVideo720, fVideo1080,
                    r.durationMs, r.width, r.height);
            });

        } catch (Exception e) {
            Log.e(TAG, "Upload attempt " + attempt + " failed: " + e.getMessage());
            if (!cancelled && attempt < MAX_RETRY) {
                long delay = (long) Math.pow(2, attempt) * 1000L;
                try { Thread.sleep(delay); } catch (InterruptedException ignored) {}
                doUpload(ctx, r, thumbFileOverride, thumbResourceType, cb, attempt + 1);
            } else {
                MAIN.post(() -> cb.onError(new Exception(
                    "Upload failed after " + attempt + " tries: " + e.getMessage())));
            }
        }
    }

    // ── Chunked video upload (5 MB chunks) ────────────────────────────────

    /**
     * ✅ FIX (401 on reel upload): wraps uploadVideoChunked() with an
     * automatic fallback. Requesting the "sp_full_hd/m3u8" HLS eager
     * transform requires Cloudinary's Adaptive Streaming add-on. When that
     * add-on is NOT enabled on the account, Cloudinary does not silently
     * drop the eager param — it rejects the entire signed upload with
     * HTTP 401 (Unauthorized), because the add-on gate is enforced at
     * auth time, not at transformation time. That took down 100% of reel
     * uploads even though the video itself was never the problem.
     *
     * Fix: if the eager-HLS attempt fails with a 401, retry once with
     * eager = null (plain signed upload, no HLS manifest requested). This
     * matches how thumbnails/photos/chat media (which never request eager)
     * already upload successfully on this same account.
     */
    private File resumeState;

    private JSONObject readResume(long size) {
        if (resumeState == null || !resumeState.isFile()) return null;
        try (FileInputStream in = new FileInputStream(resumeState)) {
            final byte[] buf = new byte[(int) resumeState.length()];
            for (int off = 0, n; off < buf.length && (n = in.read(buf, off, buf.length - off)) != -1; off += n) { }
            final JSONObject j = new JSONObject(new String(buf, java.nio.charset.StandardCharsets.UTF_8));
            final boolean usable = j.getLong("size") == size
                    && System.currentTimeMillis() - j.getLong("startedAt") < 50L * 60 * 1000;
            return usable ? j : null;
        } catch (Exception e) {
            Log.w(TAG, "resume state unreadable", e);
            return null;
        }
    }

    private void writeResume(JSONObject sign, String uploadId, long startedAt, long offset, long size) {
        if (resumeState == null) return;
        try (java.io.FileOutputStream out = new java.io.FileOutputStream(resumeState)) {
            out.write(new JSONObject().put("sign", sign).put("uploadId", uploadId).put("startedAt", startedAt)
                    .put("offset", offset).put("size", size).toString()
                    .getBytes(java.nio.charset.StandardCharsets.UTF_8));
        } catch (Exception e) {
            Log.w(TAG, "resume state not saved", e);
        }
    }

    private String uploadVideoChunked(File file, String folder, String eager,
                                      ProgressListener progress, JSONObject[] outLastResponseJson)
            throws Exception {
        try {
            return uploadVideoChunkedInternal(file, folder, eager, progress, outLastResponseJson);
        } catch (IOException e) {
            String msg = e.getMessage() != null ? e.getMessage() : "";
            boolean isEagerRequest = eager != null && !eager.isEmpty();
            boolean looksLikeAddonAuthReject = msg.contains("(401)");
            if (isEagerRequest && looksLikeAddonAuthReject) {
                Log.w(TAG, "Eager HLS upload rejected with 401 (Adaptive Streaming "
                    + "add-on likely not enabled on this Cloudinary account) — "
                    + "retrying reel upload without the eager transform.", e);
                if (progress != null) progress.onProgress(0);
                return uploadVideoChunkedInternal(file, folder, null, progress, outLastResponseJson);
            }
            throw e;
        }
    }

    private String uploadVideoChunkedInternal(File file, String folder, String eager,
                                      ProgressListener progress, JSONObject[] outLastResponseJson)
            throws Exception {
        if (file == null || !file.exists() || file.length() == 0)
            throw new IOException("Video file missing or empty");

        // Small files: direct upload (no chunking overhead)
        if (file.length() <= CHUNK_SIZE)
            return uploadDirect(file, "video", folder, eager, progress, outLastResponseJson);

        // Sign once for the entire upload — eager MUST be included here too,
        // since it's part of what gets signed (see server /cloudinary/sign/video).
        JSONObject payload = new JSONObject()
            .put("folder", folder).put("resource_type", "video");
        if (eager != null && !eager.isEmpty()) payload.put("eager", eager);
        // Resume: the same upload id and signature, inside the signature's one-hour life.
        final JSONObject saved = readResume(file.length());
        JSONObject s = saved != null ? saved.getJSONObject("sign") : sign(payload);

        String apiKey  = s.getString("api_key");
        String sig     = s.getString("signature");
        String ts      = s.getString("timestamp");
        String cloud   = s.optString("cloud_name", Constants.CLOUDINARY_CLOUD_NAME);
        String f       = s.optString("folder", folder);
        String uploadId = saved != null ? saved.getString("uploadId")
                : UUID.randomUUID().toString().replace("-", "");
        final long startedAt = saved != null ? saved.getLong("startedAt") : System.currentTimeMillis();
        String upUrl   = "https://api.cloudinary.com/v1_1/" + cloud + "/video/upload";

        long   fileSize    = file.length();
        long   offset      = saved != null ? saved.getLong("offset") : 0;
        int    chunkNum    = (int) (offset / CHUNK_SIZE);
        int    totalChunks = (int) Math.ceil((double) fileSize / CHUNK_SIZE);
        String lastUrl     = null;

        try (FileInputStream fis = new FileInputStream(file)) {
            byte[] chunkBuf = new byte[(int) CHUNK_SIZE];
            if (offset > 0) fis.getChannel().position(offset);
            while (offset < fileSize) {
                // Pause support
                while (paused && !cancelled) {
                    try { Thread.sleep(300); } catch (InterruptedException ignored) {}
                }
                if (cancelled) throw new Exception("Upload cancelled");

                int bytesRead = fis.read(chunkBuf);
                if (bytesRead <= 0) break;
                byte[] chunkData = Arrays.copyOf(chunkBuf, bytesRead);
                long end = offset + bytesRead - 1;

                final int    cNum    = chunkNum;
                final int    cTotal  = totalChunks;
                MultipartBody.Builder chunkBuilder = new MultipartBody.Builder()
                    .setType(MultipartBody.FORM)
                    .addFormDataPart("file", "chunk.mp4",
                        new CountingRequestBody(
                            RequestBody.create(chunkData, MediaType.parse("video/mp4")),
                            pct -> {
                                if (progress != null) {
                                    float overall = (cNum + pct / 100f) / cTotal;
                                    progress.onProgress((int)(overall * 100));
                                }
                            }))
                    .addFormDataPart("api_key",   apiKey)
                    .addFormDataPart("timestamp", ts)
                    .addFormDataPart("signature", sig)
                    .addFormDataPart("folder",    f);
                if (eager != null && !eager.isEmpty()) chunkBuilder.addFormDataPart("eager", eager);
                RequestBody multipart = chunkBuilder.build();

                Request req = new Request.Builder()
                    .url(upUrl).post(multipart)
                    .header("X-Unique-Upload-Id", uploadId)
                    .header("Content-Range", "bytes " + offset + "-" + end + "/" + fileSize)
                    .build();

                // v1137: a failed chunk is re-sent (same Content-Range, same upload id) up to 3 times instead of
                // throwing and restarting the WHOLE file from chunk 0 on the outer retry. 4xx fails fast.
                int chunkTry = 0;
                while (true) {
                    try {
                        Response res  = HTTP.newCall(req).execute();
                        String resBody = res.body() != null ? res.body().string() : "";
                        res.close();
                        final int code = res.code();

                        if (code == 200) {
                            JSONObject j = new JSONObject(resBody);
                            lastUrl = j.optString("secure_url", j.optString("url", ""));
                            if (outLastResponseJson != null) outLastResponseJson[0] = j;
                        } else if (code == 308) {
                            Log.d(TAG, "Chunk " + chunkNum + " accepted (308), continuing");
                        } else if (code >= 500 && ++chunkTry < 3 && !cancelled) {
                            Log.w(TAG, "Chunk " + chunkNum + " got " + code + ", re-sending (" + chunkTry + ")");
                            Thread.sleep(500L * chunkTry);
                            continue;
                        } else {
                            // Rejected: the next attempt starts a fresh upload.
                            if (code < 500 && resumeState != null) resumeState.delete();
                            throw new IOException("Chunk " + chunkNum + " failed ("
                                + code + "): " + resBody);
                        }
                        break;
                    } catch (java.net.SocketException | java.net.SocketTimeoutException
                             | java.io.EOFException ne) {
                        if (++chunkTry >= 3 || cancelled) throw ne;
                        Log.w(TAG, "Chunk " + chunkNum + " network error, re-sending (" + chunkTry + ")", ne);
                        try { Thread.sleep(500L * chunkTry); } catch (InterruptedException ignored) {}
                    }
                }

                offset += bytesRead;
                chunkNum++;
                // The last chunk is not recorded: its reply carries the URL.
                if (offset < fileSize) writeResume(s, uploadId, startedAt, offset, fileSize);
            }
        }

        if (lastUrl == null || lastUrl.isEmpty())
            throw new IOException("No URL returned after chunked upload");
        if (resumeState != null) resumeState.delete();
        if (progress != null) progress.onProgress(100);
        Log.d(TAG, "Chunked upload done: " + lastUrl);
        return lastUrl;
    }

    // ── Single-part direct upload ──────────────────────────────────────────

    /** Original signature — thumbs and any resourceType with no eager transform. */
    private String uploadDirect(File file, String resourceType,
                                String folder, ProgressListener progress)
        throws Exception {
        return uploadDirect(file, resourceType, folder, null, progress, null);
    }

    /**
     * Overload: optional eager transform (video HLS) + optional out-param to
     * capture the raw Cloudinary response JSON, so the caller can pull the
     * `eager` array (manifest url) out without changing this method's return
     * type everywhere it's already used.
     */
    private String uploadDirect(File file, String resourceType, String folder,
                                String eager, ProgressListener progress,
                                JSONObject[] outResponseJson)
        throws Exception {

        if (file == null || !file.exists() || file.length() == 0)
            throw new IOException("File missing/empty: "
                + (file != null ? file.getPath() : "null"));

        JSONObject payload = new JSONObject()
            .put("folder", folder).put("resource_type", resourceType);
        if (eager != null && !eager.isEmpty()) payload.put("eager", eager);
        JSONObject s = sign(payload);

        String apiKey = s.getString("api_key");
        String sig    = s.getString("signature");
        String ts     = s.getString("timestamp");
        String cloud  = s.optString("cloud_name", Constants.CLOUDINARY_CLOUD_NAME);
        String f      = s.optString("folder", folder);

        String mime = "image".equals(resourceType) ? "image/webp" : "video/mp4";
        String ext  = "image".equals(resourceType) ? "webp"       : "mp4";

        RequestBody fileBody = new CountingRequestBody(
            RequestBody.create(file, MediaType.parse(mime)), progress);

        MultipartBody.Builder mb = new MultipartBody.Builder()
            .setType(MultipartBody.FORM)
            .addFormDataPart("file",      "upload." + ext, fileBody)
            .addFormDataPart("api_key",   apiKey)
            .addFormDataPart("timestamp", ts)
            .addFormDataPart("signature", sig)
            .addFormDataPart("folder",    f);
        if (eager != null && !eager.isEmpty()) mb.addFormDataPart("eager", eager);
        RequestBody multipart = mb.build();

        String upUrl = "https://api.cloudinary.com/v1_1/" + cloud
            + "/" + resourceType + "/upload";
        Response upRes = HTTP.newCall(new Request.Builder().url(upUrl).post(multipart).build())
            .execute();
        String upBody  = upRes.body() != null ? upRes.body().string() : "";
        upRes.close();

        if (!upRes.isSuccessful())
            throw new IOException("Cloudinary " + resourceType + " upload failed ("
                + upRes.code() + "): " + upBody);

        JSONObject j = new JSONObject(upBody);
        if (outResponseJson != null) outResponseJson[0] = j;
        String url   = j.optString("secure_url", j.optString("url", ""));
        if (url.isEmpty())
            throw new IOException("No URL in Cloudinary response for " + resourceType);

        Log.d(TAG, "Uploaded [" + resourceType + "]: " + url);
        return url;
    }

    /**
     * Pulls the HLS manifest (.m3u8) secure_url out of a Cloudinary upload
     * response's `eager` array. Returns "" (never null) if the account has
     * no Adaptive Streaming add-on enabled, the eager transform failed, or
     * responseJson is null — callers treat "" as "fall back to per-quality
     * progressive URLs like before this feature shipped".
     */
    private static String parseEagerHlsUrl(JSONObject responseJson) {
        if (responseJson == null) return "";
        try {
            org.json.JSONArray eager = responseJson.optJSONArray("eager");
            if (eager == null || eager.length() == 0) return "";
            for (int i = 0; i < eager.length(); i++) {
                JSONObject e = eager.optJSONObject(i);
                if (e == null) continue;
                String url = e.optString("secure_url", e.optString("url", ""));
                if (!url.isEmpty() && url.contains(".m3u8")) return url;
            }
        } catch (Exception ex) {
            Log.w(TAG, "parseEagerHlsUrl: " + ex.getMessage());
        }
        return "";
    }

    // ── Sign helper ───────────────────────────────────────────────────────

    private static JSONObject sign(JSONObject payload) throws Exception {
        Request req = new Request.Builder()
            .url(Constants.SERVER_URL + "/cloudinary/sign")
            .post(RequestBody.create(payload.toString(), MediaType.parse("application/json")))
            .build();
        Response res  = HTTP.newCall(req).execute();
        String   body = res.body() != null ? res.body().string() : "";
        res.close();
        if (!res.isSuccessful())
            throw new IOException("Sign failed (" + res.code() + "): " + body);
        return new JSONObject(body);
    }

    // ── Progress tracking ─────────────────────────────────────────────────

    interface ProgressListener { void onProgress(int pct); }

    private static class CountingRequestBody extends RequestBody {
        private final RequestBody      delegate;
        private final ProgressListener listener;

        CountingRequestBody(RequestBody d, ProgressListener l) {
            this.delegate = d; this.listener = l;
        }
        @Override public MediaType contentType()     { return delegate.contentType(); }
        @Override public long contentLength() throws IOException { return delegate.contentLength(); }
        @Override public void writeTo(okio.BufferedSink sink) throws IOException {
            long total = contentLength();
            // PERF: same percent-dedupe + ~30fps time-throttle as MediaCache's
            // download-progress path (see MediaCache.PROGRESS_TICK_MIN_INTERVAL_MS).
            // Previously this fired on EVERY okio buffer segment written —
            // no dedupe at all — each one a MAIN.post() + canvas invalidate().
            // On a fast link that's far more posts/redraws per second than
            // the display can show or the eye can tell apart from 30/sec.
            okio.ForwardingSink fw = new okio.ForwardingSink(sink) {
                long written = 0;
                int lastPercent = -1;
                long lastTickAt = 0L;
                @Override public void write(okio.Buffer src, long n) throws IOException {
                    super.write(src, n);
                    written += n;
                    if (total > 0 && listener != null) {
                        int percent = (int) Math.min(99, (written * 100) / total);
                        if (percent != lastPercent) {
                            long now = android.os.SystemClock.elapsedRealtime();
                            boolean isFinal = percent >= 99;
                            if (isFinal || now - lastTickAt >= 33L) {
                                lastPercent = percent;
                                lastTickAt = now;
                                listener.onProgress(percent);
                            }
                        }
                    }
                }
            };
            okio.BufferedSink buffered = okio.Okio.buffer(fw);
            delegate.writeTo(buffered);
            buffered.flush(); // flush internal buffer → sink, prevents "unexpected end of stream"
        }
    }

    // ── Original Audio Upload ─────────────────────────────────────────────

    /**
     * Callback for uploadOriginalAudio().
     */
    public interface AudioUploadCallback {
        void onSuccess(String audioUrl);
        /**
         * ✅ NEW: called with BOTH the full-quality original audio URL and a
         * small mono/low-bitrate preview URL (used by SoundDetailActivity's
         * play button so it doesn't stream the full-quality file just to
         * preview a sound — see PreviewAudioEncoder).
         * Default just forwards to the old single-URL callback so existing
         * overrides that only implement onSuccess(String) keep working.
         */
        default void onSuccess(String audioUrl, String previewAudioUrl) {
            onSuccess(audioUrl);
        }
        /**
         * ✅ NEW: audio-fingerprint match result (Instagram-style "someone
         * else already posted this exact audio, even though I never picked
         * it from a sound page" detection — see /audio/match on the server).
         *
         * @param audioUrl        full-quality original audio URL (Cloudinary)
         * @param previewAudioUrl low-bitrate preview URL, may be ""
         * @param soundId         the sounds/{soundId} this reel should link
         *                        to — either an EXISTING sound (if matched)
         *                        or the fresh "orig_{reelId}" id (if not)
         * @param matched         true  → soundId belongs to another (or the
         *                                same) creator's earlier reel; treat
         *                                exactly like a picked existing sound
         *                        false → this is a genuinely new original;
         *                                caller should register it as such
         * @param ownerUid        original creator's uid when matched != own
         *                        upload; "" if unknown/not matched
         *
         * Default just forwards to the 2-arg callback with matched=false,
         * so existing overrides keep compiling/working unchanged.
         */
        default void onSuccess(String audioUrl, String previewAudioUrl,
                                String soundId, boolean matched, String ownerUid) {
            onSuccess(audioUrl, previewAudioUrl);
        }
        /**
         * ✅ NEW: same as the 5-arg onSuccess, plus offsetSec — where inside
         * the MATCHED original track this upload's audio actually starts
         * (server-side offset-consistent landmark alignment; see
         * /audio/match "v2" on the server). 0 when matched==false, or when
         * this upload's audio effectively starts at the original's start.
         * Only meaningful when matched==true.
         *
         * Default just forwards to the 5-arg callback, so existing overrides
         * keep compiling/working unchanged.
         */
        default void onSuccess(String audioUrl, String previewAudioUrl,
                                String soundId, boolean matched, String ownerUid,
                                double offsetSec) {
            onSuccess(audioUrl, previewAudioUrl, soundId, matched, ownerUid);
        }
        /**
         * ✅ NEW (v3): same as the 6-arg onSuccess, plus speedFactor — how
         * much faster (>1.0) or slower (<1.0) this upload's audio plays
         * relative to the MATCHED original (server-side "undo a linked
         * speed/pitch change" fallback; see /audio/match "v3" on the
         * server). 1.0 when matched==false, or when the match didn't need
         * a speed adjustment. Only meaningful when matched==true.
         *
         * Default just forwards to the 6-arg callback, so existing overrides
         * keep compiling/working unchanged.
         */
        default void onSuccess(String audioUrl, String previewAudioUrl,
                                String soundId, boolean matched, String ownerUid,
                                double offsetSec, double speedFactor) {
            onSuccess(audioUrl, previewAudioUrl, soundId, matched, ownerUid, offsetSec);
        }
        /**
         * ✅ NEW (v6): same as the 7-arg onSuccess, plus copyrightMatch — the
         * server's licensed-catalog verdict for THIS upload's audio (see
         * /audio/match "v6" / matchLicensedCatalog on the server), or null
         * when nothing in the licensed catalog matched. When non-null it has
         * the shape: {matched:true, track_id, title, artist, rights_holder,
         * policy ("mute"|"block"|"allow_credit"), offset_sec, speed_factor}.
         * Independent of the soundId/matched/ownerUid params above — a reel
         * can simultaneously "match" a user's earlier original sound AND a
         * licensed track, if that user's earlier upload was itself an
         * unlicensed use of copyrighted audio.
         *
         * Default just forwards to the 7-arg callback, so existing overrides
         * keep compiling/working unchanged.
         */
        default void onSuccess(String audioUrl, String previewAudioUrl,
                                String soundId, boolean matched, String ownerUid,
                                double offsetSec, double speedFactor,
                                JSONObject copyrightMatch) {
            onSuccess(audioUrl, previewAudioUrl, soundId, matched, ownerUid, offsetSec, speedFactor);
        }
        /**
         * ✅ FIX (silent-timeout gap): same as the 8-arg onSuccess, plus
         * timedOut — true when the fingerprint match job never actually
         * answered (server queue backlog, cold dyno, dropped RTDB
         * connection) and this method gave up after its bounded wait,
         * as opposed to the server genuinely answering "no match found".
         * Previously both cases were indistinguishable — matched just came
         * back false either way, so a busy server silently produced a
         * fresh "new original" with no signal to the caller that the check
         * itself never completed. Default forwards to the 8-arg callback,
         * so existing overrides keep compiling/working unchanged.
         */
        default void onSuccess(String audioUrl, String previewAudioUrl,
                                String soundId, boolean matched, String ownerUid,
                                double offsetSec, double speedFactor,
                                JSONObject copyrightMatch, boolean timedOut) {
            onSuccess(audioUrl, previewAudioUrl, soundId, matched, ownerUid, offsetSec, speedFactor, copyrightMatch);
        }
        /**
         * ✅ NEW (late re-link): the fingerprint job timed out (reel was posted as a
         * "new sound"), but the server finished it a bit later. Called on the main
         * thread with the real verdict so the caller can move the reel onto the
         * matched sound / apply the copyright policy. Default: ignore.
         */
        /** The video has no audio track at all (extraction found nothing). Default: same as onError. */
        default void onNoAudioTrack() { onError(new Exception("No audio track")); }

        default void onLateMatch(String audioUrl, String previewAudioUrl,
                                 String soundId, boolean matched, String ownerUid,
                                 double offsetSec, double speedFactor,
                                 JSONObject copyrightMatch) { }
        void onError(Exception e);
    }

    /**
     * Extracts audio from a local video file using MediaExtractor + MediaMuxer
     * (no FFmpeg needed), compresses it to AAC 128 kbps, and uploads to Cloudinary.
     *
     * Called after video is already uploaded; audioUrl is then saved to Firebase
     * as {@code ReelModel.originalAudioUrl}.
     *
     * @param ctx       Context
     * @param videoFile Compressed/mixed video file (already exists locally)
     * @param ownerUid  uploader's uid — needed to credit a NEW original audio
     *                  to the right person, and to skip crediting a match
     *                  back to yourself
     * @param reelId    the reel this audio belongs to — used to derive the
     *                  fallback "orig_{reelId}" sound id when no match is found
     * @param callback  AudioUploadCallback with Cloudinary URL on success
     */
    public static void uploadOriginalAudio(Context ctx, java.io.File videoFile,
                                           String ownerUid, String reelId,
                                           AudioUploadCallback callback) {
        new Thread(() -> {
            java.io.File audioOut   = null;
            java.io.File previewOut = null;
            try {
                // ── Step 1: Extract original audio (passthrough, no re-encode) ─
                audioOut = extractAudioToM4a(ctx, videoFile);
                if (audioOut == null || !audioOut.exists() || audioOut.length() == 0) {
                    MAIN.post(() -> callback.onError(
                        new Exception("Audio extraction produced empty file")));
                    return;
                }

                // ── Step 2: Upload original (full-quality) audio ───────────
                final java.io.File finalAudio = audioOut;
                String audioUrl = uploadAudioDirect(finalAudio, "callx/audio/original");
                if (audioUrl == null || audioUrl.isEmpty()) {
                    MAIN.post(() -> callback.onError(
                        new Exception("Cloudinary returned empty URL for audio")));
                    return;
                }

                // ── Step 3: Generate + upload a small mono/low-bitrate PREVIEW ─
                // ✅ FIX: this is what SoundDetailActivity's play button streams,
                // so a sound preview costs ~30-100 KB instead of the 200-300 KB
                // the full-quality passthrough file used to cost (Instagram-style).
                // If this step fails for any reason, we still succeed with the
                // original URL alone — previewAudioUrl falls back client-side.
                String previewUrl = "";
                try {
                    previewOut = PreviewAudioEncoder.generatePreview(videoFile, ctx.getCacheDir());
                    if (previewOut.exists() && previewOut.length() > 0) {
                        previewUrl = uploadAudioDirect(previewOut, "callx/audio/preview");
                    }
                } catch (Exception previewEx) {
                    Log.w(TAG, "Preview audio generation/upload failed, continuing without it", previewEx);
                }

                final String fUrl        = audioUrl;
                final String fPreviewUrl = previewUrl != null ? previewUrl : "";

                // ── Step 2.5: audio-fingerprint match against the server ───
                // Runs on THIS background thread (audioOut still exists here —
                // it gets deleted in the finally block below, after this).
                // Never blocks the reel post itself: this whole method already
                // runs after the reel is live (see ReelUploadActivity caller),
                // and any failure here just falls back to "new original audio",
                // same as before this feature existed.
                String  fallbackSoundId  = "orig_" + reelId;
                String  matchedSoundId   = fallbackSoundId;
                boolean matched          = false;
                String  matchedOwnerUid  = "";
                double  matchedOffsetSec = 0;
                double  matchedSpeedFactor = 1.0;
                JSONObject matchedCopyrightMatch = null;
                boolean matchTimedOut    = false;
                String  timedOutJobId    = null;
                try {
                    JSONObject matchResult =
                        matchAudioFingerprint(finalAudio, ownerUid, reelId, fallbackSoundId);
                    if (matchResult != null) {
                        matched            = matchResult.optBoolean("matched", false);
                        matchedSoundId     = matchResult.optString("sound_id", fallbackSoundId);
                        matchedOwnerUid    = matchResult.optString("owner_uid", "");
                        matchedOffsetSec   = matchResult.optDouble("offset_sec", 0);
                        matchedSpeedFactor = matchResult.optDouble("speed_factor", 1.0);
                        matchedCopyrightMatch = matchResult.optJSONObject("copyright_match");
                        if (matchedSoundId == null || matchedSoundId.isEmpty()) {
                            matchedSoundId = fallbackSoundId;
                        }
                    }
                } catch (AudioMatchTimeoutException timeoutEx) {
                    // ✅ FIX (silent-timeout gap): the job genuinely never answered
                    // (queue backlog / cold dyno / dropped RTDB listener) — this is
                    // NOT the same thing as the server answering "no match". Falls
                    // back to "new original" exactly as before, but the caller now
                    // gets told the check itself didn't complete.
                    Log.w(TAG, "Audio fingerprint match timed out (non-fatal): " + timeoutEx.getMessage());
                    matchTimedOut = true;
                    timedOutJobId = timeoutEx.jobId;
                } catch (Exception matchEx) {
                    Log.w(TAG, "Audio fingerprint match skipped (non-fatal): " + matchEx.getMessage());
                    // matched stays false, matchedSoundId stays fallbackSoundId — same
                    // behaviour as before this feature existed.
                }

                final String     fSoundId         = matchedSoundId;
                final boolean    fMatched         = matched;
                final String     fOwnerUid        = matchedOwnerUid;
                final double     fOffsetSec       = matchedOffsetSec;
                final double     fSpeedFactor     = matchedSpeedFactor;
                final JSONObject fCopyrightMatch  = matchedCopyrightMatch;
                final boolean    fTimedOut        = matchTimedOut;
                MAIN.post(() -> callback.onSuccess(fUrl, fPreviewUrl, fSoundId, fMatched, fOwnerUid, fOffsetSec, fSpeedFactor, fCopyrightMatch, fTimedOut));

                // ✅ Late re-link: the 25s wait gave up, but the job may still finish
                // (cold server / queue backlog). Keep checking quietly for ~3 more
                // minutes and report the real verdict via onLateMatch().
                if (timedOutJobId != null && !timedOutJobId.isEmpty()) {
                    final String lateJobId = timedOutJobId;
                    for (int attempt = 0; attempt < 9; attempt++) {
                        try { Thread.sleep(20_000); } catch (InterruptedException ie) { break; }
                        try {
                            JSONObject late = pollAudioMatchStatusOnce(lateJobId);
                            if (late == null) continue;
                            final boolean lm = late.optBoolean("matched", false);
                            final String  ls = late.optString("sound_id", "");
                            final String  lo = late.optString("owner_uid", "");
                            final double  lf = late.optDouble("offset_sec", 0);
                            final double  lp = late.optDouble("speed_factor", 1.0);
                            final JSONObject lc = late.optJSONObject("copyright_match");
                            MAIN.post(() -> callback.onLateMatch(fUrl, fPreviewUrl, ls, lm, lo, lf, lp, lc));
                            break;
                        } catch (Exception pe) {
                            Log.w(TAG, "late audio-match poll failed: " + pe.getMessage());
                        }
                    }
                }

            } catch (NoAudioTrackException noAudio) {
                Log.w(TAG, "uploadOriginalAudio: video has no audio track — no sound will be created");
                MAIN.post(callback::onNoAudioTrack);
            } catch (Exception e) {
                Log.e(TAG, "uploadOriginalAudio error", e);
                MAIN.post(() -> callback.onError(e));
            } finally {
                if (audioOut   != null) audioOut.delete();   // cleanup temp
                if (previewOut != null) previewOut.delete(); // cleanup temp
            }
        }).start();
    }

    /**
     * Uses MediaExtractor + MediaMuxer to pull the audio track from a video
     * and write it as a plain .m4a file. No re-encoding — raw AAC passthrough.
     * Fast and zero-quality-loss.
     */
    private static java.io.File extractAudioToM4a(android.content.Context ctx,
                                                   java.io.File videoFile) throws Exception {
        java.io.File outDir  = ctx.getCacheDir();
        java.io.File outFile = new java.io.File(outDir,
            "orig_audio_" + System.currentTimeMillis() + ".m4a");

        android.media.MediaExtractor extractor = new android.media.MediaExtractor();
        extractor.setDataSource(videoFile.getAbsolutePath());

        int audioTrack = -1;
        android.media.MediaFormat audioFormat = null;
        for (int i = 0; i < extractor.getTrackCount(); i++) {
            android.media.MediaFormat fmt = extractor.getTrackFormat(i);
            String mime = fmt.getString(android.media.MediaFormat.KEY_MIME);
            if (mime != null && mime.startsWith("audio/")) {
                audioTrack  = i;
                audioFormat = fmt;
                break;
            }
        }

        if (audioTrack < 0 || audioFormat == null) {
            extractor.release();
            throw new NoAudioTrackException("No audio track found in video file");
        }

        extractor.selectTrack(audioTrack);

        android.media.MediaMuxer muxer = new android.media.MediaMuxer(
            outFile.getAbsolutePath(),
            android.media.MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4);

        int muxAudioTrack = muxer.addTrack(audioFormat);
        muxer.start();

        android.media.MediaCodec.BufferInfo info = new android.media.MediaCodec.BufferInfo();
        java.nio.ByteBuffer buf = java.nio.ByteBuffer.allocate(1024 * 1024); // 1 MB

        while (true) {
            int size = extractor.readSampleData(buf, 0);
            if (size < 0) break;
            info.offset         = 0;
            info.size           = size;
            info.presentationTimeUs = extractor.getSampleTime();
            info.flags          = extractor.getSampleFlags();
            muxer.writeSampleData(muxAudioTrack, buf, info);
            extractor.advance();
        }

        muxer.stop();
        muxer.release();
        extractor.release();

        Log.d(TAG, "Audio extracted: " + outFile.length() / 1024 + " KB → " + outFile.getPath());
        return outFile;
    }

    /**
     * Direct (non-chunked) upload for small audio files to Cloudinary.
     * Uses signed upload (server sign endpoint) — resource_type=raw so Cloudinary
     * stores it as a file (not video/audio transform), streamable via plain URL.
     */
    private static String uploadAudioDirect(java.io.File audioFile, String folder)
            throws Exception {

        // ── Step 1: Get signature from sign server ────────────────────────
        JSONObject payload = new JSONObject();
        payload.put("folder",        folder);
        payload.put("resource_type", "video"); // ✅ video = byte-range streaming, not raw blob
        JSONObject signJson = sign(payload);

        String signature  = signJson.getString("signature");
        String timestamp  = signJson.getString("timestamp");
        String apiKey     = signJson.getString("api_key");
        String cloudName  = signJson.optString("cloud_name", Constants.CLOUDINARY_CLOUD_NAME);
        String folderFinal = signJson.optString("folder", folder);

        // ── Step 2: Upload to Cloudinary ──────────────────────────────────
        byte[] bytes;
        try (java.io.FileInputStream fis = new java.io.FileInputStream(audioFile)) {
            bytes = new byte[(int) audioFile.length()];
            //noinspection ResultOfMethodCallIgnored
            fis.read(bytes);
        }

        String uploadUrl = "https://api.cloudinary.com/v1_1/" + cloudName + "/video/upload";
        RequestBody body = new MultipartBody.Builder()
            .setType(MultipartBody.FORM)
            .addFormDataPart("file", audioFile.getName(),
                RequestBody.create(bytes, MediaType.parse("audio/mp4")))
            .addFormDataPart("api_key",   apiKey)
            .addFormDataPart("timestamp", timestamp)
            .addFormDataPart("signature", signature)
            .addFormDataPart("folder",    folderFinal)
            .build();

        Request req = new Request.Builder().url(uploadUrl).post(body).build();
        try (Response res = HTTP.newCall(req).execute()) {
            String resBody = res.body() != null ? res.body().string() : "";
            if (!res.isSuccessful())
                throw new IOException("Cloudinary audio upload failed (" + res.code() + "): " + resBody);
            JSONObject j = new JSONObject(resBody);
            String url = j.optString("secure_url", j.optString("url", ""));
            if (url.isEmpty())
                throw new IOException("No URL in Cloudinary audio response");
            Log.d(TAG, "Audio uploaded to Cloudinary: " + url);
            return url;
        }
    }

    /**
     * Audio-fingerprint match — asks the server "has anyone already posted a
     * reel with this exact audio (raw upload, not explicitly picked from a
     * sound page)?" See POST /audio/match on the server (pure server-side FFT
     * fingerprinting, no paid API).
     *
     * ✅ ASYNC QUEUE: the server no longer computes the FFT inline — it
     * queues the job and replies 202 immediately with a job_id (see server's
     * runFingerprintJob/pumpFingerprintQueue). We then wait for the result
     * via a normal Firebase RTDB listener on audio_match_jobs/{job_id},
     * bounded by a timeout, instead of holding one HTTP connection open for
     * however long a busy queue takes — same async listener pattern already
     * used for the linked-devices pairing flow on the server.
     *
     * Still fully synchronous from THIS method's caller's point of view (it
     * blocks the background thread it's already running on) — nothing about
     * the calling code in uploadOriginalAudio() had to change.
     *
     * @param audioFile   local extracted audio (m4a) — the SAME file already
     *                    uploaded to Cloudinary a moment ago in this thread
     * @param ownerUid    uploader's uid
     * @param reelId      this reel's id
     * @param newSoundId  the id the server should register this audio under
     *                    if it turns out to be genuinely new ("orig_{reelId}")
     * @return {matched, sound_id, owner_uid, offset_sec, speed_factor} JSON,
     *         or null if the server/queue didn't respond in time — caller
     *         treats null as "no match". offset_sec (server "v2") is where
     *         inside the matched original this upload's audio starts — 0 if
     *         unmatched. speed_factor (server "v3") is how much faster/
     *         slower this upload's audio plays vs the matched original —
     *         1.0 if unmatched or matched without needing a speed adjustment.
     */
    private static JSONObject matchAudioFingerprint(java.io.File audioFile, String ownerUid,
                                                      String reelId, String newSoundId)
            throws Exception {
        OkHttpClient shortClient = HTTP.newBuilder()
            .connectTimeout(10, TimeUnit.SECONDS)
            .readTimeout(15,    TimeUnit.SECONDS) // just submitting the job now — should be fast
            .writeTimeout(20,   TimeUnit.SECONDS)
            .build();

        byte[] bytes;
        try (java.io.FileInputStream fis = new java.io.FileInputStream(audioFile)) {
            bytes = new byte[(int) audioFile.length()];
            //noinspection ResultOfMethodCallIgnored
            fis.read(bytes);
        }

        RequestBody body = new MultipartBody.Builder()
            .setType(MultipartBody.FORM)
            .addFormDataPart("file", audioFile.getName(),
                RequestBody.create(bytes, MediaType.parse("audio/mp4")))
            .addFormDataPart("uid",          ownerUid != null ? ownerUid : "")
            .addFormDataPart("reel_id",      reelId != null ? reelId : "")
            .addFormDataPart("new_sound_id", newSoundId != null ? newSoundId : "")
            .build();

        Request req = withAudioAuth(new Request.Builder()
            .url(Constants.SERVER_URL + "/audio/match")
            .post(body))
            .build();

        String jobId;
        try (Response res = shortClient.newCall(req).execute()) {
            String resBody = res.body() != null ? res.body().string() : "";
            if (!res.isSuccessful()) {
                Log.w(TAG, "/audio/match submit failed (" + res.code() + "): " + resBody);
                return null;
            }
            JSONObject submitJson = new JSONObject(resBody);
            jobId = submitJson.optString("job_id", "");
            if (jobId.isEmpty()) {
                // Backward-compat: an older/non-queued deploy of the server
                // may still return the final result directly — use it as-is.
                return submitJson;
            }
        }

        return waitForAudioMatchJob(jobId);
    }

    /**
     * ✅ FIX (silent-timeout gap): thrown by {@link #waitForAudioMatchJob}
     * when the job never reached "done"/"error" within the bounded wait —
     * distinct from a hard request failure or a genuine "no match" answer,
     * so {@link #uploadOriginalAudio} can tell its caller the check itself
     * never completed instead of silently treating it identically to a
     * real negative result.
     */
    /** Video has no audio stream (silent clip / muted export) — nothing to register as a sound. */
    private static class NoAudioTrackException extends Exception {
        NoAudioTrackException(String m) { super(m); }
    }

    private static class AudioMatchTimeoutException extends Exception {
        final String jobId;
        AudioMatchTimeoutException(String message, String jobId) { super(message); this.jobId = jobId; }
    }

    /**
     * Firebase ID token for the audio endpoints (server now verifies it and
     * takes the uid from the token — a uid in the body is ignored). MUST be
     * called off the main thread. Returns null if signed out / token fetch fails.
     */
    private static String audioAuthToken() {
        try {
            com.google.firebase.auth.FirebaseUser u =
                com.google.firebase.auth.FirebaseAuth.getInstance().getCurrentUser();
            if (u == null) return null;
            return com.google.android.gms.tasks.Tasks
                .await(u.getIdToken(false), 8, TimeUnit.SECONDS).getToken();
        } catch (Exception e) {
            Log.w(TAG, "audioAuthToken failed: " + e.getMessage());
            return null;
        }
    }

    private static Request.Builder withAudioAuth(Request.Builder b) {
        String t = audioAuthToken();
        if (t != null && !t.isEmpty()) b.header("Authorization", "Bearer " + t);
        return b;
    }

    /**
     * Blocks (with a timeout) until audio_match_jobs/{jobId} in Firebase RTDB
     * reaches status "done" or "error", then returns a {matched, sound_id,
     * owner_uid} JSON.
     *
     * ✅ FIX (silent-timeout gap): if the RTDB listener hasn't fired by the
     * bounded wait, this no longer gives up immediately — it makes ONE
     * fallback HTTP GET to /audio/match/status/{jobId} first (the server's
     * own documented polling fallback — see that endpoint's comment), in
     * case the job actually finished but the realtime update was missed
     * (dropped socket, backgrounded process, etc.). Only if THAT also shows
     * the job still isn't done does this throw {@link AudioMatchTimeoutException}
     * — callers must not treat a timeout as equivalent to a confirmed
     * "no match" response.
     */
    private static JSONObject waitForAudioMatchJob(String jobId) throws InterruptedException, AudioMatchTimeoutException {
        final java.util.concurrent.CountDownLatch latch = new java.util.concurrent.CountDownLatch(1);
        final JSONObject[] resultHolder = new JSONObject[1];

        com.google.firebase.database.DatabaseReference jobRef =
            com.google.firebase.database.FirebaseDatabase.getInstance()
                .getReference("audio_match_jobs").child(jobId);

        com.google.firebase.database.ValueEventListener listener =
            new com.google.firebase.database.ValueEventListener() {
                @Override
                public void onDataChange(@androidx.annotation.NonNull com.google.firebase.database.DataSnapshot snap) {
                    String status = snap.child("status").getValue(String.class);
                    if (status == null || status.equals("queued") || status.equals("processing")) {
                        return; // still working — keep listening
                    }
                    if ("done".equals(status)) {
                        try {
                            resultHolder[0] = jobSnapshotToJson(snap);
                        } catch (Exception ignored) { /* resultHolder stays null → treated as no-match */ }
                    } else {
                        Log.w(TAG, "audio_match_jobs/" + jobId + " status=" + status);
                    }
                    jobRef.removeEventListener(this);
                    latch.countDown();
                }

                @Override
                public void onCancelled(@androidx.annotation.NonNull com.google.firebase.database.DatabaseError e) {
                    Log.w(TAG, "audio_match_jobs listener cancelled: " + e.getMessage());
                    latch.countDown();
                }
            };

        jobRef.addValueEventListener(listener);

        // Bounded wait — a queue backlog or a cold Render dyno shouldn't hang
        // the reel post pipeline forever.
        boolean completed = latch.await(25, TimeUnit.SECONDS);
        jobRef.removeEventListener(listener);

        if (completed) return resultHolder[0];

        // ✅ FIX: one last HTTP poll before giving up — the RTDB update may
        // simply not have reached this client (background throttling,
        // flaky connection) even though the job itself finished server-side.
        Log.w(TAG, "audio_match_jobs/" + jobId + " RTDB wait timed out — trying HTTP status fallback");
        try {
            JSONObject polled = pollAudioMatchStatusOnce(jobId);
            if (polled != null) return polled;
        } catch (Exception pollEx) {
            Log.w(TAG, "audio_match_jobs/" + jobId + " HTTP status fallback also failed: " + pollEx.getMessage());
        }

        throw new AudioMatchTimeoutException("audio_match_jobs/" + jobId + " did not complete in time", jobId);
    }

    /** Builds the {matched, sound_id, owner_uid, offset_sec, speed_factor,
     *  copyright_match} JSON from a "done" audio_match_jobs/{jobId} snapshot. */
    private static JSONObject jobSnapshotToJson(com.google.firebase.database.DataSnapshot snap) throws Exception {
        JSONObject j = new JSONObject();
        j.put("matched",   Boolean.TRUE.equals(snap.child("matched").getValue(Boolean.class)));
        j.put("sound_id",  snap.child("sound_id").getValue(String.class));
        j.put("owner_uid", snap.child("owner_uid").getValue(String.class));
        Double offsetSec = snap.child("offset_sec").getValue(Double.class);
        j.put("offset_sec", offsetSec != null ? offsetSec : 0);
        Double speedFactor = snap.child("speed_factor").getValue(Double.class);
        j.put("speed_factor", speedFactor != null ? speedFactor : 1.0);

        com.google.firebase.database.DataSnapshot cmSnap = snap.child("copyright_match");
        if (cmSnap.exists()) {
            JSONObject cm = new JSONObject();
            cm.put("matched", true);
            cm.put("track_id", cmSnap.child("track_id").getValue(String.class));
            cm.put("title", cmSnap.child("title").getValue(String.class));
            cm.put("artist", cmSnap.child("artist").getValue(String.class));
            cm.put("rights_holder", cmSnap.child("rights_holder").getValue(String.class));
            cm.put("policy", cmSnap.child("policy").getValue(String.class));
            j.put("copyright_match", cm);
        }
        return j;
    }

    /**
     * ✅ FIX (silent-timeout gap): one-shot HTTP fallback poll of the
     * server's GET /audio/match/status/{jobId} endpoint — returns the same
     * shape {matched, sound_id, owner_uid, offset_sec, speed_factor,
     * copyright_match} JSON if (and only if) the job's status is "done",
     * or null if it's still queued/processing/not found/errored.
     */
    private static JSONObject pollAudioMatchStatusOnce(String jobId) throws IOException {
        OkHttpClient shortClient = HTTP.newBuilder()
            .connectTimeout(6, TimeUnit.SECONDS)
            .readTimeout(6,    TimeUnit.SECONDS)
            .build();
        Request req = withAudioAuth(new Request.Builder()
            .url(Constants.SERVER_URL + "/audio/match/status/" + jobId)
            .get())
            .build();
        try (Response res = shortClient.newCall(req).execute()) {
            if (!res.isSuccessful() || res.body() == null) return null;
            JSONObject job = new JSONObject(res.body().string());
            if (!"done".equals(job.optString("status", ""))) return null;
            JSONObject j = new JSONObject();
            j.put("matched",   job.optBoolean("matched", false));
            j.put("sound_id",  job.optString("sound_id", ""));
            j.put("owner_uid", job.optString("owner_uid", ""));
            j.put("offset_sec", job.optDouble("offset_sec", 0));
            j.put("speed_factor", job.optDouble("speed_factor", 1.0));
            if (job.has("copyright_match") && !job.isNull("copyright_match")) {
                j.put("copyright_match", job.optJSONObject("copyright_match"));
            }
            return j;
        } catch (org.json.JSONException je) {
            return null;
        }
    }

    /**
     * ✅ FIX (gap #1 — existing/trending sound never fingerprinted): when a
     * reel is posted using an ALREADY-EXISTING sound (picked from a sound
     * page, or a trending track), its audio is never re-extracted/re-
     * uploaded (bandwidth optimization — see registerOrLinkSound), which
     * meant it also never got fingerprinted into the server's match index.
     * A third user later raw-uploading that exact same audio could never
     * be matched against it and would mint a duplicate "original" sound.
     *
     * This fires a fire-and-forget request to the server's
     * POST /audio/index-existing, which is idempotent (skips work
     * immediately if this soundId is already indexed) and downloads+
     * fingerprints the sound's own audioUrl server-side exactly once.
     * Non-fatal / best-effort — never affects the reel post itself, and
     * failures are just logged (same "feature degrades gracefully"
     * contract as the rest of this fingerprinting system).
     */
    /**
     * ✅ FIX (plan item #1 — real trending, not just all-time reel_count):
     * a single {sound_id, window_count} pair from the server's day-windowed
     * /audio/trending ranking (velocity over the trailing N days), as
     * opposed to the app's old all-time-total sort.
     */
    public static class TrendingSoundEntry {
        public final String soundId;
        public final long   windowCount;
        public TrendingSoundEntry(String soundId, long windowCount) {
            this.soundId = soundId;
            this.windowCount = windowCount;
        }
    }

    public interface TrendingSoundsCallback {
        /** Called on the main thread. Empty list on any failure — caller
         *  should fall back to its existing all-time reel_count sort rather
         *  than showing a blank screen (same "degrade gracefully" contract
         *  as the rest of this fingerprinting system). */
        void onResult(java.util.List<TrendingSoundEntry> entries);
    }

    /**
     * ✅ FIX (plan item #1): fetches the server's real trending ranking —
     * GET /audio/trending?days=&limit= — which ranks sound_ids by USAGE
     * VELOCITY over the trailing window (see recordAudioMatchStat /
     * computeTrendingSounds on the server), not just an all-time total.
     * This endpoint already existed server-side but no screen ever called
     * it; ReelTrendingAudioActivity's "Sounds" tab was sorting by raw
     * lifetime reel_count instead. Only returns sound_ids + window_count —
     * caller still needs to look up each sound's title/artist/cover from
     * Firebase's sounds/{id} node for display.
     */
    public static void fetchTrendingSoundIds(int days, int limit, TrendingSoundsCallback callback) {
        new Thread(() -> {
            java.util.List<TrendingSoundEntry> out = new java.util.ArrayList<>();
            try {
                OkHttpClient shortClient = HTTP.newBuilder()
                    .connectTimeout(8, TimeUnit.SECONDS)
                    .readTimeout(8, TimeUnit.SECONDS)
                    .build();
                Request req = new Request.Builder()
                    .url(Constants.SERVER_URL + "/audio/trending?days=" + days + "&limit=" + limit)
                    .get()
                    .build();
                try (Response res = shortClient.newCall(req).execute()) {
                    if (res.isSuccessful() && res.body() != null) {
                        JSONObject json = new JSONObject(res.body().string());
                        JSONArray arr = json.optJSONArray("sounds");
                        if (arr != null) {
                            for (int i = 0; i < arr.length(); i++) {
                                JSONObject s = arr.getJSONObject(i);
                                String id = s.optString("sound_id", "");
                                if (!id.isEmpty()) {
                                    out.add(new TrendingSoundEntry(id, s.optLong("window_count", 0)));
                                }
                            }
                        }
                    } else {
                        Log.w(TAG, "/audio/trending returned " + res.code());
                    }
                }
            } catch (Exception e) {
                Log.w(TAG, "fetchTrendingSoundIds failed (non-fatal, caller falls back): " + e.getMessage());
            }
            final java.util.List<TrendingSoundEntry> result = out;
            MAIN.post(() -> callback.onResult(result));
        }).start();
    }

    public static void indexExistingSoundIfNeeded(String soundId, String audioUrl,
                                                    String ownerUid, String reelId) {
        if (soundId == null || soundId.isEmpty() || audioUrl == null || audioUrl.isEmpty()) return;
        new Thread(() -> {
            try {
                JSONObject body = new JSONObject();
                body.put("sound_id", soundId);
                body.put("audio_url", audioUrl);
                body.put("uid", ownerUid != null ? ownerUid : "");
                body.put("reel_id", reelId != null ? reelId : "");

                RequestBody reqBody = RequestBody.create(
                    body.toString(), MediaType.parse("application/json; charset=utf-8"));
                Request req = withAudioAuth(new Request.Builder()
                    .url(Constants.SERVER_URL + "/audio/index-existing")
                    .post(reqBody))
                    .build();

                OkHttpClient shortClient = HTTP.newBuilder()
                    .connectTimeout(10, TimeUnit.SECONDS)
                    .readTimeout(10,    TimeUnit.SECONDS)
                    .build();
                try (Response res = shortClient.newCall(req).execute()) {
                    if (!res.isSuccessful()) {
                        Log.w(TAG, "/audio/index-existing failed (" + res.code() + ") for sound=" + soundId);
                    }
                }
            } catch (Exception e) {
                Log.w(TAG, "indexExistingSoundIfNeeded skipped (non-fatal): " + e.getMessage());
            }
        }).start();
    }

    private VideoUploader() {}
}

