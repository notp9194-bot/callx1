package com.callx.app.utils;

import android.content.Context;
import android.net.Uri;
import android.util.Base64;

import java.io.BufferedInputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

/**
 * Forwarding already-E2E-encrypted media (image / video note / audio / file / voice-caption clip, and the
 * E2E poster of a plain video) to a DIFFERENT chat partner.
 *
 * WHY a plain "copy mediaUrl" never worked: the original {@code mediaKeyEnc} is wrapped for the ORIGINAL
 * chat's Double Ratchet session — the new recipient can never unwrap it. So every forward needs a NEW
 * envelope wrapped through the new partner's own session.
 *
 * v1044 PERF design (the slow parts of the old version are gone):
 *   1. ONE encrypt + ONE upload per forward ACTION, shared by every recipient. All the heavy work
 *      (read plaintext, AES-GCM, SHA-256, Cloudinary upload) is keyed by a {@code jobKey}; N chats that
 *      forward the same message with the same jobKey join the same in-flight job. Only the tiny envelope
 *      (master key + digest + blurhash/poster) is wrapped per recipient. Each forward still uses a
 *      FRESH master key + fresh ciphertext vs. the ORIGINAL message (no original key/blob is reused).
 *   2. No temp copy of the plaintext: a local original is streamed straight into the encryptor, and a
 *      downloaded original is read straight from MediaCache's decrypted cache file.
 *   3. SHA-256 of the ciphertext is computed in the SAME pass as the encryption (DigestOutputStream) —
 *      no second full read of the .enc file.
 *   4. No thumbnail download / decrypt / re-encrypt / re-upload for photos: the ThumbHash rides in the
 *      envelope exactly like a fresh send. (The old path could inline a thumb ciphertext of up to 48 KB,
 *      which blows the 4000-char {@code mediaKeyEnc} Firebase rule and made the WHOLE message fail.)
 *   5. A plain (non-note) E2E video file is NOT re-uploaded at all — only its poster envelope is re-wrapped.
 *   6. After upload the sender's plaintext is seeded into MediaCache under the NEW url, so the sender's
 *      own forwarded bubble can render (it cannot decrypt its own outgoing envelope).
 */
public final class MediaForwardReEncryptor {

    private MediaForwardReEncryptor() {}

    private static final ExecutorService EXECUTOR =
            Executors.newCachedThreadPool(new PrioThreadFactory("fwd-reencrypt", PrioThreadFactory.MILD));

    /** A cache-miss download of a big original can take a while — the old 30 s cap failed large videos. */
    private static final long DOWNLOAD_TIMEOUT_MS = 5 * 60_000L;
    private static final long JOB_TTL_MS = 15 * 60_000L;
    private static final int BUF = 64 * 1024;

    // ── public types ────────────────────────────────────────────────────

    /** What we know about the ORIGINAL message's media. */
    public static final class Source {
        /** image | video | audio | file */
        public String type;
        public String mediaUrl;
        public String thumbUrl;
        public String mediaKeyEnc;
        public boolean sentByMe;
        public String localPath;
        public String originalChatPartnerUid;
        public String originalMessageId;
        /** Message.fileName — only used to recognise a video note ({@link VideoNote#MARKER}). */
        public String fileName;
        /** Message.blurHash / inlineThumbB64 of the original (own-sent E2E messages can't decrypt their envelope). */
        public String blurHash;
        public String inlineThumbB64;
        /** Cloudinary folder override for the re-upload (null = by type). */
        public String uploadFolder;
    }

    /** Per-recipient outcome — copy onto the outgoing Message. */
    public static final class Result {
        public String mediaUrl;
        /** Only non-null when the original was NOT E2E (plain CDN thumb carried as-is). */
        public String thumbnailUrl;
        /** New envelope wrapped for THIS recipient; null = original wasn't E2E (plain passthrough). */
        public String mediaKeyEnc;
        /** Local-only mirror of the E2E poster so the sender's own video bubble has a first frame. */
        public String inlineThumbB64;
        public Long fileSize;
    }

    public interface ResultCallback {
        void onSuccess(Result r);
        void onError(String reason);
    }

