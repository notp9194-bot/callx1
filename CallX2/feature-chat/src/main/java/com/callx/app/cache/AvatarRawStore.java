package com.callx.app.cache;

import android.content.Context;
import android.graphics.Bitmap;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.util.Arrays;
import java.util.Comparator;

/**
 * v1120 — tiny on-disk store of already-decoded, circle-cropped avatar bitmaps (RAW premultiplied ARGB_8888:
 * 8-byte w/h header + pixels). Restoring one = a single read + copyPixelsFromBuffer: no inflate, no BitmapFactory,
 * no Glide. Used to seed the group-chat 24dp sender/strip avatars before the first bind (same idea as
 * ChatSnapshotCache's row avatars, keyed by the resolved avatar URL). Cache dir: the OS may drop it any time.
 */
public final class AvatarRawStore {

    private static final String DIR = "inline_avatars_v1";
    private static final String EXT = ".raw";
    private static final int MAX_FILES = 120;
    private static final int KEEP_FILES = 96;
    private static final int MAX_SIDE = 512;

    private AvatarRawStore() {}

    public static File dir(Context app) {
        final File d = new File(app.getCacheDir(), DIR);
        if (!d.exists()) //noinspection ResultOfMethodCallIgnored
            d.mkdirs();
        return d;
    }

    /** SHA-1 based file name (a collision would show someone else's avatar, so no 32-bit hashCode). */
    public static String name(String url) {
        try {
            final byte[] h = java.security.MessageDigest.getInstance("SHA-1")
                    .digest(url.getBytes(java.nio.charset.StandardCharsets.UTF_8));
            final StringBuilder sb = new StringBuilder(24);
            for (int i = 0; i < 10; i++) sb.append(String.format("%02x", h[i]));
            return sb.append(EXT).toString();
        } catch (Exception e) {
            return Integer.toHexString(url.hashCode()) + "_" + url.length() + EXT;
        }
    }

    /** Raw file -> software ARGB_8888 bitmap; null if missing/corrupt. */
    public static Bitmap read(File f) {
        try (FileInputStream in = new FileInputStream(f); FileChannel ch = in.getChannel()) {
            final long len = ch.size();
            if (len < 8) return null;
            final ByteBuffer hdr = ByteBuffer.allocate(8);
            while (hdr.hasRemaining()) if (ch.read(hdr) < 0) return null;
            hdr.flip();
            final int w = hdr.getInt(), h = hdr.getInt();
            if (w <= 0 || h <= 0 || w > MAX_SIDE || h > MAX_SIDE || len != 8L + (long) w * h * 4L) return null;
            final ByteBuffer px = ByteBuffer.allocateDirect(w * h * 4);
            while (px.hasRemaining()) if (ch.read(px) < 0) return null;
            px.rewind();
            final Bitmap b = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888);
            b.copyPixelsFromBuffer(px);
            return b;
        } catch (Throwable t) {
            return null;
        }
    }

    /** Writes b (converted to ARGB_8888 if needed) as w,h + premultiplied pixels. */
    public static boolean write(Bitmap b, File out) {
        try {
            if (b.getConfig() != Bitmap.Config.ARGB_8888) {
                b = b.copy(Bitmap.Config.ARGB_8888, false);
                if (b == null) return false;
            }
            final int w = b.getWidth(), h = b.getHeight();
            if (w <= 0 || h <= 0 || w > MAX_SIDE || h > MAX_SIDE) return false;
            final ByteBuffer buf = ByteBuffer.allocateDirect(8 + w * h * 4);
            buf.putInt(w).putInt(h);
            b.copyPixelsToBuffer(buf);
            buf.rewind();
            try (FileOutputStream fo = new FileOutputStream(out); FileChannel ch = fo.getChannel()) {
                while (buf.hasRemaining()) ch.write(buf);
            }
            return true;
        } catch (Throwable t) {
            return false;
        }
    }

    /** Keeps the newest KEEP_FILES files once the dir grows past MAX_FILES (also drops stray .tmp files). */
    public static void prune(File dir) {
        try {
            final File[] all = dir.listFiles();
            if (all == null || all.length <= MAX_FILES) return;
            Arrays.sort(all, new Comparator<File>() {
                @Override public int compare(File a, File b) { return Long.compare(b.lastModified(), a.lastModified()); }
            });
            for (int i = KEEP_FILES; i < all.length; i++) //noinspection ResultOfMethodCallIgnored
                all[i].delete();
        } catch (Throwable ignored) { }
    }
}
