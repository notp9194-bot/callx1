package com.callx.app.activities;

import android.content.ContentResolver;
import android.content.Context;
import android.net.Uri;
import android.webkit.MimeTypeMap;

import androidx.core.content.FileProvider;

import com.callx.app.utils.FileUtils;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

/** Copies shared streams into files/shared_in/ (3 at a time) and returns our own FileProvider URIs. */
final class ShareStaging {
    static final int MAX_ITEMS = 30;
    private static final String DIR = "shared_in";
    private static final long MB = 1024L * 1024L;
    private static final long KEEP_MS = 30L * 24 * 60 * 60 * 1000;

    private ShareStaging() {}

    /** Called on a copy thread (own interface: java.util.function needs API 24, minSdk is 23). */
    interface OnCopied { void on(Uri copy); }

    static long maxBytes(String type) {
        if (type != null && type.startsWith("audio/")) return 25 * MB;
        if (type != null && type.startsWith("video/")) return 500 * MB;
        return 50 * MB;
    }

    /** Message for items that will be left out, or null. Asks the sender's provider: background thread only. */
    static String limitProblem(Context app, List<Uri> sources) {
        int big = 0;
        for (int i = 0; i < Math.min(sources.size(), MAX_ITEMS); i++) {
            try {
                final Uri u = sources.get(i);
                if (FileUtils.fileSize(app, u) > maxBytes(app.getContentResolver().getType(u))) big++;
            } catch (Exception ignored) { }   // unknown size: the copy enforces the limit
        }
        final StringBuilder s = new StringBuilder();
        if (big > 0) s.append(big).append(" file limit se badi hai, nahi jayegi (video 500MB, audio 25MB, baaki 50MB)");
        if (sources.size() > MAX_ITEMS) {
            if (s.length() > 0) s.append('\n');
            s.append("Ek baar me sirf ").append(MAX_ITEMS).append(" items jayenge");
        }
        return s.length() == 0 ? null : s.toString();
    }

    /** Only other apps' content:// URIs — never file:// or our own private providers. */
    static boolean allowed(Context ctx, Uri u) {
        String auth = u.getAuthority();
        return ContentResolver.SCHEME_CONTENT.equals(u.getScheme()) && auth != null
                && !auth.substring(auth.indexOf('@') + 1).startsWith(ctx.getPackageName());
    }

    /** Blocking; call off the main thread. Failed items are left out, order is kept. */
    static ArrayList<String> copyAll(Context app, List<Uri> sources, String hintType,
                                     OnCopied onCopied) {
        final File job = new File(new File(app.getFilesDir(), DIR), UUID.randomUUID().toString());
        final ExecutorService pool = Executors.newFixedThreadPool(3);
        final List<Future<Uri>> tasks = new ArrayList<>();
        for (int i = 0; i < Math.min(sources.size(), MAX_ITEMS); i++) {
            final Uri src = sources.get(i);
            final File dir = new File(job, String.valueOf(i));
            tasks.add(pool.submit(() -> {
                Uri copied = copy(app, src, dir, hintType);
                if (copied != null && onCopied != null) {
                    // Sirf head start hai: isme error aaye to bhi file share honi chahiye.
                    try { onCopied.on(copied); } catch (Throwable ignored) { }
                }
                return copied;
            }));
        }
        pool.shutdown();
        final ArrayList<String> out = new ArrayList<>();
        for (Future<Uri> t : tasks) {
            try {
                Uri u = t.get();
                if (u != null) out.add(u.toString());
            } catch (Exception ignored) { }
        }
        return out;
    }

    private static Uri copy(Context app, Uri src, File dir, String hintType) {
        if (!allowed(app, src)) return null;
        File out = null;
        try {
            String type = app.getContentResolver().getType(src);
            if (type == null) type = hintType;
            String name = FileUtils.fileName(app, src);
            if (name == null || name.isEmpty()) name = "file";
            name = name.replaceAll("[\\\\/:*?\"<>|\\x00-\\x1f]", "_");
            if (name.length() > 100) name = name.substring(name.length() - 100);
            String ext = type == null ? null : MimeTypeMap.getSingleton().getExtensionFromMimeType(type);
            if (ext != null && name.lastIndexOf('.') < 0) name = name + "." + ext;
            if (name.equals(".") || name.equals("..")) name = "file";

            final long max = maxBytes(type);

            if (!dir.isDirectory() && !dir.mkdirs()) return null;
            out = new File(dir, name);
            try (InputStream is = app.getContentResolver().openInputStream(src);
                 OutputStream os = new FileOutputStream(out)) {
                if (is == null) throw new IOException("no stream");
                byte[] buf = new byte[256 * 1024];
                long total = 0;
                for (int n; (n = is.read(buf)) != -1; ) {
                    total += n;
                    if (total > max) throw new IOException("too large");
                    os.write(buf, 0, n);
                }
            }
            return FileProvider.getUriForFile(app, app.getPackageName() + ".fileprovider", out);
        } catch (Exception e) {
            android.util.Log.w("ShareStaging", "copy failed", e);
            if (out != null) out.delete();
            return null;
        }
    }

    static void cleanOld(Context app) {
        File[] jobs = new File(app.getFilesDir(), DIR).listFiles();
        if (jobs == null) return;
        long cutoff = System.currentTimeMillis() - KEEP_MS;
        for (File j : jobs) if (j.lastModified() < cutoff) delete(j);
    }

    private static void delete(File f) {
        File[] kids = f.listFiles();
        if (kids != null) for (File k : kids) delete(k);
        f.delete();
    }
}
