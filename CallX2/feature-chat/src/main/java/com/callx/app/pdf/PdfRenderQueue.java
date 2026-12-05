package com.callx.app.pdf;

import java.util.Iterator;
import java.util.LinkedHashMap;

/**
 * Viewer ki render queue: ek worker thread, lekin FIFO nahi.
 *  - Har baar jo task visible (focus) page ke sabse paas hai wahi pehle chalta hai.
 *  - Cancelled / stale task (view recycle ho gaya, token badal gaya) run se pehle hi hat jaate hain,
 *    to fast scroll me purane prefetch queue me jama nahi hote.
 *  - Same key (page:width:rot) ka task dobara aaye to purana replace hota hai (dedupe).
 *  - Focus se NEAR se door ke task chalte nahi, pending rehte hain; focus badalte hi dobara tole jaate hain
 *    (jump / go-to-page par bhi sahi page render hota hai).
 */
final class PdfRenderQueue {

    abstract static class Task {
        final long key;
        final int page;
        Task(long key, int page) { this.key = key; this.page = page; }
        /** true => bina chalaye hata do. Kisi bhi thread se bulaya jaata hai. */
        abstract boolean isCancelled();
        abstract void run();
    }

    static final int NEAR = 4;

    private final Object lock = new Object();
    private final LinkedHashMap<Long, Task> pending = new LinkedHashMap<>();
    private volatile int focus;
    private boolean stopped;
    private Thread worker;

    /** Visible-page ka task: same key wale purane task ko replace karta hai. */
    void submit(Task t) {
        synchronized (lock) {
            if (stopped) return;
            pending.put(t.key, t);
            ensureWorker();
            lock.notifyAll();
        }
    }

    /** Prefetch: agar same key ka task pehle se pending hai to kuch nahi karta. */
    void submitIfAbsent(Task t) {
        synchronized (lock) {
            if (stopped || pending.containsKey(t.key)) return;
            pending.put(t.key, t);
            ensureWorker();
            lock.notifyAll();
        }
    }

    void setFocus(int page) {
        if (page == focus) return;
        focus = page;
        synchronized (lock) { lock.notifyAll(); }
    }

    int getFocus() { return focus; }

    void stop() {
        synchronized (lock) {
            stopped = true;
            pending.clear();
            lock.notifyAll();
        }
    }

    private void ensureWorker() {
        if (worker != null) return;
        worker = new Thread(this::loop, "pdf-render-q");
        worker.setDaemon(true);
        worker.start();
    }

    private void loop() {
        for (;;) {
            Task best;
            synchronized (lock) {
                for (;;) {
                    if (stopped) return;
                    best = null;
                    int bestD = Integer.MAX_VALUE;
                    Iterator<Task> it = pending.values().iterator();
                    while (it.hasNext()) {
                        Task t = it.next();
                        if (t.isCancelled()) { it.remove(); continue; }
                        int d = Math.abs(t.page - focus);
                        if (d > NEAR) continue;                    // abhi door — pending rehne do
                        if (d < bestD) { bestD = d; best = t; }
                    }
                    if (best != null) { pending.remove(best.key); break; }
                    try { lock.wait(); } catch (InterruptedException e) { return; }
                }
            }
            try { if (!best.isCancelled()) best.run(); } catch (Throwable ignored) { }
        }
    }
}
