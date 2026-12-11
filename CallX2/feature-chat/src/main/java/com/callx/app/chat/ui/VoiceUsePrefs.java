package com.callx.app.chat.ui;

import android.content.Context;

/**
 * v1388: "has this user ever recorded a voice note" flag, cached in a static after the first read.
 * Before: ChatMediaController hit SharedPreferences (getSharedPreferences + getBoolean) on every chat open and
 * twice per recording start. Now: one read per process (pre-warmed off the main thread at app start), then a field read.
 */
public final class VoiceUsePrefs {
    private static final String PREFS = "chat_voice_ui";
    private static final String KEY = "uses_voice_record";
    private static volatile int cached = -1;   // -1 unknown, 0 false, 1 true

    private VoiceUsePrefs() { }

    public static boolean usesVoice(Context ctx) {
        final int c = cached;
        if (c >= 0) return c == 1;
        final boolean v = ctx.getApplicationContext()
                .getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean(KEY, false);
        cached = v ? 1 : 0;
        return v;
    }

    public static void markUsed(Context ctx) {
        if (cached == 1) return;
        cached = 1;
        ctx.getApplicationContext().getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .edit().putBoolean(KEY, true).apply();
    }
}
