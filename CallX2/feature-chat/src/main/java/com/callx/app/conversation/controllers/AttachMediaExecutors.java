package com.callx.app.conversation.controllers;

import java.util.concurrent.ExecutorService;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

/**
 * Dedicated thread for the queries the user is WAITING on (first page of the attach sheet, folder
 * list after tapping "Recents"). The per-surface media executor stays a single background thread
 * for the long-running work (prewarm folder scan, paging cascade), so those can no longer sit in
 * front of the first page in one queue. Process-wide, daemon, idles out when unused.
 */
final class AttachMediaExecutors {

    private static volatile ExecutorService priority;

    private AttachMediaExecutors() {}

    static ExecutorService priority() {
        ExecutorService e = priority;
        if (e == null) {
            synchronized (AttachMediaExecutors.class) {
                e = priority;
                if (e == null) {
                    ThreadPoolExecutor t = new ThreadPoolExecutor(1, 1, 30, TimeUnit.SECONDS,
                            new LinkedBlockingQueue<Runnable>(), r -> {
                                Thread th = new Thread(() -> {
                                    try { android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_FOREGROUND); }
                                    catch (Throwable ignored) { }
                                    r.run();
                                }, "AttachFirstPage");
                                th.setDaemon(true);
                                return th;
                            });
                    t.allowCoreThreadTimeOut(true);
                    priority = e = t;
                }
            }
        }
        return e;
    }
}
