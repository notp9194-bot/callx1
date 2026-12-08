package com.callx.app.perf;

import android.app.Activity;
import android.app.Application;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/**
 * Main-thread stall watchdog. A background thread pings the main looper; if the
 * ping is not served within STALL_MS it samples the main thread's stack, so the
 * report shows WHERE it was busy. Runs only while an activity is started.
 * Stalls are approximate (short ones between two pings can be missed).
 */
public final class MainThreadWatch {
    private static final long STALL_MS = 32, GAP_MS = 50;
    private static final int KEEP = 40;

    public static final class Stall {
        public long durationMs, atSec;
        public String screen, appFrame, stack;
    }

    private static final List<Stall> stalls = new ArrayList<>();
    private static final Handler main = new Handler(Looper.getMainLooper());
    private static final Object lock = new Object();
    private static volatile int started;
    private static volatile String screen = "(app start)";
    private static boolean installed;
    private static long installedAt;
    private static int total;

    public static void install(Application app) {
        if (installed) return;
        installed = true;
        installedAt = SystemClock.uptimeMillis();
        app.registerActivityLifecycleCallbacks(new Application.ActivityLifecycleCallbacks() {
            @Override public void onActivityCreated(Activity a, Bundle b) { screen = a.getClass().getSimpleName(); }
            @Override public void onActivityStarted(Activity a) {
                started++;
                synchronized (lock) { lock.notifyAll(); }
            }
            @Override public void onActivityResumed(Activity a) { screen = a.getClass().getSimpleName(); }
            @Override public void onActivityStopped(Activity a) { started--; }
            @Override public void onActivityPaused(Activity a) {}
            @Override public void onActivitySaveInstanceState(Activity a, Bundle b) {}
            @Override public void onActivityDestroyed(Activity a) {}
        });
        Thread t = new Thread(MainThreadWatch::loop, "main-thread-watch");
        t.setDaemon(true);
        t.start();
    }

    private static void loop() {
        Thread mainThread = Looper.getMainLooper().getThread();
        try {
            while (true) {
                synchronized (lock) { while (started <= 0) lock.wait(); }
                CountDownLatch done = new CountDownLatch(1);
                String where = screen;
                long t0 = SystemClock.uptimeMillis();
                main.post(done::countDown);
                if (!done.await(STALL_MS, TimeUnit.MILLISECONDS)) {
                    StackTraceElement[] st = mainThread.getStackTrace();
                    done.await();
                    record(SystemClock.uptimeMillis() - t0, where, st);
                }
                Thread.sleep(GAP_MS);
            }
        } catch (InterruptedException ignored) { }
    }

    private static void record(long ms, String where, StackTraceElement[] st) {
        Stall s = new Stall();
        s.durationMs = ms;
        s.screen = where;
        s.atSec = (SystemClock.uptimeMillis() - installedAt) / 1000;
        s.appFrame = appFrame(st);
        s.stack = top(st, 8);
        synchronized (stalls) {
            total++;
            stalls.add(s);
            if (stalls.size() > KEEP) {
                // drop the smallest, so the worst offenders (e.g. cold start) survive
                int min = 0;
                for (int i = 1; i < stalls.size(); i++)
                    if (stalls.get(i).durationMs < stalls.get(min).durationMs) min = i;
                stalls.remove(min);
            }
        }
    }

    /** First frame belonging to this app, else the top frame. */
    public static String appFrame(StackTraceElement[] st) {
        for (StackTraceElement e : st)
            if (e.getClassName().startsWith("com.callx")) return e.toString();
        return st.length > 0 ? st[0].toString() : "(no stack)";
    }

    public static String top(StackTraceElement[] st, int n) {
        StringBuilder b = new StringBuilder();
        for (int i = 0; i < st.length && i < n; i++) b.append("   at ").append(st[i]).append('\n');
        return b.toString();
    }

    public static List<Stall> snapshot() { synchronized (stalls) { return new ArrayList<>(stalls); } }
    public static int totalCount() { synchronized (stalls) { return total; } }
    public static void clear() { synchronized (stalls) { stalls.clear(); total = 0; } }
}
