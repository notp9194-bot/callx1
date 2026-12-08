package com.callx.app.ui;

import android.content.Context;

/** User-selectable Neon theme (3-dot menu → Theme). Default is off. Read once per process; changing it restarts the app. */
public final class NeonTheme {
    private static final String PREFS = "callx_ui_theme";
    private static final String KEY = "neon";
    /** Set once in Application.onCreate (before any worker/UI thread starts); a theme change restarts the app, so no volatile read cost on hot bind paths. */
    public static boolean ON = false;
    /** Neon notification badge colour (Bright Red). Single source of truth. */
    public static final int BADGE_COLOR = 0xFFFF1F1F;

    public static void init(Context c) {
        ON = c.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean(KEY, false);
    }

    public static boolean save(Context c, boolean neon) {
        return c.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putBoolean(KEY, neon).commit();
    }

    private NeonTheme() { }
}
