package com.callx.app.pdf;

import android.os.Handler;
import android.os.Looper;

import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.LinkedBlockingDeque;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * PDF module ke saare background kaam yahin se chalte hain — UI thread par kuch bhi heavy nahi.
 *  RENDER : single thread, LIFO queue (PdfRenderer thread-safe nahi; sabse naya = jo page abhi
 *           dikh raha hai, wo pehle render hota hai; fast scroll me purane tasks peeche reh jaate hain)
 *  IO     : 2 threads (merge / compress / convert / copy)
 */
public final class PdfExec {
    private PdfExec() {}

    private static final Handler MAIN = new Handler(Looper.getMainLooper());

    private static ThreadFactory factory(final String name, final int priority) {
        final AtomicInteger n = new AtomicInteger();
        return r -> {
            Thread t = new Thread(r, name + "-" + n.incrementAndGet());
            t.setPriority(priority);
            t.setDaemon(true);
            return t;
        };
    }

    /** offer() = offerFirst → ThreadPoolExecutor ka queue LIFO ban jaata hai. */
    private static final class LifoQueue extends LinkedBlockingDeque<Runnable> {
        @Override public boolean offer(Runnable r) { return super.offerFirst(r); }
    }

    public static final ExecutorService RENDER =
            new ThreadPoolExecutor(1, 1, 0L, TimeUnit.MILLISECONDS, new LifoQueue(),
                    factory("pdf-render", Thread.NORM_PRIORITY));
    public static final ExecutorService IO =
            Executors.newFixedThreadPool(2, factory("pdf-io", Thread.NORM_PRIORITY - 1));

    public static void main(Runnable r) {
        if (Looper.myLooper() == Looper.getMainLooper()) r.run(); else MAIN.post(r);
    }

    public static void postMain(Runnable r) { MAIN.post(r); }
}
