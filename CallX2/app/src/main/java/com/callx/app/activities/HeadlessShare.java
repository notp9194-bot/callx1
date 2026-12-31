package com.callx.app.activities;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.media.MediaMetadataRetriever;
import android.net.Uri;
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
import java.util.Set;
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

    /** Saves progress so a resumed job does not queue a file twice. */
    interface Progress { void queued(String uri); }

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
        // Not permaBlocked/<uid>/<me>: the rules let only its owner read it, so that read always fails.
        E2EEncryptionManager.getInstance(context.getApplicationContext()).ensureSession(me, uid, ok -> {
            fresh.sessionOk = ok;
            fresh.session.countDown();
        });
        CHECKS.put(key, fresh);
        return fresh;
    }

    private static final java.util.Set<String> TOLD = java.util.concurrent.ConcurrentHashMap.newKeySet();

    private HeadlessShare() {}

    /** 2+ chats never open chat screens, whatever is shared. */
    static boolean eligible(int chatCount) {
        return chatCount >= 2;
    }

    /**
     * One attempt at a share job. Blocking, background thread.
     * @return true when nothing is left to do; false = some chats could not be checked, try again later.
     */
    static boolean run(Context app, ShareJobs.Job job) {
        final String me = FirebaseUtils.getCurrentUid();
        if (me == null || !me.equals(job.me)) return false;
        for (User u : job.users) prefetch(app, u.uid);     // all reads in flight before the first wait
        for (Group g : job.groups) prefetchGroup(g.id);
        // One contact: bubbles go into the open chat now; the checks run behind them.
        final Thread bubbles = job.users.size() == 1 && job.groups.isEmpty() && job.hasFiles
                ? showBubbles(app, job) : null;

        final boolean oneContact = job.users.size() == 1 && job.groups.isEmpty();
        final List<User> users = new ArrayList<>();
        final List<User> laterUsers = new ArrayList<>();
        final long deadline = android.os.SystemClock.elapsedRealtime() + 8000;
        for (User u : job.users) {
            final String problem = userProblem(app, me, u.uid, deadline);
            if (problem == null) {
                users.add(u);
            } else {
                Log.w(TAG, "share check, user " + u.uid + ": " + problem);
                if ("blocked".equals(problem)) {
                    com.callx.app.utils.ShareRowState.failed(me, u.uid);
                    join(bubbles);
                    failBubbles(app, job);
                }
                else laterUsers.add(u);
                // Say why the bubble is waiting or failed.
                if (oneContact && TOLD.add(u.uid + "|" + job.at)) ShareJobs.toast(app, "blocked".equals(problem)
                        ? "Bheja nahi gaya: chat blocked hai"
                        : "Abhi nahi bheja ja saka, thodi der me dobara try hoga");
            }
        }
        final List<Group> groups = new ArrayList<>();
        final List<Group> laterGroups = new ArrayList<>();
        for (Group g : job.groups) {
            final Boolean may = mayPost(app, g.id, job.at);
            if (may == null) laterGroups.add(g);
            else if (may) groups.add(g);
            else com.callx.app.utils.PendingGroupShares.failed(app, g.id);
        }
        if (users.isEmpty() && groups.isEmpty()) {
            join(bubbles);
            if (!job.awaitFiles(app)) return ShareJobs.giveUp(app, job);   // keep the copy for the retry
            job.users.retainAll(laterUsers);
            job.groups.retainAll(laterGroups);
            return laterUsers.isEmpty() && laterGroups.isEmpty();
        }
        Log.i(TAG, "send->checks done=" + (System.currentTimeMillis() - job.at) + "ms");
        // Chats that could not be checked get their own job, so progress below stays per batch.
        if (!laterUsers.isEmpty() || !laterGroups.isEmpty()) {
            if (!job.awaitFiles(app)) return ShareJobs.giveUp(app, job);
            ShareJobs.split(app, job, laterUsers, laterGroups);
        }
        job.users.retainAll(users);
        job.groups.retainAll(groups);
        job.save(app);

        // Fixed before the copy ends: files sit after the text whether or not it becomes a caption.
        final long filesAt = job.at + (job.text.isEmpty() ? 0 : 1);
        if (job.files == null && job.hasFiles) queueAsCopied(app, job, users, filesAt, bubbles);
        final boolean copied = job.awaitFiles(app);
        join(bubbles);   // every bubble is written before its real row replaces it
        if (!copied) return ShareJobs.giveUp(app, job);
        final List<String> files = job.files != null ? job.files : new ArrayList<>();
        // A caption rides on a first photo/video; otherwise the text is its own message, sent first.
        final boolean separateText = !job.text.isEmpty() && (files.isEmpty() || !canCaption(app, files.get(0)));
        final String caption = separateText ? "" : job.text;
        try {
            if (separateText && !job.textDone) {
                queueText(app, me, users, groups, job.text, job.at);
                job.textDone = true;
                job.save(app);
            }
            if (!files.isEmpty()) {
                // v1708: contacts + groups: each photo is compressed once, the URI tag shares the output.
                final String photoJob = users.isEmpty() || groups.isEmpty() ? null : UUID.randomUUID().toString();
                final Exception[] groupProblem = {null};
                Thread groupThread = null;
                if (!groups.isEmpty() && !job.groupsDone) {
                    groupThread = new Thread(() -> {
                        try {
                            queueGroups(app, groups, files, caption, photoJob, filesAt);
                            job.groupsDone = true;
                        } catch (Exception e) {
                            groupProblem[0] = e;
                        }
                    }, "share-groups");
                    groupThread.start();
                }
                try {
                    if (!users.isEmpty()) {
                        queue(app, users, files, caption, photoJob, filesAt, job.ids, job.sent, uri -> {
                            job.sent.add(uri);
                            job.save(app);
                        });
                    }
                } finally {
                    if (groupThread != null) groupThread.join();
                }
                if (groupProblem[0] != null) throw groupProblem[0];
            }
        } catch (Exception e) {
            Log.w(TAG, "share not queued, will retry", e);
            return false;
        }
        return true;
    }

    /**
     * Contacts get each photo / file as soon as its own copy ends, so one big video holds nothing back.
     * Videos start uploading here and are queued afterwards. Groups wait: their album needs every file.
     */
    private static void queueAsCopied(Context app, ShareJobs.Job job, List<User> users, long filesAt,
                                      Thread bubbles) {
        if (job.copy == null || job.arrivals == null) return;
        int videos = 0;
        try {
            // With bubbles, arrivals come through their thread, so wait for it rather than for the copy.
            while ((bubbles != null ? bubbles.isAlive() : !job.copy.isDone()) || !job.arrivals.isEmpty()) {
                final String s = job.arrivals.poll(100, TimeUnit.MILLISECONDS);
                if (s == null) continue;
                if (mime(app, Uri.parse(s)).startsWith("video/")) {
                    if (++videos <= 2) com.callx.app.sync.SharedVideoUpload.preUpload(app, s);
                    continue;
                }
                // The first file may carry the caption, which is decided once all copies are in.
                if (users.isEmpty() || job.sent.contains(s) || (!job.text.isEmpty() && position(s, 0) == 0)) continue;
                queue(app, users, java.util.Collections.singletonList(s), "", null, filesAt, job.ids, job.sent, uri -> {
                    job.sent.add(uri);
                    job.save(app);
                });
            }
        } catch (Exception e) {
            Log.w(TAG, "early queue failed, queued after the copy", e);
        }
    }

    /**
     * A bubble per file as soon as its copy exists, before the block / session checks. Files already copied are
     * written here; the rest on a thread as they arrive, then passed on to {@link #queueAsCopied}.
     */
    private static Thread showBubbles(Context app, ShareJobs.Job job) {
        if (job.files != null) {
            for (String s : job.files) showBubble(app, job, s);
            job.save(app);
            return null;
        }
        if (job.copy == null || job.arrivals == null) return null;
        final java.util.concurrent.BlockingQueue<String> in = job.arrivals;
        final java.util.concurrent.BlockingQueue<String> out = new java.util.concurrent.LinkedBlockingQueue<>();
        job.arrivals = out;
        final Thread t = new Thread(() -> {
            try {
                while (!job.copy.isDone() || !in.isEmpty()) {
                    final String s = in.poll(50, TimeUnit.MILLISECONDS);
                    if (s == null) continue;
                    showBubble(app, job, s);
                    job.save(app);
                    out.add(s);
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }, "share-bubbles");
        t.start();
        return t;
    }

    /** Room only, no outbox entry: queue() later replaces this row (same id). */
    private static void showBubble(Context app, ShareJobs.Job job, String s) {
        if (job.sent.contains(s)) return;
        try {
            final User u = job.users.get(0);
            final String chatId = FirebaseUtils.getChatId(job.me, u.uid);
            String id = job.ids.get(s);
            if (id == null) {
                id = FirebaseUtils.getMessagesRef(chatId).push().getKey();
                if (id == null) return;
                job.ids.put(s, id);
            }
            final com.callx.app.db.dao.MessageDao dao =
                    com.callx.app.db.AppDatabase.getInstance(app).messageDao();
            if (dao.getMessageById(id) != null) return;   // a retry: the row is already there

            final Uri uri = Uri.parse(s);
            final String mime = mime(app, uri);
            final boolean video = mime.startsWith("video/");
            final String type = isPhoto(mime) ? "image" : video ? "video"
                    : mime.startsWith("audio/") ? "audio" : "file";
            final int position = position(s, 0);
            final Message m = new Message();
            m.id = id;
            m.messageId = id;
            m.senderId = job.me;
            m.senderName = FirebaseUtils.getCurrentName();
            m.timestamp = job.at + (job.text.isEmpty() ? 0 : 1) + position;
            m.status = "uploading";
            m.type = type;
            if (!"image".equals(type) && !video) m.fileName = FileUtils.fileName(app, uri);
            final long size = FileUtils.fileSize(app, uri);
            if (size > 0) m.fileSize = size;
            if (video) {
                final int[] box = videoSize(app, uri);
                if (box[0] > 0 && box[1] > 0) {
                    m.mediaWidth = box[0];
                    m.mediaHeight = box[1];
                }
            }
            if (position == 0 && !job.text.isEmpty() && (isPhoto(mime) || video)) {
                m.caption = job.text;
                m.text = job.text;
            }
            m.mediaLocalPath = s;
            m.mediaResourceType = "image".equals(type) ? "image" : video ? "video" : "raw";
            final long disappear = new ChatPrivacyManager(app, chatId, false).getDisappearingMs();
            if (disappear > 0) m.expiresAt = m.timestamp + disappear;

            final MessageEntity e = MessageEntityMapper.fromModel(m, chatId);
            e.status = "uploading";
            e.isGroup = false;
            // Without this, opening the chat would mark the row failed as an interrupted upload.
            OfflineOutbox.markForegroundUpload(id);
            dao.insertMessage(e);
            Log.i(TAG, "send->bubble=" + (System.currentTimeMillis() - job.at) + "ms");
        } catch (Exception e) {
            Log.w(TAG, "early bubble failed", e);
        }
    }

    /** The job will never queue these: show tap-to-retry instead of a spinner. */
    static void failBubbles(Context app, ShareJobs.Job job) {
        for (Map.Entry<String, String> e : job.ids.entrySet()) {
            if (job.sent.contains(e.getKey())) continue;
            OfflineOutbox.unmarkForegroundUpload(e.getValue());
            com.callx.app.db.AppDatabase.getInstance(app).messageDao().updateStatus(e.getValue(), "failed");
        }
    }

    private static void join(Thread t) {
        if (t == null) return;
        try {
            t.join();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    /** Pick order of a staged copy: .../shared_in/<job>/<index>/<name>. */
    private static int position(String uri, int fallback) {
        final List<String> path = Uri.parse(uri).getPathSegments();
        try {
            return Integer.parseInt(path.get(path.size() - 2));
        } catch (RuntimeException e) {
            return fallback;
        }
    }

    private static boolean canCaption(Context app, String uri) {
        final String mime = mime(app, Uri.parse(uri));
        return isPhoto(mime) || mime.startsWith("video/");
    }

    private static void queueText(Context app, String me, List<User> users, List<Group> groups, String text,
                                  long now) throws Exception {
        final List<MessageEntity> rows = new ArrayList<>();
        final String myName = FirebaseUtils.getCurrentName();
        final E2EEncryptionManager e2e = E2EEncryptionManager.getInstance(app);
        Exception problem = null;
        for (User u : users) {
            try {
                final String chatId = FirebaseUtils.getChatId(me, u.uid);
                final MessageEntity row = textRow(app, me, myName, chatId,
                        FirebaseUtils.getMessagesRef(chatId).push().getKey(), text, now, false);
                row.wireText = e2e.encrypt(text, u.uid);
                rows.add(row);
            } catch (Exception e) {
                problem = e;
                com.callx.app.utils.ShareRowState.failed(me, u.uid);
            }
        }
        final com.callx.app.utils.GroupE2EManager keys = com.callx.app.utils.GroupE2EManager.getInstance(app);
        for (Group g : groups) {
            try {
                final CountDownLatch ready = new CountDownLatch(1);
                keys.ensureGroupCrypto(g.id, me, rotated -> ready.countDown());
                if (!ready.await(8, TimeUnit.SECONDS)) throw new IllegalStateException("group keys timeout");
                final MessageEntity row = textRow(app, me, myName, g.id,
                        FirebaseUtils.getGroupMessagesRef(g.id).push().getKey(), text, now, true);
                row.wireText = keys.encryptGroupMessage(text, g.id);   // never falls back to plain text
                keys.cacheOwnPlaintext(row.id, text);
                rows.add(row);
            } catch (Exception e) {
                problem = e;
                com.callx.app.utils.PendingGroupShares.failed(app, g.id);
            }
        }
        if (!rows.isEmpty()) OfflineOutbox.enqueueSharedSends(app, rows);
        // Not thrown: a retry would send the text again to the chats that already have it.
        if (problem != null) Log.w(TAG, "share text skipped for some chats", problem);
    }

    private static MessageEntity textRow(Context app, String me, String myName, String chatId, String id,
                                         String text, long now, boolean group) {
        if (id == null) throw new IllegalStateException("no message id");
        final Message m = new Message();
        m.id = id;
        m.messageId = id;
        m.senderId = me;
        m.senderName = myName;
        m.timestamp = now;
        m.status = "pending";
        m.type = "text";
        m.text = text;
        final long disappear = new ChatPrivacyManager(app, chatId, group).getDisappearingMs();
        if (disappear > 0) m.expiresAt = now + disappear;
        final MessageEntity e = MessageEntityMapper.fromModel(m, chatId);
        e.status = "pending";
        e.isGroup = group;
        return e;
    }

    private static Uri tagged(Uri uri, String photoJob) {
        return photoJob == null ? uri : uri.buildUpon()
                .appendQueryParameter("share", photoJob)
                .appendQueryParameter("of", "2")   // 1:1 copy + one group upload
                .build();
    }

    private static void queue(Context app, List<User> users, List<String> uris, String caption,
                              String photoJob, long now, Map<String, String> fixedIds, Set<String> sent,
                              Progress progress) throws Exception {
        final long t0 = android.os.SystemClock.elapsedRealtime();
        final String me = FirebaseUtils.getCurrentUid();
        if (me == null || me.isEmpty()) throw new IllegalStateException("not logged in");

        final String myName = FirebaseUtils.getCurrentName();
        final E2EEncryptionManager e2e = E2EEncryptionManager.getInstance(app);
        // v1707: photos compress side by side; sealing and queueing stay in pick order.
        final ExecutorService prep = Executors.newFixedThreadPool(
                Runtime.getRuntime().availableProcessors() >= 6 ? 3 : 2);
        try {
        final Map<Integer, Future<ImageCompressor.Result>> photos = new java.util.HashMap<>();
        // Videos go last: everything else reaches the chats first.
        final List<Integer> order = new ArrayList<>();
        final List<Integer> videosLast = new ArrayList<>();
        for (int f = 0; f < uris.size(); f++) {
            if (sent.contains(uris.get(f))) continue;
            (mime(app, Uri.parse(uris.get(f))).startsWith("video/") ? videosLast : order).add(f);
        }
        order.addAll(videosLast);
        for (int f : order) {
            final Uri uri = Uri.parse(uris.get(f));
            if (isPhoto(mime(app, uri))) {
                final Uri source = tagged(uri, photoJob);
                photos.put(f, prep.submit(() -> ImageCompressor.compressSync(app, source, false)));
            }
        }
        for (int f : order) {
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
                    final long waitFrom = android.os.SystemClock.elapsedRealtime();
                    ImageCompressor.Result c = photos.get(f).get();
                    Log.i(TAG, "photo compress wait="
                            + (android.os.SystemClock.elapsedRealtime() - waitFrom) + "ms");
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

                final long sealFrom = android.os.SystemClock.elapsedRealtime();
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
                    final String early = users.size() == 1 ? fixedIds.get(uris.get(f)) : null;
                    final String id = early != null ? early : FirebaseUtils.getMessagesRef(chatId).push().getKey();
                    if (id == null) throw new IllegalStateException("no message id");

                    Message m = new Message();
                    m.id = id;
                    m.messageId = id;
                    m.senderId = me;
                    m.senderName = myName;
                    m.timestamp = now + position(uris.get(f), f);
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
                Log.i(TAG, type + " " + size + " bytes, encrypt + rows="
                        + (android.os.SystemClock.elapsedRealtime() - sealFrom) + "ms");
                final org.json.JSONArray ids = new org.json.JSONArray();
                for (MessageEntity e : group) ids.put(e.id);
                final String payload = new org.json.JSONObject()
                        .put(video ? "shareVideo" : "shareEnc", sealedId).put("ids", ids).toString();
                final List<String> payloads = new ArrayList<>();
                for (int i = 0; i < group.size(); i++) payloads.add(payload);
                // The outbox skips foreground ids: release the early bubble's id first.
                for (MessageEntity e : group) OfflineOutbox.unmarkForegroundUpload(e.id);
                // v1702: this file starts uploading while the next one is prepared.
                OfflineOutbox.enqueueSharedUploads(app, group, payloads);
                written = true;
                Log.i(TAG, "send->queued=" + (System.currentTimeMillis() - (now - 1)) + "ms");
                progress.queued(uris.get(f));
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

    /** Groups already passed the posting check. All queued rows are written in one go. */
    private static void queueGroups(Context app, List<Group> groups, List<String> uris, String caption,
                                    String photoJob, long now) throws Exception {
        final String me = FirebaseUtils.getCurrentUid();
        if (me == null || me.isEmpty()) throw new IllegalStateException("not logged in");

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
        final List<MessageEntity> rows = new ArrayList<>();
        final List<String> payloads = new ArrayList<>();
        final int count = singles.size() + (album ? 1 : 0);
        // All previews in flight before the first wait.
        final Map<String, java.util.concurrent.Future<String>> blurs = new java.util.HashMap<>();
        for (String s : visuals) blurs.put(s, com.callx.app.utils.GroupBlurHash.start(app, Uri.parse(s)));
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

            final String blur = isAlbum ? null : com.callx.app.utils.GroupBlurHash.get(blurs.get(uri.toString()));

            final List<MessageEntity> copies = new ArrayList<>();
            for (Group g : groups) {
                final String id = FirebaseUtils.getGroupMessagesRef(g.id).push().getKey();
                if (id == null) throw new IllegalStateException("no message id");
                Message m = new Message();
                m.id = id;
                m.messageId = id;
                m.senderId = me;
                m.senderName = myName;
                m.timestamp = now + f;
                m.status = "uploading";
                m.type = type;
                m.blurHash = blur;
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
                        final String cellBlur = com.callx.app.utils.GroupBlurHash.get(blurs.get(s));
                        if (cellBlur != null) cell.put("blur", cellBlur);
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

    /**
     * Slow mode for non-admins: one share per window. {@code share} identifies it, so its own retry passes.
     * Counts shares only; messages typed in the group screen are timed there.
     */
    private static synchronized boolean slowModeAllows(Context app, String groupId, long secs, long share) {
        final android.content.SharedPreferences p = app.getSharedPreferences("share_slow_mode", Context.MODE_PRIVATE);
        final String key = FirebaseUtils.getCurrentUid() + "|" + groupId;
        if (p.getLong(key + "|share", 0L) == share) return true;
        final long now = System.currentTimeMillis();
        final long since = now - p.getLong(key + "|at", 0L);
        if (since >= 0 && since < secs * 1000L) return false;
        p.edit().putLong(key + "|share", share).putLong(key + "|at", now).apply();
        return true;
    }

    /** false = not a member or restricted; null = could not check (retry later). */
    static Boolean mayPost(Context app, String groupId, long share) {
        return mayPost(app, groupId, share, 4000);
    }

    static Boolean mayPost(Context app, String groupId, long share, long waitMs) {
        try {
            final GroupCheck c = prefetchGroup(groupId);
            Tasks.await(Tasks.whenAll(c.member, c.settings), waitMs, TimeUnit.MILLISECONDS);
            final DataSnapshot s = c.settings.getResult();
            final Long slow = s.child("slowModeSecs").getValue(Long.class);
            final DataSnapshot mine = c.member.getResult();
            final boolean admin = "admin".equals(String.valueOf(mine.child("role").getValue()));
            boolean ok = mine.exists()
                    && (admin || !"admins".equals(s.child("sendPermission").getValue(String.class)));
            if (ok && !admin && slow != null && slow > 0 && !slowModeAllows(app, groupId, slow, share)) {
                ok = false;
                ShareJobs.toast(app, "Slow mode: group me thodi der baad bhejo");
            }
            if (!ok) GROUP_CHECKS.remove(FirebaseUtils.getCurrentUid() + "|" + groupId);   // check again next time
            return ok;
        } catch (Exception e) {
            Log.w(TAG, "group check failed", e);
            GROUP_CHECKS.remove(FirebaseUtils.getCurrentUid() + "|" + groupId);
            return null;
        }
    }

    /** null = fine to send, else a short reason for the user. */
    private static String userProblem(Context app, String me, String uid, long deadline) {
        final Check c = prefetch(app, uid);
        String problem = null;
        try {
            Tasks.await(Tasks.whenAll(c.blocks), 4, TimeUnit.SECONDS);
            for (Task<DataSnapshot> t : c.blocks) {
                if (Boolean.TRUE.equals(t.getResult().getValue(Boolean.class))) problem = "blocked";
            }
            if (problem == null) {
                final long left = Math.max(0, deadline - android.os.SystemClock.elapsedRealtime());
                if (!c.session.await(left, TimeUnit.MILLISECONDS) || !c.sessionOk) problem = "secure session nahi bana";
            }
        } catch (Exception e) {
            Log.w(TAG, "share check failed", e);
            problem = "network check fail";
        }
        if (problem != null) CHECKS.remove(me + "|" + uid);   // check again next time
        return problem;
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
