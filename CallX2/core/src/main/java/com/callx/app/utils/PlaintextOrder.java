package com.callx.app.utils;

import android.content.SharedPreferences;

import java.util.Iterator;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.concurrent.Executor;
import java.util.concurrent.Executors;

/**
 * Oldest-first eviction list for a plaintext cache. The id list is read and split once per process,
 * kept in memory, and written back on a background thread (bursts share one write).
 */
final class PlaintextOrder {

    private static final Executor IO = Executors.newSingleThreadExecutor();

    private final SharedPreferences prefs;
    private final int max;
    private LinkedHashSet<String> ids;   // null until first use
    private boolean flushQueued;

    PlaintextOrder(SharedPreferences prefs, int max) {
        this.prefs = prefs;
        this.max = max;
    }

    synchronized void put(String id, String plaintext) {
        put(java.util.Collections.singletonMap(id, plaintext));
    }

    synchronized void put(Map<String, String> items) {
        if (items.isEmpty()) return;
        if (ids == null) {
            ids = new LinkedHashSet<>();
            for (String id : prefs.getString("order", "").split(",")) if (!id.isEmpty()) ids.add(id);
        }
        SharedPreferences.Editor editor = prefs.edit();
        for (Map.Entry<String, String> e : items.entrySet()) {
            editor.putString("pt_" + e.getKey(), e.getValue());
            ids.remove(e.getKey());
            ids.add(e.getKey());
        }
        Iterator<String> oldest = ids.iterator();
        while (ids.size() > max && oldest.hasNext()) {
            editor.remove("pt_" + oldest.next());
            oldest.remove();
        }
        editor.apply();
        if (!flushQueued) {
            flushQueued = true;
            IO.execute(this::flush);
        }
    }

    private void flush() {
        final String joined;
        synchronized (this) {
            flushQueued = false;
            if (ids == null) return;   // cleared meanwhile
            joined = String.join(",", ids);
        }
        prefs.edit().putString("order", joined).apply();
    }

    synchronized void clear() {
        ids = null;
        prefs.edit().clear().apply();
    }
}
