package com.callx.app.sync;

import android.content.Context;
import android.net.Uri;
import android.util.Log;

import androidx.annotation.Nullable;

import com.callx.app.utils.E2EEncryptionManager;
import com.callx.app.utils.MediaE2ECrypto;

import java.io.File;
import java.io.InputStream;

/**
 * v1248: E2E for 1:1 voice / audio that goes through the OFFLINE outbox.
 *
 * Before: the online path ({@code ChatMediaController#startAudioUpload}) encrypted the clip (AES-256-GCM chunks +
 * ratchet-wrapped key envelope in {@code Message#mediaKeyEnc}), but a note queued while offline was handed to
 * {@code OutboxSyncWorker} as a bare local path and uploaded as PLAINTEXT.
 *
 * Now both paths share this class:
 *  - {@link #prepare} encrypts in ONE pass (ciphertext + SHA-256 are produced while writing - no second read of the
 *    .enc file) into a DURABLE file under {@code filesDir/outbox_enc/<messageId>.enc}. It must survive process death
 *    (the old temp copy lived in cacheDir, which the OS may purge), because the AES key only exists inside the
 *    ratchet envelope - the sender can never decrypt its own envelope, so a lost ciphertext file can't be rebuilt
 *    under the same key; it has to be re-prepared with a fresh key.
 *  - The ratchet envelope is created at TAP time (queue time), on the same thread/order as the send, exactly like
 *    offline text ({@code wireText}) - so ratchet counters follow message order.
 *  - The worker only encrypts by itself as a fallback (op queued by an older build, or the .enc file is gone).
 *
 * Thread: everything here does file IO + crypto - call off the main thread.
 */
public final class OutboxAudioE2E {

    private static final String TAG = "OutboxAudioE2E";
    private static final String DIR = "outbox_enc";
    private static final long ORPHAN_MAX_AGE_MS = 7L * 24 * 60 * 60 * 1000;

    private OutboxAudioE2E() {}

    /** Result of {@link #prepare}: upload {@link #encFile}, put {@link #keyEnc} into Message#mediaKeyEnc. */
    public static final class Prepared {
        public final File encFile;
        public final String keyEnc;
        /** Un-wrapped envelope: lets one ciphertext upload be re-wrapped for another chat partner. */
        public final String envelopeJson;
        Prepared(File encFile, String keyEnc, String envelopeJson) {
            this.encFile = encFile; this.keyEnc = keyEnc; this.envelopeJson = envelopeJson;
        }
    }

    /** Thrown by {@link #prepare} when the partner has no E2E session yet (caller may fall back to plaintext, like text does). */
    public static final class NoSessionException extends Exception {
        NoSessionException(String m) { super(m); }
    }

    public static File encFile(Context ctx, String messageId) {
        return new File(dir(ctx), safe(messageId) + ".enc");
    }

    public static void delete(Context ctx, @Nullable String messageId) {
        if (messageId == null) return;
        try { //noinspection ResultOfMethodCallIgnored
            encFile(ctx, messageId).delete();
        } catch (Exception ignored) {}
    }

    /**
     * Encrypts {@code plain} for {@code partnerUid} into the durable enc file (overwriting a stale one) and returns the
     * file + ratchet envelope. Single pass: ciphertext and its SHA-256 are produced together.
     *
     * @throws NoSessionException the partner has no E2E session (nothing was written)
     * @throws Exception          IO / crypto failure (partial output is deleted)
     */
    public static Prepared prepare(Context ctx, String messageId, Uri plain, String partnerUid) throws Exception {
        return prepare(ctx, messageId, plain, partnerUid, null);
    }

    /** @param thumbHash optional photo placeholder carried inside the envelope. */
    public static Prepared prepare(Context ctx, String messageId, Uri plain, String partnerUid,
                                   @Nullable String thumbHash) throws Exception {
        final Context app = ctx.getApplicationContext();
        final File out = encFile(app, messageId);
        final byte[] masterKey = MediaE2ECrypto.generateKey();
        final byte[] subKey = MediaE2ECrypto.deriveKey(masterKey, MediaE2ECrypto.PURPOSE_FULL);
        final byte[] digest;
        try (InputStream in = new java.io.BufferedInputStream(
                app.getContentResolver().openInputStream(plain), MediaE2ECrypto.CHUNK_SIZE)) {
            digest = MediaE2ECrypto.encryptStreamToFileWithDigest(in, out, subKey);
        } catch (Exception e) {
            //noinspection ResultOfMethodCallIgnored
            out.delete();
            throw e;
        }
        final String envelopeJson = MediaE2ECrypto.buildKeyEnvelopeJson(masterKey, thumbHash, digest, null);
        final String keyEnc;
        try {
            keyEnc = E2EEncryptionManager.getInstance(app).encrypt(envelopeJson, partnerUid);
        } catch (IllegalStateException noSession) {
            //noinspection ResultOfMethodCallIgnored
            out.delete();
            throw new NoSessionException(noSession.getMessage());
        } catch (Exception e) {
            //noinspection ResultOfMethodCallIgnored
            out.delete();
            throw e;
        }
        return new Prepared(out, keyEnc, envelopeJson);
    }

    /**
     * 1:1 partner uid from the sender uid + deterministic chat id ({@code FirebaseUtils#getChatId}: sorted
     * "uidA_uidB"). Done by prefix/suffix instead of split("_") so uids containing '_' still work.
     * Null when it can't be derived (then the caller must not guess).
     */
    @Nullable
    public static String partnerFromChatId(@Nullable String chatId, @Nullable String selfUid) {
        if (chatId == null || selfUid == null || selfUid.isEmpty()) return null;
        if (chatId.startsWith(selfUid + "_")) {
            String p = chatId.substring(selfUid.length() + 1);
            return p.isEmpty() ? null : p;
        }
        if (chatId.endsWith("_" + selfUid)) {
            String p = chatId.substring(0, chatId.length() - selfUid.length() - 1);
            return p.isEmpty() ? null : p;
        }
        return null;
    }

    /** Best-effort sweep of enc files nobody will ever upload (cancelled / abandoned long ago). Cheap; call from the worker. */
    public static void sweepOrphans(Context ctx) {
        try {
            File[] files = dir(ctx).listFiles();
            if (files == null) return;
            final long cutoff = System.currentTimeMillis() - ORPHAN_MAX_AGE_MS;
            for (File f : files) {
                if (f.lastModified() < cutoff && !f.delete()) Log.w(TAG, "orphan not deleted: " + f.getName());
            }
        } catch (Exception ignored) {}
    }

    private static File dir(Context ctx) {
        File d = new File(ctx.getApplicationContext().getFilesDir(), DIR);
        if (!d.isDirectory()) //noinspection ResultOfMethodCallIgnored
            d.mkdirs();
        return d;
    }

    /** Firebase push keys are already filename-safe; this only guards against a path separator sneaking in. */
    private static String safe(String id) {
        return id == null ? "null" : id.replace('/', '_').replace('\\', '_');
    }
}
