package com.callx.app.utils;

import android.content.Context;
import android.content.SharedPreferences;
import android.text.TextUtils;
import android.util.Base64;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * DraftStore — the ONE draft store for every chat surface (1:1, group, group topic).
 *
 * v1399: ONE SMALL FILE PER DRAFT (filesDir/chat_drafts/&lt;b64(key)&gt;.txt) + an in-memory map, instead of one
 * SharedPreferences XML. SharedPreferences rewrote the WHOLE file (every chat's draft) on every save; now a save
 * writes only that chat's few bytes. Old "callx_drafts" prefs and Room's dropped chats.draft column are migrated in.
 *
 *   warm(ctx)              — loads every draft into memory on IO, once per process (call before inflate).
 *   get(ctx, key)          — in-memory read (waits for the load only if warm() hasn't finished).
 *   saveAsync / clearAsync — memory updated at once (so a quick re-open sees it); the file write runs on a
 *                            background queue and is COALESCED per key (only the latest value is written).
 *   save / clear           — synchronous (Room migration, legacy callers).
 */
public final class DraftStore {

    private static final String LEGACY_PREFS = "callx_drafts";
    private static final String DIR_NAME = "chat_drafts";
    private static final String EXT = ".txt";

    private DraftStore() {}

    private static final java.util.concurrent.atomic.AtomicBoolean WARMED =
            new java.util.concurrent.atomic.AtomicBoolean(false);
    private static final ConcurrentHashMap<String, String> CACHE = new ConcurrentHashMap<>();
    private static final Set<String> DIRTY = ConcurrentHashMap.newKeySet();
    private static final Object LOAD_LOCK = new Object();
    private static final Object IO_LOCK = new Object();
    private static volatile boolean loaded;
    private static volatile File dir;

    // Serial queue on top of the shared pool (no extra thread).
    private static final ArrayDeque<Runnable> QUEUE = new ArrayDeque<>();
    private static boolean draining;

    /** Loads all drafts into memory on IO, at most ONCE per process. */
    public static void warm(Context context) {
        if (context == null || !WARMED.compareAndSet(false, true)) return;
        final Context app = context.getApplicationContext();
        AppBgExecutor.execute(() -> { ensureLoaded(app); pruneStale(); });
    }

    private static final long STALE_MS = 90L * 24 * 60 * 60 * 1000;

    /** Background, once per process: drafts of long-dead chats are dropped so the folder never grows forever. */
    private static void pruneStale() {
        final File d = dir;
        if (d == null) return;
        final File[] files = d.listFiles();
        if (files == null) return;
        final long cutoff = System.currentTimeMillis() - STALE_MS;
        for (File f : files) {
            if (f.getName().endsWith(EXT) && f.lastModified() < cutoff) {
                final String key = keyOf(f.getName());
                if (key != null) CACHE.remove(key);
                //noinspection ResultOfMethodCallIgnored
                f.delete();
            }
        }
    }

    /** Draft load karo — koi draft na ho to null. */
    public static String get(Context context, String key) {
        if (context == null || TextUtils.isEmpty(key)) return null;
        if (!loaded) {
            // v1400: chat open must never wait for the whole drafts folder (listFiles + every file + Base64).
            // Memory wins; else read ONLY this chat's tiny file. The one-time legacy-prefs migration still
            // goes through the full (blocking) load, so old drafts are never missed.
            final String hit = CACHE.get(key);
            if (hit != null) return hit;
            final Context app = context.getApplicationContext();
            final File root = app.getFilesDir();
            final File dataDir = root.getParentFile();
            final boolean legacy = dataDir != null
                    && new File(new File(dataDir, "shared_prefs"), LEGACY_PREFS + ".xml").exists();
            if (!legacy) {
                final File f = new File(new File(root, DIR_NAME), fileName(key));
                final String v = f.isFile() ? readFile(f) : null;
                if (v == null || v.isEmpty()) return CACHE.get(key);
                final String prev = CACHE.putIfAbsent(key, v);   // a newer in-memory value always wins
                return prev != null ? prev : v;
            }
        }
        ensureLoaded(context);
        return CACHE.get(key);
    }

    /** Async save (memory now, file later, coalesced). Khaali text = clear. */
    public static void saveAsync(Context context, final String key, String draft) {
        if (context == null || TextUtils.isEmpty(key)) return;
        ensureLoaded(context);
        if (!putMemory(key, draft)) return;          // unchanged -> no I/O at all
        if (DIRTY.add(key)) enqueue(() -> flushKey(key, false));
    }

    /** Async clear — message send ho jaane ke baad. */
    public static void clearAsync(Context context, String key) {
        saveAsync(context, key, null);
    }

    /** Synchronous save (Room migration, legacy callers). */
    public static void save(Context context, String key, String draft) {
        if (context == null || TextUtils.isEmpty(key)) return;
        ensureLoaded(context);
        if (putMemory(key, draft)) flushKey(key, true);
    }

    /** Synchronous clear. */
    public static void clear(Context context, String key) {
        save(context, key, null);
    }

    // ── internals ────────────────────────────────────────────────────────────

    /** @return true when the stored value actually changed. */
    private static boolean putMemory(String key, String draft) {
        if (TextUtils.isEmpty(draft)) return CACHE.remove(key) != null;
        final String old = CACHE.put(key, draft);
        return !draft.equals(old);
    }

    private static void flushKey(String key, boolean durable) {
        DIRTY.remove(key);                           // a newer change after this point re-queues itself
        final File d = dir;
        if (d == null) return;
        final File f = new File(d, fileName(key));
        synchronized (IO_LOCK) {
            final String v = CACHE.get(key);         // latest value wins (coalesced)
            if (v == null) {
                //noinspection ResultOfMethodCallIgnored
                f.delete();
                return;
            }
            final File tmp = new File(d, f.getName() + ".tmp");
            try (FileOutputStream out = new FileOutputStream(tmp)) {
                out.write(v.getBytes(StandardCharsets.UTF_8));
                if (durable) out.getFD().sync();   // v1400: rename is atomic; fsync only guards power loss, not process death
            } catch (Throwable t) {
                //noinspection ResultOfMethodCallIgnored
                tmp.delete();
                return;
            }
            if (!tmp.renameTo(f)) {
                //noinspection ResultOfMethodCallIgnored
                tmp.delete();
            }
        }
    }

    private static void enqueue(Runnable r) {
        synchronized (QUEUE) {
            QUEUE.add(r);
            if (draining) return;
            draining = true;
        }
        AppBgExecutor.execute(DraftStore::drain);
    }

    private static void drain() {
        while (true) {
            final Runnable r;
            synchronized (QUEUE) {
                r = QUEUE.poll();
                if (r == null) { draining = false; return; }
            }
            try { r.run(); } catch (Throwable ignored) { }
        }
    }

    private static void ensureLoaded(Context context) {
        if (loaded) return;
        synchronized (LOAD_LOCK) {
            if (loaded) return;
            final Context app = context.getApplicationContext();
            final File d = new File(app.getFilesDir(), DIR_NAME);
            //noinspection ResultOfMethodCallIgnored
            d.mkdirs();
            final File[] files = d.listFiles();
            if (files != null) {
                for (File f : files) {
                    final String name = f.getName();
                    if (!name.endsWith(EXT)) {           // stale .tmp from a crash mid-write
                        //noinspection ResultOfMethodCallIgnored
                        f.delete();
                        continue;
                    }
                    final String key = keyOf(name);
                    final String v = readFile(f);
                    if (key != null && v != null && !v.isEmpty()) CACHE.putIfAbsent(key, v);   // memory (newer) wins
                }
            }
            dir = d;
            migrateLegacyPrefs(app);
            loaded = true;
        }
    }

    /** One-time: the old SharedPreferences store -> files, then the XML is deleted. */
    private static void migrateLegacyPrefs(Context app) {
        final File dataDir = app.getFilesDir().getParentFile();
        if (dataDir == null) return;
        final File xml = new File(new File(dataDir, "shared_prefs"), LEGACY_PREFS + ".xml");
        if (!xml.exists()) return;
        try {
            final SharedPreferences sp = app.getSharedPreferences(LEGACY_PREFS, Context.MODE_PRIVATE);
            for (Map.Entry<String, ?> e : sp.getAll().entrySet()) {
                final String k = e.getKey();
                final Object v = e.getValue();
                if (k == null || k.startsWith("__") || !(v instanceof String)) continue;   // internal flags
                final String s = (String) v;
                if (s.isEmpty() || CACHE.containsKey(k)) continue;                       // file wins
                CACHE.put(k, s);
                flushKey(k, true);
            }
            sp.edit().clear().commit();
        } catch (Throwable ignored) {
            return;   // retried next process
        }
        //noinspection ResultOfMethodCallIgnored
        xml.delete();
    }

    private static String fileName(String key) {
        return Base64.encodeToString(key.getBytes(StandardCharsets.UTF_8),
                Base64.URL_SAFE | Base64.NO_WRAP | Base64.NO_PADDING) + EXT;
    }

    private static String keyOf(String fileName) {
        try {
            final String b64 = fileName.substring(0, fileName.length() - EXT.length());
            return new String(Base64.decode(b64, Base64.URL_SAFE | Base64.NO_WRAP | Base64.NO_PADDING),
                    StandardCharsets.UTF_8);
        } catch (Throwable t) {
            return null;
        }
    }

    private static String readFile(File f) {
        final long len = f.length();
        if (len <= 0 || len > 256 * 1024) return null;
        final byte[] buf = new byte[(int) len];
        try (FileInputStream in = new FileInputStream(f)) {
            int off = 0;
            while (off < buf.length) {
                final int r = in.read(buf, off, buf.length - off);
                if (r < 0) break;
                off += r;
            }
            return new String(buf, 0, off, StandardCharsets.UTF_8);
        } catch (Throwable t) {
            return null;
        }
    }
}
