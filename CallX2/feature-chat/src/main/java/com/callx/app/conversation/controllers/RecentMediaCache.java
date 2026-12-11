package com.callx.app.conversation.controllers;

import android.content.Context;
import android.database.ContentObserver;
import android.os.Handler;
import android.os.Looper;
import android.provider.MediaStore;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Process-level cache for the attach sheet's Recents data (first page + folder list), keyed by
 * media-type filter. Replaces the per-open MediaStore queries + the per-open ContentObserver:
 *
 *  - ONE app-lifetime ContentObserver bumps {@link #version()} whenever MediaStore changes.
 *  - A cache entry is "fresh" while its recorded version == current version.
 *  - Stale entries are still handed out (stale-while-revalidate): the sheet paints them instantly
 *    and the binder revalidates in the background, so the grid is never empty on open.
 *
 * Holds only Uris/strings (RecentMediaLoader.Item / Folder) — never an Activity or View.
 * Items/Folders are immutable after creation, so sharing the lists across opens is safe.
 */
final class RecentMediaCache {

    /** First-page size; must match AttachSheetRecentMediaBinder.RECENT_MEDIA_LIMIT. */
    static final int FIRST_PAGE = 60;
    /** How many thumbnails Glide pre-decodes ahead of the first open. */
    static final int PRELOAD_THUMBS = 24;

    private static final class Entry<T> {
        final T value;
        final long version;
        Entry(T value, long version) { this.value = value; this.version = version; }
    }

    /** Upper bound for the cached list (the grid cascades up to ~600; this leaves headroom). */
    private static final int MAX_CACHED = 1500;

    private static final class PageEntry {
        final List<RecentMediaLoader.Item> items;   // immutable snapshot: replaced (copy-on-write) on append
        final long version;
        final boolean exhausted;                    // library fully loaded
        PageEntry(List<RecentMediaLoader.Item> items, long version, boolean exhausted) {
            this.items = items; this.version = version; this.exhausted = exhausted;
        }
    }

    private static final Object LOCK = new Object();
    private static final Map<Integer, PageEntry> pages = new HashMap<>();
    private static final Map<Integer, Entry<List<RecentMediaLoader.Folder>>> folders = new HashMap<>();
    private static volatile long version = 1L;
    private static boolean observing;
    private static volatile Context appCtx;
    /** Bit per mediaTypes: disk snapshot already attempted this process (read at most once). */
    private static int diskTried;
    /** Same, for the folder snapshot (read lazily, only when folders are asked for). */
    private static int diskFoldersTried;

    private RecentMediaCache() {}

    private static volatile int lowEnd = -1; // -1 unknown, 0 no, 1 yes

    /**
     * Low-RAM / small-heap device: the sheet then loads and pre-decodes less (shorter cascade, fewer
     * preloaded thumbs, smaller view cache) so it never fights the rest of the app for memory/IO.
     */
    static boolean lowEnd(Context ctx) {
        int v = lowEnd;
        if (v < 0) {
            boolean low = false;
            try {
                android.app.ActivityManager am = (android.app.ActivityManager)
                        ctx.getApplicationContext().getSystemService(Context.ACTIVITY_SERVICE);
                if (am != null) low = am.isLowRamDevice() || am.getMemoryClass() <= 128;
            } catch (Throwable ignored) { }
            v = low ? 1 : 0;
            lowEnd = v;
        }
        return v == 1;
    }

    /** How many thumbs the prewarm pool pre-decodes ahead of the first open. */
    static int preloadThumbs(Context ctx) { return lowEnd(ctx) ? PRELOAD_THUMBS / 2 : PRELOAD_THUMBS; }

    /** Registers the single app-lifetime MediaStore observer (idempotent, cheap after the first call). */
    static void ensureObserver(Context ctx) {
        if (appCtx == null && ctx != null) appCtx = ctx.getApplicationContext();
        synchronized (LOCK) {
            if (observing) return;
            Context app = ctx.getApplicationContext();
            ContentObserver obs = new ContentObserver(new Handler(Looper.getMainLooper())) {
                @Override public void onChange(boolean selfChange) { version++; }
            };
            try {
                app.getContentResolver().registerContentObserver(
                        MediaStore.Images.Media.EXTERNAL_CONTENT_URI, true, obs);
                app.getContentResolver().registerContentObserver(
                        MediaStore.Video.Media.EXTERNAL_CONTENT_URI, true, obs);
                observing = true;
            } catch (Exception ignored) { /* no access yet — retried on the next call */ }
        }
    }

    static long version() { return version; }

    /** Permission changed / partial-access re-pick: force every entry stale. */
    static void invalidate() { version++; }

    /**
     * Everything loaded so far for the "Recents" view of this media-type filter (first page PLUS the
     * pages the paging cascade added; may be stale), or null. Never mutated after being returned.
     */
    static List<RecentMediaLoader.Item> firstPage(int mediaTypes) {
        synchronized (LOCK) {
            PageEntry e = pages.get(mediaTypes);
            if (e != null) return e.items;
        }
        loadPageFromDisk(mediaTypes);
        synchronized (LOCK) {
            PageEntry e = pages.get(mediaTypes);
            return e != null ? e.items : null;
        }
    }

    /**
     * Cold start: seeds the in-memory cache from the on-disk snapshot ONCE per process. The seeded
     * entries carry version 0 (always stale), so the normal revalidate query still runs and replaces
     * them. Never overwrites an entry a live query already produced.
     */
    static void loadFromDisk(int mediaTypes) {
        loadPageFromDisk(mediaTypes);
        loadFoldersFromDisk(mediaTypes);
    }

    /** Page snapshot only: the first-page path (tap / pool) never waits on the folder file. */
    private static void loadPageFromDisk(int mediaTypes) {
        final Context c = appCtx;
        if (c == null) return;
        final int bit = 1 << (mediaTypes & 3);
        synchronized (LOCK) {
            if ((diskTried & bit) != 0) return;
            diskTried |= bit;
        }
        List<RecentMediaLoader.Item> items = RecentMediaDiskCache.readPage(c, mediaTypes);
        synchronized (LOCK) {
            if (items != null && !items.isEmpty() && !pages.containsKey(mediaTypes)) {
                pages.put(mediaTypes, new PageEntry(items, 0L, items.size() < FIRST_PAGE));
            }
        }
    }

    private static void loadFoldersFromDisk(int mediaTypes) {
        final Context c = appCtx;
        if (c == null) return;
        final int bit = 1 << (mediaTypes & 3);
        synchronized (LOCK) {
            if ((diskFoldersTried & bit) != 0) return;
            diskFoldersTried |= bit;
        }
        List<RecentMediaLoader.Folder> fl = RecentMediaDiskCache.readFolders(c, mediaTypes);
        synchronized (LOCK) {
            if (fl != null && !fl.isEmpty() && !folders.containsKey(mediaTypes)) {
                folders.put(mediaTypes, new Entry<>(fl, 0L));
            }
        }
    }

    /** True when the cached list already contains the whole library (no more paging needed). */
    static boolean exhausted(int mediaTypes) {
        synchronized (LOCK) {
            PageEntry e = pages.get(mediaTypes);
            return e != null && e.exhausted;
        }
    }

    static boolean firstPageFresh(int mediaTypes) {
        synchronized (LOCK) {
            PageEntry e = pages.get(mediaTypes);
            return e != null && e.version == version;
        }
    }

    /** Replaces the cached list with a fresh first page. @param versionAtLoad {@link #version()} read BEFORE the query. */
    static void putFirstPage(int mediaTypes, List<RecentMediaLoader.Item> items, long versionAtLoad) {
        if (items == null) return;
        synchronized (LOCK) {
            pages.put(mediaTypes, new PageEntry(items, versionAtLoad, items.size() < FIRST_PAGE));
        }
        persistPage(mediaTypes, items);
    }

    private static void persistPage(int mediaTypes, List<RecentMediaLoader.Item> items) {
        final Context c = appCtx;
        if (c == null || items.isEmpty()) return;
        try { RecentMediaDiskCache.writePage(c, mediaTypes, items.size() > FIRST_PAGE ? items.subList(0, FIRST_PAGE) : items); }
        catch (Throwable ignored) { /* best effort */ }
    }

    /**
     * Extends the cached list with a page the grid just loaded. Accepted only if the cache still ends
     * at {@code expectedLast} and has not gone stale since {@code versionAtRequest} (keeps it gap-free).
     */
    static void appendPage(int mediaTypes, List<RecentMediaLoader.Item> more,
                           RecentMediaLoader.Item expectedLast, boolean exhausted, long versionAtRequest) {
        if (more == null || more.isEmpty()) return;
        synchronized (LOCK) {
            PageEntry e = pages.get(mediaTypes);
            if (e == null || e.items.isEmpty() || e.version != versionAtRequest || e.version != version) return;
            if (e.items.size() >= MAX_CACHED) return;
            if (expectedLast == null || !e.items.get(e.items.size() - 1).uri.equals(expectedLast.uri)) return;
            java.util.ArrayList<RecentMediaLoader.Item> merged = new java.util.ArrayList<>(e.items.size() + more.size());
            merged.addAll(e.items);
            merged.addAll(more);
            pages.put(mediaTypes, new PageEntry(merged, e.version, exhausted));
        }
    }

    static List<RecentMediaLoader.Folder> folders(int mediaTypes) {
        loadFoldersFromDisk(mediaTypes);
        synchronized (LOCK) {
            Entry<List<RecentMediaLoader.Folder>> e = folders.get(mediaTypes);
            return e != null ? e.value : null;
        }
    }

    static boolean foldersFresh(int mediaTypes) {
        synchronized (LOCK) {
            Entry<List<RecentMediaLoader.Folder>> e = folders.get(mediaTypes);
            return e != null && e.version == version;
        }
    }

    static void putFolders(int mediaTypes, List<RecentMediaLoader.Folder> list, long versionAtLoad) {
        if (list == null) return;
        synchronized (LOCK) { folders.put(mediaTypes, new Entry<>(list, versionAtLoad)); }
        final Context c = appCtx;
        if (c != null) {
            try { RecentMediaDiskCache.writeFolders(c, mediaTypes, list); } catch (Throwable ignored) { /* best effort */ }
        }
    }

    /**
     * Background warm-up (call OFF the main thread, only when media access is granted):
     * loads the first page and the folder list if they are not fresh yet.
     */
    static void warm(Context ctx, int mediaTypes) {
        warmFirstPage(ctx, mediaTypes);
        warmFolders(ctx, mediaTypes);
    }

    /** First page only — run on the priority thread so it never waits behind the folder scan. */
    static void warmFirstPage(Context ctx, int mediaTypes) {
        ensureObserver(ctx);
        loadPageFromDisk(mediaTypes); // off-main disk seed so the main-thread open path never reads the file
        loadFoldersFromDisk(mediaTypes); // also off-main (after the page, which is what a tap waits for)
        try {
            if (!firstPageFresh(mediaTypes)) {
                long v = version;
                putFirstPage(mediaTypes, RecentMediaLoader.loadPageAfter(
                        ctx, null, FIRST_PAGE, RecentMediaLoader.FILTER_ALL, mediaTypes), v);
            }
        } catch (Throwable ignored) { /* odd OEM provider: the sheet just loads on open as before */ }
    }

    /** Folder list only — background thread. */
    static void warmFolders(Context ctx, int mediaTypes) {
        ensureObserver(ctx);
        try {
            if (!foldersFresh(mediaTypes)) {
                long v = version;
                putFolders(mediaTypes, RecentMediaLoader.loadFolders(ctx, mediaTypes), v);
            }
        } catch (Throwable ignored) { /* odd OEM provider: the sheet just loads on open as before */ }
    }
}
