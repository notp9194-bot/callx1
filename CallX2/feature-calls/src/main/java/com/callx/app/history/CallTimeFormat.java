package com.callx.app.history;

import com.callx.app.utils.FastTime;

/** Calls-tab timestamp: "08 Dec, 7:30 PM". Thin facade over the shared lock-free {@link FastTime} cache. */
public final class CallTimeFormat {
    private CallTimeFormat() {}
    public static String format(long epochMs) { return FastTime.dateTime(epochMs); }
    public static void invalidate() { FastTime.invalidate(); }
}
