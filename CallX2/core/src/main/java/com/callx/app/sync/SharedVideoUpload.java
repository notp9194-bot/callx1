package com.callx.app.sync;

import android.content.Context;
import android.net.ConnectivityManager;
import android.net.Uri;
import android.util.Log;

import com.callx.app.utils.MediaCache;
import com.callx.app.utils.VideoCompressor;
import com.callx.app.utils.VideoInlineThumb;
import com.callx.app.utils.VideoQualityPreferences;
import com.callx.app.utils.VideoUploader;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * One plain (not E2E) video: compressed and uploaded in 5 MB chunks once, then shared by 1:1 chats, groups and
 * album cells. The share picker may start it before Send ({@link #preUpload}).
 */
public final class SharedVideoUpload {
    private static final String TAG = "SharedVideoUpload";

    static final class Video {
        String url, cloudThumb, poster, groupThumb;
        byte[] thumbJpeg;
        int width, height, durationMs;
        long bytes;
    }

    interface Progress {
        void onProgress(int percent);
    }

    interface Stop {
        boolean stopped();
    }

    /** Compression (not upload) failed; the caller may send the original. */
    static final class CompressFailed extends Exception {
        CompressFailed(Throwable cause) { super(cause); }
    }

    private static final Map<String, Video> DONE = new ConcurrentHashMap<>();
    private static final Map<String, Object> LOCKS = new ConcurrentHashMap<>();
    /** Whoever is waiting for a file sees the progress of the thread that is uploading it. */
    private static final Map<String, Progress> WATCHERS = new ConcurrentHashMap<>();
    /** Pre-uploads the picker dropped. A real send of the same file removes the mark. */
    private static final Set<String> DROPPED = Collections.newSetFromMap(new ConcurrentHashMap<>());

    private static final Set<String> STARTED = Collections.newSetFromMap(new ConcurrentHashMap<>());

    private SharedVideoUpload() {}

    public static boolean isUnmetered(Context context) {
        final ConnectivityManager cm =
                (ConnectivityManager) context.getSystemService(Context.CONNECTIVITY_SERVICE);
        return cm != null && cm.getActiveNetwork() != null && !cm.isActiveNetworkMetered();
    }

    private static String key(String localPath, boolean hd) {
        return hd + "|" + localPath;
    }

    /** Main thread. Standard quality, share-sheet copies only. */
    public static void preUpload(Context context, String localPath) {
        if (!localPath.contains("/shared_in/")) return;
        final Context app = context.getApplicationContext();
        final String key = key(localPath, false);
        DROPPED.remove(key);
        if (DONE.containsKey(key) || !STARTED.add(key)) return;   // done or already running
        new Thread(() -> {
            try {
                run(app, localPath, false, () -> DROPPED.contains(key));
            } catch (Exception e) {
                Log.i(TAG, "pre-upload not finished: " + e.getMessage());   // the send uploads it again
            } finally {
                STARTED.remove(key);   // a later selection may start it again
            }
        }, "share-preupload").start();
    }

    /** The picker no longer needs it. Stops at the next chunk. */
    public static void cancel(String localPath) {
        DROPPED.add(key(localPath, false));
    }

    /** Worker thread. Blocks while another thread is uploading the same file. null = stopped. */
    static Video get(Context app, String localPath, boolean hd, Progress progress, Stop stop) throws Exception {
        final String key = key(localPath, hd);
        DROPPED.remove(key);
        WATCHERS.put(key, progress);
        try {
            return run(app, localPath, hd, stop);
        } finally {
            WATCHERS.remove(key, progress);
        }
    }

    private static Video run(Context app, String localPath, boolean hd, Stop stop) throws Exception {
        final String key = key(localPath, hd);
        final Object fresh = new Object();
        Object lock = LOCKS.putIfAbsent(key, fresh);
        if (lock == null) lock = fresh;
        synchronized (lock) {
            Video v = DONE.get(key);
            if (v != null) return v;
            if (stop.stopped()) return null;
            // Compressed video + details stay on disk until uploaded, so a retry continues the same bytes.
            final File dir = new File(app.getFilesDir(), "share_resume");
            deleteOld(dir);
            final String name = UUID.nameUUIDFromBytes(key.getBytes(StandardCharsets.UTF_8)).toString();
            File video = new File(dir, name + ".mp4");
            File thumb = new File(dir, name + ".jpg");
            final File meta = new File(dir, name + ".meta");
            final File state = new File(dir, name + ".upload");
            int[] info = readMeta(meta);
            boolean keep = true;
            if (info == null || !video.isFile()) {
                final VideoCompressor.Result vr;
                try {
                    vr = VideoCompressor.compressSync(app, Uri.parse(localPath), hd ? VideoQualityPreferences.Quality.HD
                            : VideoQualityPreferences.Quality.STANDARD, null);
                } catch (Exception e) {
                    throw new CompressFailed(e);
                }
                info = new int[]{vr.width, vr.height, vr.durationMs};
                state.delete();
                dir.mkdirs();
                keep = localPath.contains("/shared_in/") && vr.videoFile.renameTo(video);
                if (!keep) video = vr.videoFile;
                if (!keep || vr.thumbFile == null || !vr.thumbFile.renameTo(thumb)) thumb = vr.thumbFile;
                if (keep) writeMeta(meta, info);
            }
            boolean cached = false;
            try {
                if (stop.stopped()) return null;
                final String url = VideoUploader.uploadBlocking(video, new VideoUploader.Monitor() {
                    @Override public void onProgress(int percent) {
                        final Progress p = WATCHERS.get(key);
                        if (p != null) p.onProgress(percent);
                    }
                    @Override public boolean stopped() { return stop.stopped(); }
                }, keep ? state : null);
                if (url == null || url.isEmpty()) throw new IOException("no url");
                v = new Video();
                v.url = url;
                v.width = info[0];
                v.height = info[1];
                v.durationMs = info[2];
                v.bytes = video.length();
                v.poster = VideoInlineThumb.buildTinyE2eJpegB64(thumb);
                v.thumbJpeg = readBytes(thumb);
                // Own bubble plays from the plaintext under the new URL.
                final File out = video;
                MediaCache.put(app, url, Uri.fromFile(out), () -> VideoCompressor.safeDelete(out));
                cached = true;
                meta.delete();
                // Only share-sheet copies: their path is unique to one share.
                if (localPath.contains("/shared_in/")) DONE.put(key, v);
                return v;
            } finally {
                if (!cached && !keep) VideoCompressor.safeDelete(video);
                if (cached || !keep) VideoCompressor.safeDelete(thumb);
            }
        }
    }

    private static void deleteOld(File dir) {
        final File[] all = dir.listFiles();
        if (all == null) return;
        final long cutoff = System.currentTimeMillis() - 24L * 60 * 60 * 1000;
        for (File f : all) if (f.lastModified() < cutoff) f.delete();
    }

    private static int[] readMeta(File f) {
        final byte[] b = readBytes(f);
        if (b == null) return null;
        try {
            final String[] p = new String(b, StandardCharsets.UTF_8).split(",");
            return new int[]{Integer.parseInt(p[0]), Integer.parseInt(p[1]), Integer.parseInt(p[2])};
        } catch (RuntimeException e) {
            return null;
        }
    }

    private static void writeMeta(File f, int[] info) {
        try (FileOutputStream out = new FileOutputStream(f)) {
            out.write((info[0] + "," + info[1] + "," + info[2]).getBytes(StandardCharsets.UTF_8));
        } catch (IOException e) {
            Log.w(TAG, "video details not saved", e);
        }
    }

    private static byte[] readBytes(File f) {
        if (f == null || !f.isFile()) return null;
        try (RandomAccessFile in = new RandomAccessFile(f, "r")) {
            final byte[] out = new byte[(int) in.length()];
            in.readFully(out);
            return out;
        } catch (IOException e) {
            return null;
        }
    }
}
