package com.callx.app.conversation.controllers;

import android.content.Context;
import android.net.Uri;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.util.ArrayList;
import java.util.List;

/**
 * Tiny on-disk snapshot of the attach sheet's first page + folder list (cold-start cache).
 *
 * After the process is killed, {@link RecentMediaCache} is empty; without this the first sheet open
 * has to wait for a MediaStore query before anything paints. With it, the last known page paints at
 * once (as a STALE entry, version 0) and the normal revalidate query replaces it in the background.
 *
 * Only Uris/strings/ints are stored (~60 items, a few KB). Every read/write is wrapped: a missing,
 * truncated or old-format file simply means "no snapshot" — never an exception to the caller.
 * Writes are atomic (tmp file + rename) and skipped when the content did not change.
 */
final class RecentMediaDiskCache {

    private static final int FORMAT = 1;
    private static final int MAX_ITEMS = 120;
    private static final int MAX_FOLDERS = 60;
    private static final Object IO = new Object();

    private static final int[] lastPageSig = new int[4], lastFolderSig = new int[4];

    private RecentMediaDiskCache() {}

    private static File file(Context ctx, String kind, int mediaTypes) {
        return new File(ctx.getApplicationContext().getCacheDir(), "attach_recents_" + kind + "_" + mediaTypes + ".bin");
    }

    // ---- first page ----

    static List<RecentMediaLoader.Item> readPage(Context ctx, int mediaTypes) {
        synchronized (IO) {
            File f = file(ctx, "p", mediaTypes);
            if (!f.isFile()) return null;
            try (DataInputStream in = new DataInputStream(new BufferedInputStream(new FileInputStream(f), 8192))) {
                if (in.readInt() != FORMAT) return null;
                int n = in.readInt();
                if (n <= 0 || n > MAX_ITEMS) return null;
                ArrayList<RecentMediaLoader.Item> out = new ArrayList<>(n);
                for (int i = 0; i < n; i++) {
                    Uri uri = Uri.parse(in.readUTF());
                    boolean video = in.readBoolean();
                    long dur = in.readLong();
                    long sortKey = in.readLong();
                    long added = in.readLong();
                    String bucket = in.readUTF();
                    int w = in.readInt();
                    int h = in.readInt();
                    out.add(new RecentMediaLoader.Item(uri, video, dur, sortKey, added, bucket, w, h));
                }
                return out;
            } catch (Throwable t) {
                return null;
            }
        }
    }

    static void writePage(Context ctx, int mediaTypes, List<RecentMediaLoader.Item> items) {
        if (items == null || items.isEmpty()) return;
        final int n = Math.min(items.size(), MAX_ITEMS);
        int sig = n;
        for (int i = 0; i < n; i++) sig = sig * 31 + items.get(i).uri.hashCode();
        synchronized (IO) {
            if (sig == lastPageSig[mediaTypes & 3]) return;
            File f = file(ctx, "p", mediaTypes);
            File tmp = new File(f.getPath() + ".tmp");
            try (DataOutputStream out = new DataOutputStream(new BufferedOutputStream(new FileOutputStream(tmp), 8192))) {
                out.writeInt(FORMAT);
                out.writeInt(n);
                for (int i = 0; i < n; i++) {
                    RecentMediaLoader.Item it = items.get(i);
                    out.writeUTF(it.uri.toString());
                    out.writeBoolean(it.isVideo);
                    out.writeLong(it.durationMs);
                    out.writeLong(it.sortKey);
                    out.writeLong(it.dateAddedSec);
                    out.writeUTF(it.bucketName);
                    out.writeInt(it.width);
                    out.writeInt(it.height);
                }
                out.flush();
            } catch (Throwable t) {
                tmp.delete();
                return;
            }
            if (tmp.renameTo(f)) lastPageSig[mediaTypes & 3] = sig; else tmp.delete();
        }
    }

    // ---- folders ----

    static List<RecentMediaLoader.Folder> readFolders(Context ctx, int mediaTypes) {
        synchronized (IO) {
            File f = file(ctx, "f", mediaTypes);
            if (!f.isFile()) return null;
            try (DataInputStream in = new DataInputStream(new BufferedInputStream(new FileInputStream(f), 8192))) {
                if (in.readInt() != FORMAT) return null;
                int n = in.readInt();
                if (n <= 0 || n > MAX_FOLDERS) return null;
                ArrayList<RecentMediaLoader.Folder> out = new ArrayList<>(n);
                for (int i = 0; i < n; i++) {
                    String key = in.readBoolean() ? in.readUTF() : null;
                    String name = in.readUTF();
                    String cover = in.readBoolean() ? in.readUTF() : null;
                    boolean coverVideo = in.readBoolean();
                    int count = in.readInt();
                    boolean action = in.readBoolean();
                    if (action) {
                        out.add(RecentMediaLoader.Folder.action(key, name));
                    } else {
                        out.add(new RecentMediaLoader.Folder(key, name,
                                cover != null ? Uri.parse(cover) : null, coverVideo, count));
                    }
                }
                return out;
            } catch (Throwable t) {
                return null;
            }
        }
    }

    static void writeFolders(Context ctx, int mediaTypes, List<RecentMediaLoader.Folder> list) {
        if (list == null || list.isEmpty()) return;
        final int n = Math.min(list.size(), MAX_FOLDERS);
        int sig = n;
        for (int i = 0; i < n; i++) {
            RecentMediaLoader.Folder fo = list.get(i);
            sig = sig * 31 + (fo.filterKey == null ? 0 : fo.filterKey.hashCode());
            sig = sig * 31 + fo.itemCount;
            sig = sig * 31 + (fo.coverUri == null ? 0 : fo.coverUri.hashCode());
        }
        synchronized (IO) {
            if (sig == lastFolderSig[mediaTypes & 3]) return;
            File f = file(ctx, "f", mediaTypes);
            File tmp = new File(f.getPath() + ".tmp");
            try (DataOutputStream out = new DataOutputStream(new BufferedOutputStream(new FileOutputStream(tmp), 8192))) {
                out.writeInt(FORMAT);
                out.writeInt(n);
                for (int i = 0; i < n; i++) {
                    RecentMediaLoader.Folder fo = list.get(i);
                    out.writeBoolean(fo.filterKey != null);
                    if (fo.filterKey != null) out.writeUTF(fo.filterKey);
                    out.writeUTF(fo.name == null ? "" : fo.name);
                    out.writeBoolean(fo.coverUri != null);
                    if (fo.coverUri != null) out.writeUTF(fo.coverUri.toString());
                    out.writeBoolean(fo.coverIsVideo);
                    out.writeInt(fo.itemCount);
                    out.writeBoolean(fo.isAction);
                }
                out.flush();
            } catch (Throwable t) {
                tmp.delete();
                return;
            }
            if (tmp.renameTo(f)) lastFolderSig[mediaTypes & 3] = sig; else tmp.delete();
        }
    }
}
