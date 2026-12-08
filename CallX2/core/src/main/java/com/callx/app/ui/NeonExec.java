package com.callx.app.ui;

import android.content.Context;
import android.content.SharedPreferences;
import android.os.Handler;
import android.os.Looper;
import android.os.Process;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;

/** v1198: ONE shared bake pool (2 daemon threads), ONE main Handler and ONE prefs file for every neon drawable.
 *  v1202: bake threads run slightly below the main thread (no cold-start CPU contention); persisted bake sizes
 *         are an ordered LRU tagged with the screen width (real eviction, no other-orientation bakes). */
public final class NeonExec {
    private NeonExec() { }

    static final String PREFS = "neon_bake";

    private static ExecutorService sPool;
    private static Handler sMain;

    public static synchronized ExecutorService io() {
        if (sPool == null) {
            final AtomicInteger n = new AtomicInteger();
            sPool = Executors.newFixedThreadPool(2, r -> {
                final Thread t = new Thread(() -> {
                    try { Process.setThreadPriority(Process.THREAD_PRIORITY_LESS_FAVORABLE); } catch (Throwable ignored) { }
                    r.run();
                }, "neon-bake-" + n.incrementAndGet());
                t.setDaemon(true);
                return t;
            });
        }
        return sPool;
    }

    static synchronized Handler main() {
        if (sMain == null) sMain = new Handler(Looper.getMainLooper());
        return sMain;
    }

    static SharedPreferences prefs(Context c) { return c.getSharedPreferences(PREFS, 0); }

    static int screenW(Context c) { return c.getResources().getDisplayMetrics().widthPixels; }

    /** Ordered list (oldest first) stored comma-joined under {@code key}. */
    static List<String> lruGet(SharedPreferences sp, String key) {
        final List<String> l = new ArrayList<>();
        final String cur = sp.getString(key, "");
        if (cur != null && !cur.isEmpty()) for (String s : cur.split(",")) if (!s.isEmpty()) l.add(s);
        return l;
    }

    /** Move-to-end put; evicts the oldest entries beyond {@code max}. No write when already newest. */
    static synchronized void lruPut(SharedPreferences sp, String key, String e, int max) {
        final List<String> l = lruGet(sp, key);
        if (!l.isEmpty() && l.get(l.size() - 1).equals(e)) return;
        l.remove(e);
        l.add(e);
        while (l.size() > max) l.remove(0);
        sp.edit().putString(key, android.text.TextUtils.join(",", l)).apply();
    }
}
