package com.callx.app.pdf;

import android.content.ContentResolver;
import android.content.ContentValues;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.database.Cursor;
import android.net.Uri;
import android.os.Build;
import android.os.Environment;
import android.provider.MediaStore;
import android.provider.OpenableColumns;

import androidx.core.content.FileProvider;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/** File / Uri helpers for the PDF module. Sab static, koi state nahi. */
public final class PdfUtils {
    private PdfUtils() {}

    public static final String MIME_PDF = "application/pdf";
    public static final String EXTRA_URIS = "pdf_uris";          // result: ArrayList<Uri> (chat send)
    public static final String EXTRA_CHAT_MODE = "pdf_chat_mode"; // tools opened from chat attach sheet

    // ── dirs ─────────────────────────────────────────────────────────────
    public static File outDir(Context c) { return dir(c, "pdf_out"); }
    public static File inDir(Context c)  { return dir(c, "pdf_in"); }
    public static File tmpDir(Context c) { return dir(c, "pdf_tmp"); }

    private static File dir(Context c, String n) {
        File d = new File(c.getCacheDir(), n);
        if (!d.exists()) //noinspection ResultOfMethodCallIgnored
            d.mkdirs();
        return d;
    }

    /** Purani temp files saaf (7 din se purani). Background thread se bulao. */
    public static void trimCaches(Context c) {
        long limit = System.currentTimeMillis() - 7L * 24 * 3600 * 1000;
        for (File d : new File[]{inDir(c), tmpDir(c), outDir(c)}) {
            File[] fs = d.listFiles();
            if (fs == null) continue;
            for (File f : fs) if (f.lastModified() < limit) //noinspection ResultOfMethodCallIgnored
                f.delete();
        }
    }

    // ── names / sizes ────────────────────────────────────────────────────
    public static String name(Context c, Uri uri) {
        if ("file".equals(uri.getScheme()) && uri.getPath() != null) return new File(uri.getPath()).getName();
        File lf = asLocalFile(c, uri);                       // apni FileProvider ki file: binder query nahi
        if (lf != null) return lf.getName();
        String n = null;
        try (Cursor q = c.getContentResolver().query(uri, new String[]{OpenableColumns.DISPLAY_NAME}, null, null, null)) {
            if (q != null && q.moveToFirst()) n = q.getString(0);
        } catch (Exception ignored) {}
        if (n == null || n.isEmpty()) {
            String last = uri.getLastPathSegment();
            n = last == null ? "document.pdf" : last;
        }
        return n;
    }

    public static long size(Context c, Uri uri) {
        if ("file".equals(uri.getScheme()) && uri.getPath() != null) return new File(uri.getPath()).length();
        File lf = asLocalFile(c, uri);
        if (lf != null) return lf.length();
        try (Cursor q = c.getContentResolver().query(uri, new String[]{OpenableColumns.SIZE}, null, null, null)) {
            if (q != null && q.moveToFirst() && !q.isNull(0)) return q.getLong(0);
        } catch (Exception ignored) {}
        return 0L;
    }

    public static String human(long b) {
        if (b < 1024) return b + " B";
        if (b < 1024 * 1024) return String.format(Locale.US, "%.0f KB", b / 1024.0);
        if (b < 1024L * 1024 * 1024) return String.format(Locale.US, "%.1f MB", b / 1048576.0);
        return String.format(Locale.US, "%.1f GB", b / 1073741824.0);
    }

    public static String stripExt(String n) {
        int i = n.lastIndexOf('.');
        return i > 0 ? n.substring(0, i) : n;
    }

    public static String safeName(String n) {
        String s = n.replaceAll("[^\\p{L}\\p{N} ._-]", "").trim();
        return s.isEmpty() ? "document" : s;
    }