    public interface VoiceCallback {
        void onSuccess(String newVoiceUrl, String newVoiceKeyEnc);
        void onError(String reason);
    }

    // ── public API ──────────────────────────────────────────────────────

    /**
     * @param jobKey one key per (forward action, source message). Every recipient chat of the SAME forward
     *               passes the same key and therefore shares one encrypt+upload. {@code null} = no sharing.
     */
    public static void forwardMedia(Context ctx, String jobKey, Source src, String newPartnerUid,
                                    ResultCallback cb) {
        final Context app = ctx.getApplicationContext();
        final SharedJob job = obtainJob(jobKey);
        if (job.claim()) {
            EXECUTOR.execute(() -> prepare(app, src, job));
        }
        job.await((p, err) -> EXECUTOR.execute(() -> {
            if (p == null) { postResult(cb, null, err != null ? err : "Forward failed"); return; }
            try {
                postResult(cb, wrap(app, p, newPartnerUid), null);
            } catch (FwdException e) {
                postResult(cb, null, e.getMessage());
            } catch (Exception e) {
                postResult(cb, null, "Forward failed: " + e.getMessage());
            }
        }));
    }

    /**
     * Voice Caption on Photo: the attached voice clip, same shared-job + fresh-key rules as
     * {@link #forwardMedia}. Mirrors ChatMediaController#uploadVoiceCaptionThenFinalize's envelope shape.
     */
    public static void forwardVoiceClip(Context ctx, String jobKey, String originalVoiceUrl,
                                        String originalVoiceKeyEnc, boolean originalWasSentByMe,
                                        String originalVoiceLocalPath, String originalChatPartnerUid,
                                        String originalMessageId, String newPartnerUid, VoiceCallback cb) {
        Source s = new Source();
        s.type = "audio";
        s.mediaUrl = originalVoiceUrl;
        s.mediaKeyEnc = originalVoiceKeyEnc;
        s.sentByMe = originalWasSentByMe;
        s.localPath = originalVoiceLocalPath;
        s.originalChatPartnerUid = originalChatPartnerUid;
        // Same cache-slot rule as MediaE2ECrypto#decryptVoiceCaptionKeyOnly: the photo and the clip share one
        // messageId, so the clip must use its own ":voice" slot.
        s.originalMessageId = originalMessageId != null ? originalMessageId + ":voice" : null;
        s.uploadFolder = "callx/voice_caption";
        forwardMedia(ctx, jobKey == null ? null : jobKey + ":voice", s, newPartnerUid, new ResultCallback() {
            @Override public void onSuccess(Result r) { if (cb != null) cb.onSuccess(r.mediaUrl, r.mediaKeyEnc); }
            @Override public void onError(String reason) { if (cb != null) cb.onError(reason); }
        });
    }

    public static void forwardVoiceClip(Context ctx, String originalVoiceUrl,
                                        String originalVoiceKeyEnc, boolean originalWasSentByMe,
                                        String originalVoiceLocalPath, String originalChatPartnerUid,
                                        String originalMessageId, String newPartnerUid, VoiceCallback cb) {
        forwardVoiceClip(ctx, null, originalVoiceUrl, originalVoiceKeyEnc, originalWasSentByMe,
                originalVoiceLocalPath, originalChatPartnerUid, originalMessageId, newPartnerUid, cb);
    }

    // ── shared job (one encrypt + upload for N recipients) ─────────────

    private static final class FwdException extends Exception {
        FwdException(String m) { super(m); }
    }

    /** Recipient-independent outcome of the heavy part. */
    private static final class Prepared {
        boolean passthrough;      // original wasn't E2E — reuse the plain CDN link
        boolean posterOnly;       // plain E2E video: file untouched, only the envelope is re-wrapped
        String  fullUrl;
        String  thumbUrl;         // passthrough only
        byte[]  masterKey;
        byte[]  fullDigest;       // null when the uploaded file is not ciphertext (posterOnly)
        String  blurHash;
        String  inlineJpegB64;    // tiny poster (fits the 4000-char envelope rule)
        Long    fileSize;
    }

