package com.callx.app.conversation.controllers;

import android.content.ContentUris;
import android.content.Context;
import android.net.Uri;
import android.provider.MediaStore;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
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

    /** Folder file format (unchanged). */
    private static final int FORMAT = 1;
    /** Page file format 2: compact binary (row id + table flag instead of a uri string, deduped bucket names, one bulk read). */
    private static final int PAGE_FORMAT = 2;
    private static final int MAX_FILE_BYTES = 256 * 1024;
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
            try {
                final long len = f.length();
                if (len < 12 || len > MAX_FILE_BYTES) return null;
                final byte[] raw = new byte[(int) len];
                try (FileInputStream in = new FileInputStream(f)) {
                    int off = 0;
                    while (off < raw.length) {
                        int r = in.read(raw, off, raw.length - off);
                        if (r < 0) return null;
                        off += r;
                    }
                }
                final ByteBuffer b = ByteBuffer.wrap(raw);
                if (b.getInt() != PAGE_FORMAT) return null;
                final int n = b.getInt();
                if (n <= 0 || n > MAX_ITEMS) return null;
                final int nb = b.getInt();
                if (nb < 0 || nb > MAX_ITEMS) return null;
                final String[] buckets = new String[nb];
                for (int i = 0; i < nb; i++) {
                    int l = b.getShort() & 0xFFFF;
                    buckets[i] = new String(raw, b.position(), l, StandardCharsets.UTF_8);
                    b.position(b.position() + l);
                }
                final Uri imgBase = MediaStore.Images.Media.EXTERNAL_CONTENT_URI;
                final Uri vidBase = MediaStore.Video.Media.EXTERNAL_CONTENT_URI;
                ArrayList<RecentMediaLoader.Item> out = new ArrayList<>(n);
                for (int i = 0; i < n; i++) {
                    long id = b.getLong();
                    boolean video = b.get() != 0;
                    long dur = b.getLong();
                    long sortKey = b.getLong();
                    long added = b.getLong();
                    int bi = b.getShort();
                    int w = b.getInt();
                    int h = b.getInt();
                    String bucket = bi >= 0 && bi < nb ? buckets[bi] : "";
                    out.add(new RecentMediaLoader.Item(ContentUris.withAppendedId(video ? vidBase : imgBase, id),
                            video, dur, sortKey, added, bucket, w, h));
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
            // Bucket-name table (a library has a handful of folders, not 60 distinct names).
            final HashMap<String, Integer> bucketIdx = new HashMap<>();
            final ArrayList<byte[]> bucketBytes = new ArrayList<>();
            final short[] idx = new short[n];
            for (int i = 0; i < n; i++) {
                String name = items.get(i).bucketName;
                Integer bi = bucketIdx.get(name);
                if (bi == null) {
                    byte[] bytes = name.getBytes(StandardCharsets.UTF_8);
                    if (bytes.length > 0xFFFF) { idx[i] = -1; continue; }
                    bi = bucketBytes.size();
                    bucketBytes.add(bytes);
                    bucketIdx.put(name, bi);
                }
                idx[i] = (short) (int) bi;
            }
            int size = 12;
            for (byte[] bb : bucketBytes) size += 2 + bb.length;
            size += n * 43;   // 8+1+8+8+8+2+4+4 bytes per item
            final ByteBuffer b = ByteBuffer.allocate(size);
            b.putInt(PAGE_FORMAT);
            b.putInt(n);
            b.putInt(bucketBytes.size());
            for (byte[] bb : bucketBytes) { b.putShort((short) bb.length); b.put(bb); }
            for (int i = 0; i < n; i++) {
                RecentMediaLoader.Item it = items.get(i);
                b.putLong(it.id);
                b.put((byte) (it.isVideo ? 1 : 0));
                b.putLong(it.durationMs);
                b.putLong(it.sortKey);
                b.putLong(it.dateAddedSec);
                b.putShort(idx[i]);
                b.putInt(it.width);
                b.putInt(it.height);
            }
            File f = file(ctx, "p", mediaTypes);
            File tmp = new File(f.getPath() + ".tmp");
            try (FileOutputStream out = new FileOutputStream(tmp)) {
                out.write(b.array(), 0, b.position());   // one write, no stream wrappers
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
