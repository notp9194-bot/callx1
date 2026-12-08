package com.callx.app.utils;

import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;
import java.util.TimeZone;

/**
 * FastTime — the ONE timestamp formatter for chat bubbles, chats tab, groups list and calls tab.
 *
 * Design (hot path = a list bind during fast scroll):
 *  - Minute-bucketed, direct-mapped cache of IMMUTABLE entries → lock-free, wait-free reads, zero allocation,
 *    no Long boxing, thread-safe by safe publication (final fields).
 *  - One global epoch: a timezone / time / locale change bumps it and every pattern is invalidated at once.
 *  - Hit counting is OFF unless diagnostics asked for stats — a shared counter written from many threads on every
 *    bind causes cache-line contention, so the hot path performs no shared writes at all.
 *  - Formatter work happens only on a miss, under one lock, with a reused Date. prewarm() pays the one-time
 *    SimpleDateFormat/locale class-init cost off the main thread at app start.
 *
 * Patterns: TIME "h:mm a" (7:30 PM, no leading zero), DATE_TIME "dd MMM, h:mm a", TIME_EDITED "h:mm a  ✏️ edited".
 */
public final class FastTime {

    private static final int P_TIME = 0, P_DATE_TIME = 1, P_EDITED = 2, PATTERNS = 3;
    private static final int SLOTS = 512, MASK = SLOTS - 1;
    private static final String EDITED_SUFFIX = "  \u270F\uFE0F edited";

    private static final class Entry {
        final long minute; final int epoch; final String text;
        Entry(long m, int e, String t) { minute = m; epoch = e; text = t; }
    }

    private static final Entry[][] sSlots = new Entry[PATTERNS][SLOTS];
    private static volatile int sEpoch = 0;

    private static final Object LOCK = new Object();
    private static final SimpleDateFormat sTimeFmt = new SimpleDateFormat("h:mm a", Locale.getDefault());
    private static final SimpleDateFormat sDateTimeFmt = new SimpleDateFormat("dd MMM, h:mm a", Locale.getDefault());
    private static final Date sDate = new Date();

    // diagnostics (gated)
    private static volatile boolean sStats = false;
    private static int sHits, sMisses;

    private FastTime() {}

    /** "7:30 PM" */
    public static String time(long epochMs) { return get(P_TIME, epochMs); }

    /** "08 Dec, 7:30 PM" */
    public static String dateTime(long epochMs) { return get(P_DATE_TIME, epochMs); }

    /** "7:30 PM  ✏️ edited" */
    public static String timeEdited(long epochMs) { return get(P_EDITED, epochMs); }

    private static String get(int p, long epochMs) {
        final long minute = epochMs / 60_000L;
        final int i = (int) (minute & MASK);
        final Entry e = sSlots[p][i];
        if (e != null && e.minute == minute && e.epoch == sEpoch) {
            if (sStats) sHits++;
            return e.text;
        }
        return miss(p, i, minute, epochMs);
    }

    private static String miss(int p, int i, long minute, long epochMs) {
        if (sStats) sMisses++;
        final int epoch = sEpoch;
        final String r;
        if (p == P_EDITED) {
            r = time(epochMs) + EDITED_SUFFIX;
        } else {
            synchronized (LOCK) {
                final SimpleDateFormat f = p == P_TIME ? sTimeFmt : sDateTimeFmt;
                f.setTimeZone(TimeZone.getDefault());
                sDate.setTime(epochMs);
                r = f.format(sDate);
            }
        }
        sSlots[p][i] = new Entry(minute, epoch, r);
        return r;
    }

    /** Timezone / time / locale changed: drop everything. */
    public static void invalidate() { sEpoch++; }

    /** Current epoch — adapters that keep their own derived strings compare this to know when to rebuild. */
    public static int epoch() { return sEpoch; }

    /** Call once from a background thread at startup: loads formatter/locale classes and fills "now". */
    public static void prewarm() {
        final long now = System.currentTimeMillis();
        time(now); dateTime(now); timeEdited(now);
    }

    // ── diagnostics ──
    public static int[] timeStats() {
        sStats = true;
        int n = 0; final int ep = sEpoch;
        final Entry[] a = sSlots[P_TIME];
        for (int i = 0; i < SLOTS; i++) { Entry e = a[i]; if (e != null && e.epoch == ep) n++; }
        return new int[]{sHits, sMisses, n, SLOTS};
    }
}
