package com.callx.app.activities;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.media.MediaMetadataRetriever;
import android.net.Uri;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;

import com.callx.app.db.entity.MessageEntity;
import com.callx.app.models.Message;
import com.callx.app.models.User;
import com.callx.app.sync.OfflineOutbox;
import com.callx.app.sync.OutboxAudioE2E;
import com.callx.app.utils.ChatPrivacyManager;
import com.callx.app.utils.E2EEncryptionManager;
import com.callx.app.utils.FileUtils;
import com.callx.app.utils.FirebaseUtils;
import com.callx.app.utils.ImageCompressor;
import com.callx.app.utils.MessageEntityMapper;
import com.callx.app.utils.ThumbHash;
import com.google.android.gms.tasks.Task;
import com.google.android.gms.tasks.Tasks;
import com.google.firebase.database.DataSnapshot;

import java.io.File;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/**
 * v1701: share to 2+ one-to-one chats without opening any chat screen. Each file is encrypted once (and
 * uploaded once by OutboxSyncWorker); only the key is wrapped again for every chat. Nothing is written
 * unless every chat and file could be prepared, so the caller can safely fall back to the chat screens.
 */
final class HeadlessShare {
    private static final String TAG = "ShareTiming";

    /** @param queuedFiles how many files (from the start of the list) are safely queued. */
    interface Done { void onDone(int queuedFiles); }

    private static final long CHECK_TTL_MS = 60_000;
    private static final java.util.Map<String, Check> CHECKS = new java.util.concurrent.ConcurrentHashMap<>();

    private static final class Check {
        final long at = android.os.SystemClock.elapsedRealtime();
        final List<Task<DataSnapshot>> blocks = new ArrayList<>();
        final CountDownLatch session = new CountDownLatch(1);
        volatile boolean sessionOk;
    }

    /** Block and E2E session checks for one chat. Started when it is selected, reused on Send. */
    static Check prefetch(Context context, String uid) {
        final String me = FirebaseUtils.getCurrentUid();
        final String key = me + "|" + uid;
        Check c = CHECKS.get(key);
        if (c != null && android.os.SystemClock.elapsedRealtime() - c.at < CHECK_TTL_MS) return c;
        final Check fresh = new Check();
        fresh.blocks.add(FirebaseUtils.getBlocksRef(me).child(uid).get());
        fresh.blocks.add(FirebaseUtils.db().getReference("permaBlocked").child(me).child(uid).get());
        fresh.blocks.add(FirebaseUtils.db().getReference("permaBlocked").child(uid).child(me).get());
        E2EEncryptionManager.getInstance(context.getApplicationContext()).ensureSession(me, uid, ok -> {
            fresh.sessionOk = ok;
            fresh.session.countDown();
        });
        CHECKS.put(key, fresh);
        return fresh;
    }

    private HeadlessShare() {}

    /** Main thread. Only the 1:1 chats go headless; selected groups still use their chat screen. */
    static boolean eligible(Context ctx, int userCount, List<String> uris, String caption) {
        if (userCount < 2 || uris == null || uris.isEmpty()) return false;
        for (int i = 0; i < uris.size(); i++) {
            String mime = mime(ctx, Uri.parse(uris.get(i)));
            // A caption is only attached to a first photo or video; otherwise it is a separate text message.
            if (i == 0 && !caption.isEmpty() && !isPhoto(mime) && !mime.startsWith("video/")) return false;
        }
        return true;
    }

    static void send(Context context, List<User> users, List<String> uris, String caption, Done done) {
        final Context app = context.getApplicationContext();
        final List<User> targets = new ArrayList<>(users);
        final List<String> files = new ArrayList<>(uris);
        new Thread(() -> {
            final int[] queued = {0};
            try {
                queue(app, targets, files, caption, queued);
            } catch (Exception e) {
                Log.w(TAG, "headless share failed, using chat screens", e);
            }
            final int result = queued[0];
            new Handler(Looper.getMainLooper()).post(() -> done.onDone(result));
        }, "share-headless").start();
    }