    private interface Waiter { void onDone(Prepared p, String err); }

    private static final class SharedJob {
        final long createdAt = System.currentTimeMillis();
        private boolean started, done;
        private Prepared result;
        private String error;
        private final ArrayList<Waiter> waiters = new ArrayList<>();

        synchronized boolean claim() {
            if (started) return false;
            started = true;
            return true;
        }

        void finish(Prepared p, String err) {
            ArrayList<Waiter> w;
            synchronized (this) {
                if (done) return;
                result = p; error = err; done = true;
                w = new ArrayList<>(waiters);
                waiters.clear();
            }
            for (Waiter x : w) x.onDone(p, err);
        }

        void await(Waiter w) {
            Prepared p; String e;
            synchronized (this) {
                if (!done) { waiters.add(w); return; }
                p = result; e = error;
            }
            w.onDone(p, e);
        }
    }

    private static final ConcurrentHashMap<String, SharedJob> JOBS = new ConcurrentHashMap<>();

    private static SharedJob obtainJob(String jobKey) {
        if (jobKey == null || jobKey.isEmpty()) return new SharedJob();
        long now = System.currentTimeMillis();
        for (Iterator<Map.Entry<String, SharedJob>> it = JOBS.entrySet().iterator(); it.hasNext(); ) {
            if (now - it.next().getValue().createdAt > JOB_TTL_MS) it.remove();
        }
        SharedJob fresh = new SharedJob();
        SharedJob prev = JOBS.putIfAbsent(jobKey, fresh);
        return prev != null ? prev : fresh;
    }

    // ── heavy part: plaintext → ciphertext → upload (runs once per job) ─

