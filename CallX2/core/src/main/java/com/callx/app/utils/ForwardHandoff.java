package com.callx.app.utils;

import android.os.Bundle;

import androidx.annotation.Nullable;

import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * v1376: in-process handoff for big forward payloads. Keeps heavy extras (base64 thumbs, media-items JSON ...) out of
 * the startActivity() Binder transaction: the sender parks the Bundle here and passes only a tiny key in the Intent.
 * The receiver {@link #take}s it once. Entries are capped (8) so an abandoned handoff cannot leak.
 */
public final class ForwardHandoff {
    private ForwardHandoff() {}

    /** Above this many chars of String extras the handoff is used; below it a plain Intent is just as cheap. */
    public static final int THRESHOLD_CHARS = 8 * 1024;

    private static final ConcurrentHashMap<String, Bundle> MAP = new ConcurrentHashMap<>();
    private static final AtomicInteger SEQ = new AtomicInteger();

    /** Rough payload size: total length of all String extras. */
    public static int approxChars(@Nullable Bundle b) {
        if (b == null) return 0;
        int n = 0;
        for (String k : b.keySet()) {
            final Object v = b.get(k);
            if (v instanceof String) n += ((String) v).length();
            else if (v instanceof java.util.ArrayList) {          // v1378: multi-forward String lists count too
                for (Object o : (java.util.ArrayList<?>) v) if (o instanceof String) n += ((String) o).length();
            }
        }
        return n;
    }

    /** Extras above this many chars (or any String list) are parked in-process instead of crossing the Binder. */
    private static final int HEAVY_STRING_CHARS = 512;

    /**
     * v1378: moves the heavy extras (long Strings, String lists) of {@code i} into the in-process handoff and leaves
     * the small ones (ids, names, flags) on the Intent, plus one "forwardHandoffKey". No-op for small payloads.
     * Works for any target activity; the target calls {@link #merge(Intent)} first thing.
     */
    public static void offload(android.content.Intent i) {
        final Bundle all = i.getExtras();
        if (approxChars(all) <= THRESHOLD_CHARS) return;
        final Bundle heavy = new Bundle();
        for (String k : all.keySet()) {
            final Object v = all.get(k);
            if (v instanceof String && ((String) v).length() > HEAVY_STRING_CHARS) {
                heavy.putString(k, (String) v);
            } else if (v instanceof java.util.ArrayList && !((java.util.ArrayList<?>) v).isEmpty()
                    && ((java.util.ArrayList<?>) v).get(0) instanceof String) {
                @SuppressWarnings("unchecked") final java.util.ArrayList<String> l = (java.util.ArrayList<String>) v;
                heavy.putStringArrayList(k, l);
            }
        }
        for (String k : heavy.keySet()) i.removeExtra(k);
        i.putExtra("forwardHandoffKey", put(heavy));
    }

    /** Target side: restores what {@link #offload} parked into the intent's extras. Safe to call always. */
    public static void merge(@Nullable android.content.Intent i) {
        if (i == null) return;
        final String key = i.getStringExtra("forwardHandoffKey");
        if (key == null) return;
        final Bundle b = take(key);
        if (b != null) i.putExtras(b);
        i.removeExtra("forwardHandoffKey");
    }

    public static String put(Bundle extras) {
        if (MAP.size() >= 64) MAP.clear();   // v1534: 8 dropped payloads of screens not opened yet
        final String key = "fh" + SEQ.incrementAndGet();
        MAP.put(key, extras);
        return key;
    }

    @Nullable
    public static Bundle take(@Nullable String key) {
        return key == null ? null : MAP.remove(key);
    }
}
