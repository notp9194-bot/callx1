package com.callx.app.ui;

import android.content.Context;
import java.io.File;

/** User-selectable Neon theme (3-dot menu → Theme). Default is off. Read once per process; changing it restarts the app.
 *  v1204: cold start reads the theme with a file-existence check (1-2 stat() calls) instead of loading + parsing the
 *         SharedPreferences XML on the main thread inside Application.onCreate. Prefs stay the fallback/migration source. */
public final class NeonTheme {
    private static final String PREFS = "callx_ui_theme";
    private static final String KEY = "neon";
    private static final String MARK_ON = "ui_theme_neon.on";
    private static final String MARK_OFF = "ui_theme_neon.off";
    /** Set once in Application.onCreate (before any worker/UI thread starts); a theme change restarts the app, so no volatile read cost on hot bind paths. */
    public static boolean ON = false;
    /** Neon notification badge colour (Bright Red). Single source of truth. */
    public static final int BADGE_COLOR = 0xFFFF1F1F;

    public static void init(Context c) {
        try {
            final File dir = c.getFilesDir();
            if (new File(dir, MARK_ON).exists()) { ON = true; return; }
            if (new File(dir, MARK_OFF).exists()) { ON = false; return; }
        } catch (Throwable ignored) { }
        // First run on this build (or marker missing): one-time prefs read, then write the marker for every later start.
        ON = c.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean(KEY, false);
        writeMarker(c, ON);
    }

    public static boolean save(Context c, boolean neon) {
        final boolean ok = c.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putBoolean(KEY, neon).commit();
        return writeMarker(c, neon) && ok;
    }

    /** Delete the opposite marker FIRST, then create ours: a crash in between leaves no marker → prefs (already
     *  committed) decide on the next start, so the state can never be wrong. */
    private static boolean writeMarker(Context c, boolean neon) {
        try {
            final File dir = c.getFilesDir();
            final File want = new File(dir, neon ? MARK_ON : MARK_OFF);
            final File other = new File(dir, neon ? MARK_OFF : MARK_ON);
            if (other.exists() && !other.delete()) return false;
            if (!want.exists()) want.createNewFile();
            return want.exists();
        } catch (Throwable t) {
            return false;
        }
    }

    private NeonTheme() { }
}