    /** cache/pdf_out me unique naam ki nayi file (kabhi overwrite nahi). */
    public static File newOut(Context c, String base) {
        String b = safeName(base);
        File f = new File(outDir(c), b + ".pdf");
        int i = 1;
        while (f.exists()) f = new File(outDir(c), b + " (" + (i++) + ").pdf");
        return f;
    }

    // ── uri <-> file ─────────────────────────────────────────────────────
    public static Uri fileUri(Context c, File f) {
        return FileProvider.getUriForFile(c, c.getPackageName() + ".fileprovider", f);
    }

    /** Local File agar uri hamari hi FileProvider/file:// ki hai, warna null. */
    public static File asLocalFile(Context c, Uri uri) {
        if ("file".equals(uri.getScheme()) && uri.getPath() != null) return new File(uri.getPath());
        if ((c.getPackageName() + ".fileprovider").equals(uri.getAuthority())) {
            List<String> seg = uri.getPathSegments();
            if (seg.size() >= 2) {
                String root = seg.get(0);
                StringBuilder rest = new StringBuilder();
                for (int i = 1; i < seg.size(); i++) { if (i > 1) rest.append('/'); rest.append(seg.get(i)); }
                File base = null;
                if ("cache".equals(root)) base = c.getCacheDir();
                else if ("files".equals(root)) base = c.getFilesDir();
                if (base != null) {
                    File f = new File(base, rest.toString());
                    if (f.exists()) return f;
                }
            }
        }
        return null;
    }

    public static InputStream open(Context c, Uri uri) throws IOException {
        InputStream in = c.getContentResolver().openInputStream(uri);
        if (in == null) throw new IOException("Cannot open " + uri);
        return in;
    }

    /**
     * Uri ko cache/pdf_in me copy karta hai (agar pehle se local file hai to wahi lauta deta hai).
     * Content URI ke liye copy ka naam (uri-hash, size, last-modified) se bante hain: same file dobara
     * kholo to poori copy dobara nahi hoti. Size ya last-modified pata na ho to purani tarah har baar copy
     * (galat stale file dikhne se bachne ke liye).
     */
    public static File toLocalFile(Context c, Uri uri) throws IOException {
        File local = asLocalFile(c, uri);
        if (local != null) return local;
        long size = size(c, uri);
        long mtime = lastModified(c, uri);
        String nm = safeName(stripExt(name(c, uri)));
        File out;
        if (size > 0 && mtime > 0) {
            out = new File(inDir(c), "u" + Long.toHexString(fnv64(uri.toString())) + "_" + size + "_" + mtime + "_" + nm + ".pdf");
            if (out.isFile() && out.length() == size) {
                //noinspection ResultOfMethodCallIgnored
                out.setLastModified(System.currentTimeMillis());     // 7-din trim se bachao
                return out;
            }
        } else {
            out = new File(inDir(c), System.nanoTime() + "_" + nm + ".pdf");
        }
        File tmp = new File(inDir(c), out.getName() + "." + System.nanoTime() + ".part");
        try (InputStream in = open(c, uri); OutputStream os = new FileOutputStream(tmp)) {
            copy(in, os);
        } catch (IOException | RuntimeException e) {
            //noinspection ResultOfMethodCallIgnored
            tmp.delete();
            throw e;
        }
        if (!tmp.renameTo(out)) {                                    // rename fail: tmp hi use karo
            return tmp;
        }
        return out;
    }

    private static long fnv64(String s) {
        long h = 0xcbf29ce484222325L;
        for (int i = 0; i < s.length(); i++) { h ^= s.charAt(i); h *= 0x100000001b3L; }
        return h;
    }