    private static void prepare(Context ctx, Source s, SharedJob job) {
        try {
            if (s.mediaKeyEnc == null || s.mediaKeyEnc.isEmpty()) {
                // Not E2E originally — nothing to rotate, reuse the plain CDN link.
                if (s.mediaUrl == null || s.mediaUrl.isEmpty()) throw new FwdException("Original media not available");
                Prepared p = new Prepared();
                p.passthrough = true;
                p.fullUrl = s.mediaUrl;
                p.thumbUrl = s.thumbUrl;
                job.finish(p, null);
                return;
            }

            // Our own outgoing ratchet ciphertext can't be decrypted in reverse → env stays null for sentByMe
            // unless the manager still has it cached.
            final MediaE2ECrypto.KeyEnvelope env = MediaE2ECrypto.decryptEnvelopeForMessage(
                    ctx, s.mediaKeyEnc, s.originalChatPartnerUid, s.originalMessageId);
            if (env == null && !s.sentByMe) throw new FwdException("Could not decrypt original media key");

            final boolean isVideo = "video".equals(s.type);
            final boolean fileIsCipher = !isVideo
                    || (env != null ? env.fullDigest != null : VideoNote.MARKER.equals(s.fileName));

            final String blur = env != null ? env.blurHash : s.blurHash;
            String poster = env != null ? env.inlineJpegB64 : null;

            if (isVideo && !fileIsCipher) {
                // Plain video file + E2E poster only → keep the same file, rewrap the poster. Zero upload.
                if (s.mediaUrl == null || s.mediaUrl.isEmpty()) throw new FwdException("Original media not available");
                if (poster == null) {
                    File thumbPlain = null;
                    if (env != null && env.thumbDigest != null && s.thumbUrl != null && !s.thumbUrl.isEmpty()) {
                        thumbPlain = downloadDecrypted(ctx, s.thumbUrl, env.thumbKey(), env.thumbDigest); // cache file, not ours
                        if (thumbPlain != null) poster = VideoInlineThumb.buildTinyE2eJpegB64(thumbPlain);
                    }
                    if (poster == null) poster = tinyPosterFromB64(ctx, s.inlineThumbB64);
                }
                Prepared p = new Prepared();
                p.posterOnly = true;
                p.fullUrl = s.mediaUrl;
                p.masterKey = MediaE2ECrypto.generateKey();
                p.blurHash = blur;
                p.inlineJpegB64 = poster;
                job.finish(p, null);
                return;
            }

            // Encrypted file → need plaintext. Never copy it; stream it straight into the encryptor.
            File plain = null;           // a file we only READ (MediaCache entry) — never deleted here
            final boolean localOk = s.sentByMe && s.localPath != null && !s.localPath.isEmpty()
                    && LocalMediaAvailability.isAvailable(ctx, s.localPath);
            if (!localOk) {
                if (env != null) {
                    plain = downloadDecrypted(ctx, s.mediaUrl, env.fullKey(), env.fullDigest);
                    if (plain == null) throw new FwdException("Could not download/decrypt original media");
                } else {
                    // Own message, local copy gone: the sender seeded the plaintext into MediaCache under the url.
                    plain = MediaCache.getCached(ctx, s.mediaUrl);
                    if (plain == null) throw new FwdException("Original media not available on this device");
                }
            }
            if (poster == null && VideoNote.MARKER.equals(s.fileName)) poster = tinyPosterFromB64(ctx, s.inlineThumbB64);

            final byte[] masterKey = MediaE2ECrypto.generateKey();
            final byte[] fullSubKey = MediaE2ECrypto.deriveKey(masterKey, MediaE2ECrypto.PURPOSE_FULL);
            final File enc = File.createTempFile("fwd_enc", ".enc", ctx.getCacheDir());
            final byte[] digest;
            try (InputStream in = localOk
                    ? openLocal(ctx, s.localPath)
                    : new BufferedInputStream(new FileInputStream(plain), BUF)) {
                digest = MediaE2ECrypto.encryptStreamToFileWithDigest(in, enc, fullSubKey); // encrypt + SHA-256, one pass
            } catch (Exception e) {
                enc.delete();
                throw e;
            }

            final File fPlain = plain;
            final Uri localUri = localOk ? localUriOf(s.localPath) : null;
            final String fPoster = poster;
            CloudinaryUploader.upload(ctx, Uri.fromFile(enc), folderFor(s), "raw", hintFor(s),
                    new CloudinaryUploader.UploadCallback() {
                        @Override public void onSuccess(CloudinaryUploader.Result r) {
                            enc.delete();
                            if (r.secureUrl == null) { job.finish(null, "Re-upload failed"); return; }
                            // Sender's own bubble needs the plaintext under the NEW url (async, off the send path).
                            MediaCache.put(ctx, r.secureUrl, localUri != null ? localUri : Uri.fromFile(fPlain));
                            Prepared p = new Prepared();
                            p.fullUrl = r.secureUrl;
                            p.masterKey = masterKey;
                            p.fullDigest = digest;
                            p.blurHash = blur;
                            p.inlineJpegB64 = fPoster;
                            p.fileSize = r.bytes;
                            job.finish(p, null);
                        }
                        @Override public void onError(String err) {
                            enc.delete();
                            job.finish(null, err != null ? err : "Re-upload failed");
                        }
                    });
        } catch (FwdException e) {
            job.finish(null, e.getMessage());
        } catch (Exception e) {
            job.finish(null, "Forward failed: " + e.getMessage());
        }
    }

    // ── light part: wrap a fresh envelope for ONE recipient ─────────────

    private static Result wrap(Context ctx, Prepared p, String newPartnerUid) throws Exception {
        Result r = new Result();
        r.mediaUrl = p.fullUrl;
        r.fileSize = p.fileSize;
        if (p.passthrough) {
            r.thumbnailUrl = p.thumbUrl;
            return r;
        }
        String json = envelopeJson(p, p.inlineJpegB64);
        String enc = E2EEncryptionManager.getInstance(ctx).encrypt(json, newPartnerUid);
        if (enc == null) throw new FwdException("No secure session with recipient yet");
        String posterUsed = p.inlineJpegB64;
        if (posterUsed != null && enc.length() > VideoInlineThumb.MAX_E2E_ENVELOPE_CHARS) {
            // Never send an oversized envelope (Firebase rule: mediaKeyEnc <= 4000) — drop the poster.
            enc = E2EEncryptionManager.getInstance(ctx).encrypt(envelopeJson(p, null), newPartnerUid);
            posterUsed = null;
            if (enc == null) throw new FwdException("No secure session with recipient yet");
        }
        r.mediaKeyEnc = enc;
        r.inlineThumbB64 = posterUsed;
        return r;
    }