    private static void queue(Context app, List<User> users, List<String> uris, String caption, int[] queued)
            throws Exception {
        final long t0 = android.os.SystemClock.elapsedRealtime();
        final String me = FirebaseUtils.getCurrentUid();
        if (me == null || me.isEmpty() || !allChecksPass(app, users)) return;

        final String myName = FirebaseUtils.getCurrentName();
        final E2EEncryptionManager e2e = E2EEncryptionManager.getInstance(app);
        final long now = System.currentTimeMillis();
        for (int f = 0; f < uris.size(); f++) {
            final List<File> temps = new ArrayList<>();
            final String sealedId = "share_" + UUID.randomUUID();
            boolean written = false;
            try {
                final Uri uri = Uri.parse(uris.get(f));
                final String mime = mime(app, uri);
                final boolean video = mime.startsWith("video/");
                final String type = isPhoto(mime) ? "image" : video ? "video"
                        : mime.startsWith("audio/") ? "audio" : "file";
                final String name = "image".equals(type) || video ? null : FileUtils.fileName(app, uri);
                final long size = FileUtils.fileSize(app, uri);
                final long duration = "audio".equals(type) ? durationMs(app, uri) : 0;

                Uri plain = uri;
                String thumbHash = null;
                int width = 0, height = 0;
                if ("image".equals(type)) {
                    ImageCompressor.Result c = ImageCompressor.compressSync(app, uri, false);
                    plain = Uri.fromFile(c.fullFile);
                    width = c.fullWidth;
                    height = c.fullHeight;
                    temps.add(c.fullFile);
                    if (c.thumbFile != null) {
                        temps.add(c.thumbFile);
                        Bitmap thumb = BitmapFactory.decodeFile(c.thumbFile.getAbsolutePath());
                        if (thumb != null) {
                            thumbHash = ThumbHash.encode(thumb);
                            thumb.recycle();
                        }
                    }
                }

                if (video) {
                    final int[] box = videoSize(app, uri);
                    width = box[0];
                    height = box[1];
                }

                OutboxAudioE2E.Prepared sealed = null;
                final List<MessageEntity> group = new ArrayList<>();
                for (User u : users) {
                    String keyEnc = null;   // video: the worker seals the poster after compressing
                    if (video) {
                        // nothing to encrypt here
                    } else if (sealed == null) {
                        sealed = OutboxAudioE2E.prepare(app, sealedId, plain, u.uid, thumbHash);
                        keyEnc = sealed.keyEnc;
                    } else {
                        keyEnc = e2e.encrypt(sealed.envelopeJson, u.uid);
                    }
                    final String chatId = FirebaseUtils.getChatId(me, u.uid);
                    final String id = FirebaseUtils.getMessagesRef(chatId).push().getKey();
                    if (id == null) return;

                    Message m = new Message();
                    m.id = id;
                    m.messageId = id;
                    m.senderId = me;
                    m.senderName = myName;
                    m.timestamp = now + f;
                    m.status = "uploading";
                    m.type = type;
                    m.fileName = name;
                    if (size > 0) m.fileSize = size;
                    if (duration > 0) m.duration = duration;
                    if (width > 0 && height > 0) {
                        m.mediaWidth = width;
                        m.mediaHeight = height;
                    }
                    if (f == 0 && !caption.isEmpty()) {
                        m.caption = caption;
                        m.text = caption;
                    }
                    m.mediaKeyEnc = keyEnc;
                    m.mediaLocalPath = uri.toString();
                    m.mediaResourceType = "image".equals(type) ? "image" : video ? "video" : "raw";
                    final long disappear = new ChatPrivacyManager(app, chatId, false).getDisappearingMs();
                    if (disappear > 0) m.expiresAt = m.timestamp + disappear;

                    MessageEntity e = MessageEntityMapper.fromModel(m, chatId);
                    e.status = "uploading";
                    e.isGroup = false;
                    group.add(e);
                }
                final org.json.JSONArray ids = new org.json.JSONArray();
                for (MessageEntity e : group) ids.put(e.id);
                final String payload = new org.json.JSONObject()
                        .put(video ? "shareVideo" : "shareEnc", sealedId).put("ids", ids).toString();
                final List<String> payloads = new ArrayList<>();
                for (int i = 0; i < group.size(); i++) payloads.add(payload);
                // v1702: this file starts uploading while the next one is prepared.
                OfflineOutbox.enqueueSharedUploads(app, group, payloads);
                written = true;
                queued[0] = f + 1;
            } finally {
                if (!written) OutboxAudioE2E.delete(app, sealedId);
                // On failure the compressed files stay: the chat screens may still pick them up.
                else for (File t : temps) t.delete();
            }
        }
        Log.i(TAG, "headless queued " + uris.size() + " file(s)="
                + (android.os.SystemClock.elapsedRealtime() - t0) + "ms");
    }

    /** false = blocked (either way), no session, or not checkable: the chat screen decides. */
    private static boolean allChecksPass(Context app, List<User> users) throws Exception {
        final List<Check> checks = new ArrayList<>();
        for (User u : users) checks.add(prefetch(app, u.uid));
        final long deadline = android.os.SystemClock.elapsedRealtime() + 8000;
        boolean pass = false;
        try {
            for (Check c : checks) {
                Tasks.await(Tasks.whenAll(c.blocks), 4, TimeUnit.SECONDS);
                for (Task<DataSnapshot> t : c.blocks) {
                    if (Boolean.TRUE.equals(t.getResult().getValue(Boolean.class))) return false;
                }
                long left = Math.max(0, deadline - android.os.SystemClock.elapsedRealtime());
                if (!c.session.await(left, TimeUnit.MILLISECONDS) || !c.sessionOk) return false;
            }
            pass = true;
            return true;
        } finally {
            if (!pass) CHECKS.clear();   // check again next time
        }
    }

    private static boolean isPhoto(String mime) {
        return mime.startsWith("image/") && !"image/gif".equals(mime);
    }

    private static String mime(Context ctx, Uri u) {
        String type = ctx.getContentResolver().getType(u);
        return type != null ? type : "application/octet-stream";
    }

    /** Upright width and height, {0, 0} if unknown. */
    private static int[] videoSize(Context app, Uri uri) {
        MediaMetadataRetriever r = new MediaMetadataRetriever();
        try {
            r.setDataSource(app, uri);
            int w = Integer.parseInt(r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH));
            int h = Integer.parseInt(r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT));
            String turn = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION);
            return "90".equals(turn) || "270".equals(turn) ? new int[]{h, w} : new int[]{w, h};
        } catch (Exception e) {
            return new int[]{0, 0};
        } finally {
            try { r.release(); } catch (Exception ignored) { }
        }
    }

    private static long durationMs(Context app, Uri uri) {
        MediaMetadataRetriever r = new MediaMetadataRetriever();
        try {
            r.setDataSource(app, uri);
            String d = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION);
            return d != null ? Long.parseLong(d) : 0;
        } catch (Exception e) {
            return 0;
        } finally {
            try { r.release(); } catch (Exception ignored) { }
        }
    }
}