    /** Provider se last-modified (ms). Pata na chale to 0. */
    private static long lastModified(Context c, Uri uri) {
        try {
            String col = null;
            long mult = 1L;
            if (android.provider.DocumentsContract.isDocumentUri(c, uri)) {
                col = android.provider.DocumentsContract.Document.COLUMN_LAST_MODIFIED;
            } else if ("media".equals(uri.getAuthority())) {
                col = MediaStore.MediaColumns.DATE_MODIFIED;       // seconds
                mult = 1000L;
            }
            if (col == null) return 0L;
            try (Cursor q = c.getContentResolver().query(uri, new String[]{col}, null, null, null)) {
                if (q != null && q.moveToFirst() && !q.isNull(0)) return q.getLong(0) * mult;
            }
        } catch (Exception ignored) {}
        return 0L;
    }

    public static void copy(InputStream in, OutputStream out) throws IOException {
        byte[] buf = new byte[64 * 1024];
        int n;
        while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
    }

    public static void copyFile(File src, File dst) throws IOException {
        try (InputStream in = new FileInputStream(src); OutputStream os = new FileOutputStream(dst)) {
            copy(in, os);
        }
    }

    public static boolean looksLikePdf(Context c, Uri uri) {
        try (InputStream in = open(c, uri)) {
            byte[] h = new byte[5];
            int n = in.read(h);
            return n == 5 && h[0] == '%' && h[1] == 'P' && h[2] == 'D' && h[3] == 'F' && h[4] == '-';
        } catch (Exception e) {
            return false;
        }
    }

