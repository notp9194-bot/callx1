package com.callx.app.utils;

import androidx.annotation.NonNull;

import java.io.IOException;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Future;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * v1498 PERF: small dedicated pool for the song's FIRST-SOUND path (stream init + read-ahead prefetch + the second window of a
 * parallel resume). Before these ran on the shared 4-thread {@link AppBgExecutor}, which chat open fills with image /
 * thumbnail / folder work, so the song's first request could sit in that queue. Higher priority than the shared pool; idle
 * threads time out.
 */
public final class SongExecutor {

    private static final AtomicInteger N = new AtomicInteger();
    private static final ThreadPoolExecutor POOL;
    static {
        final ThreadFactory tf = r -> {
            final Thread t = new Thread(() -> {
                try { android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_FOREGROUND); } catch (Throwable ignored) { }
                r.run();
            }, "song-net-" + N.incrementAndGet());
            t.setDaemon(true);
            return t;
        };
        POOL = new ThreadPoolExecutor(3, 3, 30L, TimeUnit.SECONDS, new LinkedBlockingQueue<Runnable>(), tf);
        POOL.allowCoreThreadTimeOut(true);
    }

    private SongExecutor() {}

    public static void execute(@NonNull Runnable task) { POOL.execute(task); }

    /** An I/O step that may throw. */
    public interface IoTask { void run() throws IOException; }

    /**
     * Runs {@code first} on the calling thread and {@code second} on the pool at the same time (so it can never deadlock on a
     * full pool), waits for both. A fatal stream error wins over a transient one; otherwise the first error is thrown.
     */
    public static void runPair(@NonNull IoTask first, @NonNull IoTask second) throws IOException {
        final Future<IOException> f = POOL.submit(() -> {
            try { second.run(); return null; } catch (IOException e) { return e; }
        });
        IOException err = null;
        try { first.run(); } catch (IOException e) { err = e; }
        IOException err2 = null;
        try { err2 = f.get(); }
        catch (ExecutionException e) {
            final Throwable c = e.getCause();
            err2 = c instanceof IOException ? (IOException) c : new IOException(c);
        } catch (InterruptedException ie) {
            f.cancel(true);
            Thread.currentThread().interrupt();
            throw new IOException("interrupted");
        }
        if (err2 instanceof E2eStreamingAudioSource.FatalStreamException) throw err2;
        if (err != null) throw err;
        if (err2 != null) throw err2;
    }
}
