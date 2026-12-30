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
import com.callx.app.models.Group;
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
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

/**
 * v1701: share to 2+ chats without opening any chat screen. 1:1: each file is encrypted once (and uploaded
 * once by OutboxSyncWorker); only the key is wrapped again for every chat. v1706 groups: not E2E for media,
 * one upload reused by all. Whatever cannot be prepared here is handed back for the chat screens.
 */
final class HeadlessShare {
    private static final String TAG = "ShareTiming";

    /**
     * @param queuedFiles how many files (from the start of the list) are safely queued for the 1:1 chats.
     * @param groupsLeft  groups that got nothing and still need their chat screen.
     */
    interface Done { void onDone(int queuedFiles, List<Group> groupsLeft); }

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

    /** Main thread. */
    static boolean eligible(Context ctx, int chatCount, List<String> uris, String caption) {
        if (chatCount < 2 || uris == null || uris.isEmpty()) return false;
        for (int i = 0; i < uris.size(); i++) {
            String mime = mime(ctx, Uri.parse(uris.get(i)));
            // A caption is only attached to a first photo or video; otherwise it is a separate text message.
            if (i == 0 && !caption.isEmpty() && !isPhoto(mime) && !mime.startsWith("video/")) return false;
        }
        return true;
    }

    static void send(Context context, List<User> users, List<Group> groups, List<String> uris, String caption,
                     Done done) {
        final Context app = context.getApplicationContext();
        final List<User> targets = new ArrayList<>(users);
        final List<String> files = new ArrayList<>(uris);
        final List<Group> groupsLeft = new ArrayList<>(groups);
        new Thread(() -> {
            final int[] queued = {0};
            // v1708: contacts + groups: each photo is compressed once, the URI tag shares the output.
            final String photoJob = targets.isEmpty() || groupsLeft.isEmpty() ? null
                    : UUID.randomUUID().toString();
            // v1708: groups queue beside the contacts, their uploads do not wait for the 1:1 preparation.
            Thread groupThread = null;
            if (!groupsLeft.isEmpty()) {
                groupThread = new Thread(() -> {
                    try {
                        queueGroups(app, groupsLeft, files, caption, photoJob);
                    } catch (Exception e) {
                        Log.w(TAG, "headless group share failed, using chat screens", e);
                    }
                }, "share-groups");
                groupThread.start();
            }
            try {
                if (targets.isEmpty()) queued[0] = files.size();
                else queue(app, targets, files, caption, queued, photoJob);
            } catch (Exception e) {
                Log.w(TAG, "headless share failed, using chat screens", e);
            }
            if (groupThread != null) {
                try {
                    groupThread.join();   // groupsLeft is read after this
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
            final int result = queued[0];
            new Handler(Looper.getMainLooper()).post(() -> done.onDone(result, groupsLeft));
        }, "share-headless").start();
    }

    private static Uri tagged(Uri uri, String photoJob) {
        return photoJob == null ? uri : uri.buildUpon()
                .appendQueryParameter("share", photoJob)
                .appendQueryParameter("of", "2")   // 1:1 copy + one group upload
                .build();
    }

    private static void queue(Context app, List<User> users, List<String> uris, String caption, int[] queued,
                              String photoJob) throws Exception {
        final long t0 = android.os.SystemClock.elapsedRealtime();
        final String me = FirebaseUtils.getCurrentUid();
        if (me == null || me.isEmpty() || !allChecksPass(app, users)) return;

        final String myName = FirebaseUtils.getCurrentName();
        final E2EEncryptionManager e2e = E2EEncryptionManager.getInstance(app);
        final long now = System.currentTimeMillis();
        // v1707: photos compress side by side; sealing and queueing stay in pick order.
        final ExecutorService prep = Executors.newFixedThreadPool(
                Runtime.getRuntime().availableProcessors() >= 6 ? 3 : 2);
        try {
        final Map<Integer, Future<ImageCompressor.Result>> photos = new java.util.HashMap<>();
        for (int f = 0; f < uris.size(); f++) {
            final Uri uri = Uri.parse(uris.get(f));
            if (isPhoto(mime(app, uri))) {
                final Uri source = tagged(uri, photoJob);
                photos.put(f, prep.submit(() -> ImageCompressor.compressSync(app, source, false)));
            }
        }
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
                    ImageCompressor.Result c = photos.get(f).get();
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
        } finally {
            prep.shutdown();   // not shutdownNow: a running compress finishes and leaves a whole file
        }
        Log.i(TAG, "headless queued " + uris.size() + " file(s)="
                + (android.os.SystemClock.elapsedRealtime() - t0) + "ms");
    }

    /** Removes from {@code groups} every group that was queued. All queued rows are written in one go. */
    private static void queueGroups(Context app, List<Group> groups, List<String> uris, String caption,
                                    String photoJob) throws Exception {
        final String me = FirebaseUtils.getCurrentUid();
        if (me == null || me.isEmpty()) return;
        final List<Group> open = new ArrayList<>();
        for (Group g : groups) prefetchGroup(g.id);   // all reads in flight before the first wait
        for (Group g : groups) if (mayPost(g.id)) open.add(g);
        if (open.isEmpty()) return;

        // Same split as the chat screen: 2+ photos/videos are one album, the rest one message each.
        final List<String> visuals = new ArrayList<>();
        final List<String> others = new ArrayList<>();
        for (String s : uris) {
            String mime = mime(app, Uri.parse(s));
            (mime.startsWith("video/") || isPhoto(mime) ? visuals : others).add(s);
        }
        final List<String> singles = new ArrayList<>();
        if (visuals.size() == 1) singles.add(visuals.get(0));
        singles.addAll(others);
        final boolean album = visuals.size() > 1;

        final String myName = FirebaseUtils.getCurrentName();
        final long now = System.currentTimeMillis();
        final List<MessageEntity> rows = new ArrayList<>();
        final List<String> payloads = new ArrayList<>();
        final int count = singles.size() + (album ? 1 : 0);
        for (int f = 0; f < count; f++) {
            final boolean isAlbum = album && f == 0;
            final Uri uri = Uri.parse(isAlbum ? visuals.get(0) : singles.get(album ? f - 1 : f));
            final String mime = mime(app, uri);
            final String type = isAlbum ? "multi_media" : isPhoto(mime) ? "image"
                    : mime.startsWith("video/") ? "video" : mime.startsWith("audio/") ? "audio" : "file";
            final long size = isAlbum ? 0 : FileUtils.fileSize(app, uri);
            final String name = "audio".equals(type) || "file".equals(type) ? FileUtils.fileName(app, uri) : null;
            final long duration = "audio".equals(type) ? durationMs(app, uri) : 0;
            final int[] box = "video".equals(type) ? videoSize(app, uri) : new int[]{0, 0};

            final List<MessageEntity> copies = new ArrayList<>();
            for (Group g : open) {
                final String id = FirebaseUtils.getGroupMessagesRef(g.id).push().getKey();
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
                if (box[0] > 0 && box[1] > 0) {
                    m.mediaWidth = box[0];
                    m.mediaHeight = box[1];
                }
                if (f == 0 && !caption.isEmpty()) {
                    m.caption = caption;
                    m.text = caption;
                }
                m.mediaLocalPath = isPhoto(mime) ? tagged(uri, photoJob).toString() : uri.toString();
                if (isAlbum) {
                    final List<java.util.Map<String, Object>> cells = new ArrayList<>();
                    for (String s : visuals) {
                        java.util.Map<String, Object> cell = new java.util.LinkedHashMap<>();
                        final boolean video = mime(app, Uri.parse(s)).startsWith("video/");
                        cell.put("mediaType", video ? "video" : "image");
                        cell.put("url", "");
                        cell.put("localPath", video ? s : tagged(Uri.parse(s), photoJob).toString());
                        cell.put("thumbUrl", s);
                        cell.put("uploading", true);
                        cells.add(cell);
                    }
                    m.mediaItems = cells;
                } else {
                    m.mediaResourceType = "image".equals(type) || "video".equals(type) ? type : "raw";
                }
                final long disappear = new ChatPrivacyManager(app, g.id, true).getDisappearingMs();
                if (disappear > 0) m.expiresAt = m.timestamp + disappear;

                MessageEntity e = MessageEntityMapper.fromModel(m, g.id);
                e.status = "uploading";
                e.isGroup = true;
                copies.add(e);
            }
            final org.json.JSONArray ids = new org.json.JSONArray();
            for (MessageEntity e : copies) ids.put(e.id);
            final String payload = new org.json.JSONObject()
                    .put("shareRaw", "share_" + UUID.randomUUID()).put("ids", ids).toString();
            for (MessageEntity e : copies) {
                rows.add(e);
                payloads.add(payload);
            }
        }
        OfflineOutbox.enqueueSharedUploads(app, rows, payloads);
        groups.removeAll(open);
    }

    private static final Map<String, GroupCheck> GROUP_CHECKS = new java.util.concurrent.ConcurrentHashMap<>();

    private static final class GroupCheck {
        final long at = android.os.SystemClock.elapsedRealtime();
        Task<DataSnapshot> member, settings;
    }

    /** Membership and posting rules for one group. Started when it is selected, reused on Send. */
    static GroupCheck prefetchGroup(String groupId) {
        final String me = FirebaseUtils.getCurrentUid();
        final String key = me + "|" + groupId;
        GroupCheck c = GROUP_CHECKS.get(key);
        if (c != null && android.os.SystemClock.elapsedRealtime() - c.at < CHECK_TTL_MS) return c;
        c = new GroupCheck();
        c.member = FirebaseUtils.getGroupsRef().child(groupId).child("members").child(me).get();
        c.settings = FirebaseUtils.getGroupsRef().child(groupId).child("groupSettings").get();
        GROUP_CHECKS.put(key, c);
        return c;
    }

    /** false = not a member, restricted (admins only / slow mode) or not checkable: the chat screen decides. */
    private static boolean mayPost(String groupId) {
        try {
            final GroupCheck c = prefetchGroup(groupId);
            Tasks.await(Tasks.whenAll(c.member, c.settings), 4, TimeUnit.SECONDS);
            final DataSnapshot s = c.settings.getResult();
            final Long slow = s.child("slowModeSecs").getValue(Long.class);
            final boolean ok = c.member.getResult().exists()
                    && !"admins".equals(s.child("sendPermission").getValue(String.class))
                    && (slow == null || slow == 0);
            if (!ok) GROUP_CHECKS.clear();   // check again next time
            return ok;
        } catch (Exception e) {
            Log.w(TAG, "group check failed", e);
            GROUP_CHECKS.clear();
            return false;
        }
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
