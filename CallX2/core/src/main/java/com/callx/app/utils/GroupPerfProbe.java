package com.callx.app.utils;

import android.app.Activity;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;

import androidx.appcompat.app.AlertDialog;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * v1687 TEMPORARY: measures how long a group / topic screen takes to open and decrypt, and shows the numbers
 * in an AlertDialog. Set ENABLED to false (or delete the class and its calls) before release.
 */
public final class GroupPerfProbe {
    public static final boolean ENABLED = true;
    private static final long REPORT_AFTER_MS = 5000L;

    private final long start = SystemClock.elapsedRealtime();
    private final Map<String, Long> marks = new LinkedHashMap<>();
    private int count;
    private long totalNs, maxNs;

    public GroupPerfProbe(Activity activity, String title) {
        if (!ENABLED) return;
        new Handler(Looper.getMainLooper()).postDelayed(() -> {
            if (activity.isFinishing() || activity.isDestroyed()) return;
            new AlertDialog.Builder(activity).setTitle(title + " timing")
                    .setMessage(report()).setPositiveButton("OK", null).show();
        }, REPORT_AFTER_MS);
    }

    /** Records the first time {@code name} happens, in ms since the screen was created. */
    public synchronized void mark(String name) {
        if (!marks.containsKey(name)) marks.put(name, SystemClock.elapsedRealtime() - start);
    }

    /** Adds one message's processing time; pass the System.nanoTime() taken before it. */
    public synchronized void decrypted(long startNs) {
        long took = System.nanoTime() - startNs;
        count++;
        totalNs += took;
        maxNs = Math.max(maxNs, took);
    }

    private synchronized String report() {
        StringBuilder b = new StringBuilder();
        for (Map.Entry<String, Long> m : marks.entrySet()) {
            b.append(m.getKey()).append(": ").append(m.getValue()).append(" ms\n");
        }
        b.append("\nMessages processed: ").append(count);
        if (count > 0) {
            b.append("\nDecrypt total: ").append(totalNs / 1_000_000).append(" ms")
             .append("\nDecrypt average: ").append(totalNs / count / 1000).append(" µs")
             .append("\nDecrypt slowest: ").append(maxNs / 1_000_000).append(" ms");
        }
        return b.toString();
    }
}
