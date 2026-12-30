package com.callx.app.utils;

import android.net.Uri;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.HashMap;
import java.util.Map;

/**
 * One shared file sent to several chats is compressed once. URIs carry ?share=<job>&of=<chats>;
 * every chat gets its own copy of the output (pipelines delete their temp files), and the master
 * is removed after the last one. URIs without "share" are not touched.
 */
final class ShareCompressCache {
    interface Work<T> { T run() throws Exception; }
    interface Copier<T> {
        T copy(T master) throws IOException;
        void discard(T master);
    }

    private static final class Slot {
        Object master;
        Runnable dispose;
        int left = -1;
    }

    private static final Map<String, Slot> SLOTS = new HashMap<>();

    private ShareCompressCache() {}

    @SuppressWarnings("unchecked")
    static <T> T get(Uri uri, String tier, Work<T> work, Copier<T> copier) throws Exception {
        final String job = uri.isHierarchical() ? uri.getQueryParameter("share") : null;
        if (job == null) return work.run();
        final String key = job + "|" + uri.getPath() + "|" + tier;
        final Slot slot;
        synchronized (SLOTS) {
            Slot s = SLOTS.get(key);
            if (s == null) SLOTS.put(key, s = new Slot());
            slot = s;
        }
        synchronized (slot) {   // other chats wait here for the first compression
            if (slot.left < 0) {
                String of = uri.getQueryParameter("of");
                slot.left = of != null ? Integer.parseInt(of) : 1;
            }
            if (slot.master == null) slot.master = work.run();
            final T master = (T) slot.master;
            slot.dispose = () -> copier.discard(master);
            // The last chat takes the master itself: no extra file copy.
            final T out = slot.left <= 1 ? master : copier.copy(master);
            if (--slot.left <= 0) {
                slot.master = null;
                slot.left = -1;
                synchronized (SLOTS) { SLOTS.remove(key); }
            }
            return out;
        }
    }

    /** A chat that reused an earlier upload will never ask for this output: count it as served. */
    static void release(Uri uri, String tier) {
        final String job = uri.isHierarchical() ? uri.getQueryParameter("share") : null;
        if (job == null) return;
        final String key = job + "|" + uri.getPath() + "|" + tier;
        final Slot slot;
        synchronized (SLOTS) { slot = SLOTS.get(key); }
        if (slot == null) return;
        synchronized (slot) {
            if (slot.left > 0 && --slot.left == 0) {
                if (slot.dispose != null) slot.dispose.run();
                slot.master = null;
                slot.left = -1;
                synchronized (SLOTS) { SLOTS.remove(key); }
            }
        }
    }

    static File copyFile(File src) throws IOException {
        if (src == null || !src.exists()) return src;
        File dst = new File(src.getParentFile(), "s" + System.nanoTime() + "_" + src.getName());
        try (InputStream in = new FileInputStream(src); OutputStream out = new FileOutputStream(dst)) {
            byte[] buf = new byte[256 * 1024];
            for (int n; (n = in.read(buf)) != -1; ) out.write(buf, 0, n);
        }
        return dst;
    }

    static void deleteFile(File f) {
        if (f != null) f.delete();
    }
}
