package com.callx.app.chat.ui;

import android.content.Context;
import android.content.res.Configuration;

import androidx.annotation.NonNull;
import androidx.core.content.ContextCompat;

import com.callx.app.chat.R;

/**
 * v1097 — one process-wide, 2-slot (day/night) cache for the header fill colour (= input capsule colour,
 * R.color.chat_input_bar_bg). The three header views (bar pill, back circle, action circles) used to resolve it
 * separately on every open and on every day/night flip; now it is resolved once per mode per process and the
 * opposite mode is pre-warmed off the flip path (ChatNightModeRefresher.prewarmOppositeTheme).
 * Colour is opaque (alpha FF) in both modes, so 0 is a safe "unset" sentinel. Racy writes are benign (same value).
 */
final class ChatHeaderColors {

    private static final int[] sFill = new int[2];   // [0] day, [1] night
    private static final int[] sBar  = new int[2];   // v1477: static (Normal-mode) header bar colour = chat_unified_bg, [0] day, [1] night

    private ChatHeaderColors() {}

    static int fill(@NonNull Context c) {
        final int night = (c.getResources().getConfiguration().uiMode
                & Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES ? 1 : 0;
        int v = sFill[night];
        if (v == 0) {
            v = ContextCompat.getColor(c, R.color.chat_input_bar_bg);
            sFill[night] = v;
        }
        return v;
    }

    /** v1477: solid colour of the static header bar (opaque in both modes), cached like {@link #fill}. */
    static int bar(@NonNull Context c) {
        final int night = (c.getResources().getConfiguration().uiMode
                & Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES ? 1 : 0;
        int v = sBar[night];
        if (v == 0) {
            v = ContextCompat.getColor(c, com.callx.app.core.R.color.chat_unified_bg);
            sBar[night] = v;
        }
        return v;
    }

    /** Background-thread warm-up for the other mode's context. */
    static void prewarm(@NonNull Context c) { fill(c); bar(c); }
}
