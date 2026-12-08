package com.callx.app.chatlist;

import com.callx.app.utils.FastTime;

/**
 * ChatListTimeCache — v85 ultra-perf timestamp formatting cache.
 *
 * WHY THIS EXISTS
 * ───────────────
 * In the chat list, every visible row calls SimpleDateFormat.format() on every
 * bind to convert a lastMessageAt epoch → "7:30 PM" display string.
 *
 * SimpleDateFormat.format() is expensive for two reasons:
 *   1. It is internally synchronized (Java's Date/Calendar machinery uses a
 *      shared Calendar instance under the lock), so on a fast scroll that binds
 *      20 rows simultaneously it becomes a serialisation point.
 *   2. It runs non-trivial string parsing/calendar arithmetic every call.
 *
 * On a 60 FPS device this adds measurable jank — Telegram avoids it by caching
 * formatted time strings and only reformatting when the underlying minute changes.
 *
 * HOW IT WORKS
 * ────────────
 * Key = epochMs / 60_000L  (round down to the current minute), direct-mapped into a 512-slot array
 * of immutable entries: lock-free, allocation-free, no Long boxing on hits.
 *
 * v1185: pattern is "h:mm a" (no leading zero: "7:30 PM") — identical to the chat-screen bubble time.
 * Value = formatted time string, e.g. "7:30 AM".
 *
 * Because the key is minute-granular, two contacts whose last message landed in
 * the same minute share one cache entry. Cache size of 500 entries covers the
 * last ~8 hours of distinct minutes which is more than enough for any chat list.
 *
 * The single shared SimpleDateFormat instance is only accessed inside a
 * synchronized block, but that block is hit at most once per unique minute —
 * cache hits (the common case during scrolling) never acquire the lock.
 *
 * USAGE
 *   // in adapter onBind:
 *   String label = (when != null && when > 0)
 *           ? ChatListTimeCache.getFormatted(when) : "";
 */
public final class ChatListTimeCache {

    private ChatListTimeCache() {}

    /** "7:30 PM" — delegates to the shared lock-free {@link FastTime} cache. */
    public static String getFormatted(long epochMs) { return FastTime.time(epochMs); }

    /** "7:30 PM  ✏️ edited" */
    public static String getFormattedEdited(long epochMs) { return FastTime.timeEdited(epochMs); }

    /** Call on timezone / time / locale change. */
    public static void invalidate() { FastTime.invalidate(); }

    // ── ULTRA DIAGNOSTICS: live cache efficiency stats ────────────────────────
    public static final class CacheStats {
        public final int hits, misses, size, maxSize;
        CacheStats(int hits, int misses, int size, int maxSize) {
            this.hits = hits; this.misses = misses; this.size = size; this.maxSize = maxSize;
        }
        public double hitRatio() {
            int total = hits + misses;
            return total == 0 ? 1.0 : (double) hits / total;
        }
    }

    public static CacheStats getCacheStats() {
        int[] s = FastTime.timeStats();
        return new CacheStats(s[0], s[1], s[2], s[3]);
    }
}
