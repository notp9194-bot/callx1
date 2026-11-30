package com.callx.app.conversation;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import com.callx.app.models.Message;

import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;
import java.util.TimeZone;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Date-separator helpers for the chat paging pipeline.
 *
 * PERF: no Calendar, no per-item lock. All zone/locale/year dependent state lives in one immutable
 * {@link Zone} snapshot read through a volatile field; {@link #refresh()} (throttled) swaps it when
 * the timezone, locale or year changes. Day keys are cached on each Message ({@link #dayKeyOf}),
 * absolute labels and separator rows are cached per day inside the snapshot, and "Today"/"Yesterday"
 * are resolved at bind time so they are never stale.
 */
final class PagingDateLabels {

    private static final long DAY_MS = 86_400_000L;
    private static final long RECHECK_MS = 2_000L;
    private static final int MAX_LABELS = 128;
    private static final int MAX_SEPS = 256;
    private static final AtomicInteger EPOCHS = new AtomicInteger();

    private static final class Zone {
        final TimeZone tz;
        final Locale loc;
        final int year;
        final int epoch = EPOCHS.incrementAndGet();
        final SimpleDateFormat fmtShort;   // guarded by this
        final SimpleDateFormat fmtLong;    // guarded by this
        final ConcurrentHashMap<Long, String> labels = new ConcurrentHashMap<>(64);
        final ConcurrentHashMap<Long, Message> seps = new ConcurrentHashMap<>(64);

        Zone(TimeZone tz, Locale loc, int year) {
            this.tz = tz;
            this.loc = loc;
            this.year = year;
            fmtShort = new SimpleDateFormat("d MMM", loc);
            fmtShort.setTimeZone(tz);
            fmtLong = new SimpleDateFormat("d MMM yyyy", loc);
            fmtLong.setTimeZone(tz);
        }
    }

    private static volatile Zone sZone = newZone();
    private static volatile long sCheckedAt = android.os.SystemClock.elapsedRealtime();

    private PagingDateLabels() { }

    private static Zone newZone() {
        final TimeZone tz = TimeZone.getDefault();
        final long now = System.currentTimeMillis();
        return new Zone(tz, Locale.getDefault(),
                yearOfDay(Math.floorDiv(now + tz.getOffset(now), DAY_MS)));
    }

    /**
     * Call once per batch (a Paging generation, the warm seed, a sticky-header tick), NOT per item.
     * Throttled; swaps the snapshot when timezone / locale / current year changed.
     */
    static void refresh() {
        final long now = android.os.SystemClock.elapsedRealtime();
        if (now - sCheckedAt < RECHECK_MS) return;
        sCheckedAt = now;
        final Zone z = sZone;
        final TimeZone tz = TimeZone.getDefault();
        final Locale loc = Locale.getDefault();
        final long wall = System.currentTimeMillis();
        final int year = yearOfDay(Math.floorDiv(wall + tz.getOffset(wall), DAY_MS));
        if (year != z.year || !tz.getID().equals(z.tz.getID()) || !loc.equals(z.loc)) {
            sZone = new Zone(tz, loc, year);
        }
    }

    /** Same as {@link #refresh()} but bypasses the throttle (date/timezone/time-set broadcasts, onResume). */
    static void refreshNow() {
        sCheckedAt = 0L;
        refresh();
    }

    /** Local day number of "now". */
    static long todayKey() {
        return dayKey(System.currentTimeMillis());
    }

    /** Local-timezone day number. Lock-free, allocation-free. */
    static long dayKey(long ts) {
        return Math.floorDiv(ts + sZone.tz.getOffset(ts), DAY_MS);
    }

    /**
     * Local day number of {@code m.timestamp}, memoized on the Message (valid for the current zone
     * epoch). Computed off-main at model-build time, so the separator pass is a field read.
     * Returns Long.MIN_VALUE when the message has no timestamp.
     */
    static long dayKeyOf(@NonNull Message m) {
        final Zone z = sZone;
        if (m.dayKeyEpoch == z.epoch) return m.dayKey;
        final Long ts = m.timestamp;
        if (ts == null) return Long.MIN_VALUE;
        final long k = Math.floorDiv(ts + z.tz.getOffset(ts), DAY_MS);
        m.dayKey = k;
        m.dayKeyEpoch = z.epoch;
        return k;
    }

    /** Proleptic Gregorian year of a local day number (Hinnant civil_from_days), allocation-free. */
    private static int yearOfDay(long z) {
        z += 719468L;
        final long era = Math.floorDiv(z, 146097L);
        final long doe = z - era * 146097L;
        final long yoe = (doe - doe / 1460 + doe / 36524 - doe / 146096) / 365;
        long y = yoe + era * 400;
        final long doy = doe - (365 * yoe + yoe / 4 - yoe / 100);
        final long mp = (5 * doy + 2) / 153;
        final long m = mp < 10 ? mp + 3 : mp - 9;
        if (m <= 2) y++;
        return (int) y;
    }

    /** Absolute (never "Today"/"Yesterday") label for the day containing ts; cached per day. */
    @NonNull
    static String absoluteLabel(long ts) {
        final Zone z = sZone;
        final long key = Math.floorDiv(ts + z.tz.getOffset(ts), DAY_MS);
        String s = z.labels.get(key);
        if (s == null) {
            final SimpleDateFormat f = yearOfDay(key) == z.year ? z.fmtShort : z.fmtLong;
            synchronized (z) { s = f.format(new Date(ts)); }
            if (z.labels.size() >= MAX_LABELS) z.labels.clear();
            z.labels.put(key, s);
        }
        return s;
    }

    /** Label as shown right now: Today / Yesterday / absolute. */
    @NonNull
    static String displayLabel(long ts) {
        return resolve(dayKey(ts), absoluteLabel(ts));
    }

    /** Label for a separator row, resolved at call (bind) time. */
    @Nullable
    static String displayLabel(@NonNull Message sep) {
        if (sep.sepDayKey == Long.MIN_VALUE) return sep.text;
        return resolve(sep.sepDayKey, sep.text);
    }

    private static String resolve(long dayKey, @Nullable String absolute) {
        final long today = dayKey(System.currentTimeMillis());
        if (dayKey == today) return "Today";
        if (dayKey == today - 1) return "Yesterday";
        return absolute;
    }

    /**
     * Separator row for local day {@code key} ({@code firstTs} = first message of that day,
     * {@code prevTs} = message just before it, null = none). One cached instance per
     * (day, prevTimestamp): identical across paging generations, so no allocation and DiffUtil
     * sees the very same object.
     */
    @NonNull
    static Message separatorFor(long key, long firstTs, @Nullable Long prevTs) {
        final Zone z = sZone;
        final Message cached = z.seps.get(key);
        if (cached != null && java.util.Objects.equals(cached.prevTimestamp, prevTs)) return cached;
        final Message sep = new Message();
        sep.type = "date_separator";
        sep.messageId = "sep_" + key;
        sep.sepDayKey = key;
        sep.text = absoluteLabel(firstTs);
        sep.prevTimestamp = prevTs;
        if (z.seps.size() >= MAX_SEPS) z.seps.clear();
        z.seps.put(key, sep);
        return sep;
    }
}