    // ── save to Downloads ────────────────────────────────────────────────
    /** File ko public Downloads me save karta hai. Naya Uri (Q+) ya file Uri lauta hai. */
    public static Uri saveToDownloads(Context c, File src, String displayName) throws IOException {
        String n = displayName.toLowerCase(Locale.ROOT).endsWith(".pdf") ? displayName : displayName + ".pdf";
        if (Build.VERSION.SDK_INT >= 29) {
            ContentResolver r = c.getContentResolver();
            ContentValues v = new ContentValues();
            v.put(MediaStore.MediaColumns.DISPLAY_NAME, n);
            v.put(MediaStore.MediaColumns.MIME_TYPE, MIME_PDF);
            v.put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS + "/CallX");
            v.put(MediaStore.MediaColumns.IS_PENDING, 1);
            Uri u = r.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, v);
            if (u == null) throw new IOException("MediaStore insert failed");
            try (InputStream in = new FileInputStream(src); OutputStream os = r.openOutputStream(u)) {
                if (os == null) throw new IOException("openOutputStream null");
                copy(in, os);
            } catch (IOException e) {
                r.delete(u, null, null);
                throw e;
            }
            ContentValues done = new ContentValues();
            done.put(MediaStore.MediaColumns.IS_PENDING, 0);
            r.update(u, done, null, null);
            return u;
        }
        File dir = new File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS), "CallX");
        if (!dir.exists() && !dir.mkdirs()) throw new IOException("Cannot create Downloads/CallX");
        File dst = new File(dir, n);
        int i = 1;
        while (dst.exists()) dst = new File(dir, stripExt(n) + " (" + (i++) + ").pdf");
        copyFile(src, dst);
        return Uri.fromFile(dst);
    }

    // ── share ────────────────────────────────────────────────────────────
    public static Intent shareIntent(Context c, List<Uri> uris) {
        Intent i;
        if (uris.size() == 1) {
            i = new Intent(Intent.ACTION_SEND);
            i.putExtra(Intent.EXTRA_STREAM, uris.get(0));
        } else {
            i = new Intent(Intent.ACTION_SEND_MULTIPLE);
            i.putParcelableArrayListExtra(Intent.EXTRA_STREAM, new ArrayList<>(uris));
        }
        i.setType(MIME_PDF);
        i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
        return Intent.createChooser(i, null);
    }

    // ── recents (SharedPreferences, ek line per file) ───────────────────
    private static final String PREFS = "pdf_recents";
    private static final String KEY = "list";
    private static final int MAX_RECENTS = 40;

    public static synchronized void addRecent(Context c, Uri uri, String name, long size) {
        try {
            SharedPreferences sp = c.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
            String old = sp.getString(KEY, "");
            StringBuilder sb = new StringBuilder();
            sb.append(uri).append('\t').append(name.replace('\t', ' ').replace('\n', ' '))
              .append('\t').append(size).append('\t').append(System.currentTimeMillis()).append('\n');
            int kept = 1;
            for (String line : old.split("\n")) {
                if (line.isEmpty() || line.startsWith(uri.toString() + "\t")) continue;
                if (kept++ >= MAX_RECENTS) break;
                sb.append(line).append('\n');
            }
            sp.edit().putString(KEY, sb.toString()).apply();
        } catch (Exception ignored) {}
    }

    private static final class Rec {
        final Uri uri; final String raw, name; final long size, time; final File local;
        java.util.concurrent.Future<Boolean> ok;      // sirf content URI ke liye
        Rec(Uri u, String raw, String name, long size, long time, File local) {
            this.uri = u; this.raw = raw; this.name = name; this.size = size; this.time = time; this.local = local;
        }
    }

    /**
     * Recent PDFs: pehle hamari apni (picked/generated), phir MediaStore. Background thread par bulao.
     * Content URIs ka "khul sakti hai?" check ab parallel (PdfExec.CHECK) — pehle ek ke baad ek stream khulti thi.
     */
    public static List<PdfItem> loadRecents(Context c, int limit) {
        List<PdfItem> out = new ArrayList<>();
        java.util.HashSet<String> seen = new java.util.HashSet<>();
        try {
            String s = c.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(KEY, "");
            final Context app = c.getApplicationContext();
            List<Rec> recs = new ArrayList<>();
            for (String line : s.split("\n")) {
                if (line.isEmpty()) continue;
                String[] p = line.split("\t");
                if (p.length < 4) continue;
                final Uri u = Uri.parse(p[0]);
                File lf = asLocalFile(c, u);
                if (lf != null && !lf.exists()) continue;
                long sz = 0, t = 0;
                try { sz = Long.parseLong(p[2]); t = Long.parseLong(p[3]); } catch (NumberFormatException ignored) {}
                Rec r = new Rec(u, p[0], p[1], sz, t, lf);
                if (lf == null) r.ok = PdfExec.CHECK.submit(() -> canOpen(app, u));
                recs.add(r);
            }
            for (Rec r : recs) {
                if (r.ok != null) {
                    boolean good;
                    try { good = r.ok.get(); } catch (Exception e) { good = false; }
                    if (!good) continue;
                }
                if (seen.add(r.raw)) out.add(new PdfItem(r.uri, r.name, r.local != null ? r.local.length() : r.size, r.time));
                if (out.size() >= limit) return out;
            }
        } catch (Exception ignored) {}
        try {
            Uri files = MediaStore.Files.getContentUri("external");
            String[] proj = {MediaStore.Files.FileColumns._ID, MediaStore.Files.FileColumns.DISPLAY_NAME,
                    MediaStore.Files.FileColumns.SIZE, MediaStore.Files.FileColumns.DATE_MODIFIED};
            try (Cursor q = c.getContentResolver().query(files, proj,
                    MediaStore.Files.FileColumns.MIME_TYPE + "=?", new String[]{MIME_PDF},
                    MediaStore.Files.FileColumns.DATE_MODIFIED + " DESC")) {
                while (q != null && q.moveToNext() && out.size() < limit) {
                    Uri u = android.content.ContentUris.withAppendedId(files, q.getLong(0));
                    if (seen.add(u.toString())) out.add(new PdfItem(u, q.getString(1), q.getLong(2), q.getLong(3) * 1000L));
                }
            }
        } catch (Exception ignored) { /* permission na ho to sirf apni list dikhegi */ }
        return out;
    }

    private static boolean canOpen(Context c, Uri u) {
        try (InputStream in = c.getContentResolver().openInputStream(u)) {
            return in != null;
        } catch (Exception e) {
            return false;
        }
    }
}
