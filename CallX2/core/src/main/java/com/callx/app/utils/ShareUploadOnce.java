package com.callx.app.utils;

import android.content.Context;
import android.net.Uri;

import java.util.ArrayDeque;
import java.util.HashMap;
import java.util.Map;

/**
 * One shared PLAINTEXT file sent to several chats is uploaded once. Source URIs tagged with ?share=<job>
 * are the only ones affected; everything else goes straight to the uploader. Never use this for
 * per-chat encrypted bytes. Main thread only (the uploaders call back on main too).
 */
public final class ShareUploadOnce {
    private static final long KEEP_MS = 10 * 60_000L;

    public interface Member {
        void upload();
        void reuse(Object result);
    }

    private static final class Slot {
        Object result;
        long doneAt;
        final ArrayDeque<Member> waiting = new ArrayDeque<>();
    }

    private static final Map<String, Slot> SLOTS = new HashMap<>();

    private ShareUploadOnce() {}

    /** null = not a multi-chat share. */
    public static String key(String source, String tier) {
        if (source == null) return null;
        Uri u = Uri.parse(source);
        String job = u.isHierarchical() ? u.getQueryParameter("share") : null;
        return job == null ? null : job + "|" + u.getPath() + "|" + tier;
    }

    public static void join(String key, Member m) {
        final long now = android.os.SystemClock.elapsedRealtime();
        for (java.util.Iterator<Slot> it = SLOTS.values().iterator(); it.hasNext(); ) {
            Slot s = it.next();
            if (s.result != null && now - s.doneAt > KEEP_MS) it.remove();
        }
        Slot s = SLOTS.get(key);
        if (s == null) {
            SLOTS.put(key, new Slot());
            m.upload();
        } else if (s.result != null) {
            m.reuse(s.result);
        } else {
            s.waiting.add(m);
        }
    }

    public static void succeeded(String key, Object result) {
        Slot s = SLOTS.get(key);
        if (s == null) return;
        s.result = result;
        s.doneAt = android.os.SystemClock.elapsedRealtime();
        while (!s.waiting.isEmpty()) s.waiting.poll().reuse(result);
    }

    /** The leader failed: the next waiting chat uploads itself. */
    public static void failed(String key) {
        Slot s = SLOTS.get(key);
        if (s == null) return;
        Member next = s.waiting.poll();
        if (next != null) next.upload();
        else SLOTS.remove(key);
    }

    public static void cloudinary(Context ctx, String source, Uri file, String folder, String resourceType,
                                  CloudinaryUploader.UploadCallback cb) {
        final Context app = ctx.getApplicationContext();
        final String key = key(source, folder + "|" + resourceType);
        if (key == null) {
            CloudinaryUploader.upload(app, file, folder, resourceType, cb);
            return;
        }
        join(key, new Member() {
            @Override public void upload() {
                CloudinaryUploader.upload(app, file, folder, resourceType, new CloudinaryUploader.UploadCallback() {
                    @Override public void onProgress(int percent) { cb.onProgress(percent); }
                    @Override public void onSuccess(CloudinaryUploader.Result r) {
                        cb.onSuccess(r);
                        succeeded(key, r);
                    }
                    @Override public void onError(String message) {
                        cb.onError(message);
                        failed(key);
                    }
                });
            }
            @Override public void reuse(Object result) { cb.onSuccess((CloudinaryUploader.Result) result); }
        });
    }

    private static final class Video {
        String thumbUrl, videoUrl;
        int durationMs, width, height;
    }

    /** @param withThumb true = VideoUploader.uploadForChat, false = uploadWithoutThumb. */
    public static void video(Context ctx, String source, VideoCompressor.Result file, boolean withThumb,
                             VideoUploader.UploadCallback cb) {
        final Context app = ctx.getApplicationContext();
        final String key = key(source, withThumb ? "video+thumb" : "video");
        if (key == null) {
            start(app, file, withThumb, cb);
            return;
        }
        join(key, new Member() {
            @Override public void upload() {
                start(app, file, withThumb, new VideoUploader.UploadCallback() {
                    @Override public void onProgress(int percent) { cb.onProgress(percent); }
                    @Override public void onSuccess(String thumbUrl, String videoUrl,
                                                    int durationMs, int width, int height) {
                        Video v = new Video();
                        v.thumbUrl = thumbUrl;
                        v.videoUrl = videoUrl;
                        v.durationMs = durationMs;
                        v.width = width;
                        v.height = height;
                        cb.onSuccess(thumbUrl, videoUrl, durationMs, width, height);
                        succeeded(key, v);
                    }
                    @Override public void onError(Exception e) {
                        cb.onError(e);
                        failed(key);
                    }
                });
            }
            @Override public void reuse(Object result) {
                Video v = (Video) result;
                // VideoUploader deletes its temp files after an upload; do the same for this chat's copy.
                VideoCompressor.safeDelete(file.videoFile);
                VideoCompressor.safeDelete(file.thumbFile);
                cb.onSuccess(v.thumbUrl, v.videoUrl, v.durationMs, v.width, v.height);
            }
        });
    }

    private static void start(Context app, VideoCompressor.Result file, boolean withThumb,
                              VideoUploader.UploadCallback cb) {
        if (withThumb) VideoUploader.uploadForChat(app, file, cb);
        else VideoUploader.uploadWithoutThumb(app, file, cb);
    }
}