    private static String envelopeJson(Prepared p, String poster) throws org.json.JSONException {
        if (p.posterOnly) {
            return MediaE2ECrypto.buildKeyEnvelopeJsonInlineJpeg(p.masterKey, p.blurHash, poster);
        }
        if (poster != null) {
            return MediaE2ECrypto.buildKeyEnvelopeJsonInlineJpeg(p.masterKey, p.blurHash, poster, p.fullDigest);
        }
        return MediaE2ECrypto.buildKeyEnvelopeJson(p.masterKey, p.blurHash, p.fullDigest, (byte[]) null);
    }

    // ── helpers ─────────────────────────────────────────────────────────

    private static String folderFor(Source s) {
        if (s.uploadFolder != null && !s.uploadFolder.isEmpty()) return s.uploadFolder;
        if ("audio".equals(s.type)) return "callx/e2e_audio";
        if ("video".equals(s.type)) return "callx/videos/note";
        if ("file".equals(s.type)) return "callx/e2e_file";
        return "callx/e2e_image";
    }

    /** Same "bin extension is blocked by Cloudinary" fix as ChatMediaController — hint a real extension. */
    private static String hintFor(Source s) {
        if ("audio".equals(s.type)) return "fwd_audio.m4a";
        if ("video".equals(s.type)) return "fwd_video.mp4";
        if ("file".equals(s.type)) return "fwd_file.tmp";
        return "fwd_image.webp";
    }

    private static Uri localUriOf(String pathOrUri) {
        Uri u = Uri.parse(pathOrUri);
        return u.getScheme() == null ? Uri.fromFile(new File(pathOrUri)) : u;
    }

    private static InputStream openLocal(Context ctx, String pathOrUri) throws IOException {
        Uri u = Uri.parse(pathOrUri);
        InputStream in = u.getScheme() == null
                ? new FileInputStream(pathOrUri)
                : ctx.getContentResolver().openInputStream(u);
        if (in == null) throw new IOException("Cannot open local media");
        return new BufferedInputStream(in, BUF);
    }

    /** Decodes a Base64 JPEG, then builds the tiny (<=1.4 KB) E2E poster from it. Null on any failure. */
    private static String tinyPosterFromB64(Context ctx, String b64) {
        if (b64 == null || b64.isEmpty()) return null;
        File tmp = null;
        try {
            tmp = File.createTempFile("fwd_poster", ".jpg", ctx.getCacheDir());
            try (FileOutputStream out = new FileOutputStream(tmp)) { out.write(Base64.decode(b64, Base64.DEFAULT)); }
            return VideoInlineThumb.buildTinyE2eJpegB64(tmp);
        } catch (Exception e) {
            return null;
        } finally {
            if (tmp != null) tmp.delete();
        }
    }

    /**
     * Blocks the calling (worker) thread until MediaCache has the DECRYPTED file for {@code url} and returns
     * that cache file directly — no copy. Cache hit = instant. Caller must treat the file as read-only.
     */
    private static File downloadDecrypted(Context ctx, String url, byte[] key, byte[] digest) {
        if (url == null || url.isEmpty() || key == null) return null;
        final File[] out = new File[1];
        final CountDownLatch latch = new CountDownLatch(1);
        MediaCache.get(ctx, url, key, digest, new MediaCache.Callback() {
            @Override public void onReady(File file) { out[0] = file; latch.countDown(); }
            @Override public void onError(String reason) { latch.countDown(); }
        });
        try {
            if (!latch.await(DOWNLOAD_TIMEOUT_MS, TimeUnit.MILLISECONDS)) return null;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return null;
        }
        return out[0];
    }

    private static void postResult(ResultCallback cb, Result r, String error) {
        android.os.Handler main = new android.os.Handler(android.os.Looper.getMainLooper());
        main.post(() -> {
            if (cb == null) return;
            if (error != null) cb.onError(error);
            else cb.onSuccess(r);
        });
    }
}
