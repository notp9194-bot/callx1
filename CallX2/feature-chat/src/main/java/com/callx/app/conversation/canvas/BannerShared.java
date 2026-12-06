package com.callx.app.conversation.canvas;

import android.graphics.Paint;

/**
 * v1068: process-wide, colour-only Paints shared by the presence banners (watching / typing / live-typing).
 * They are never mutated after class init (no per-view colour state, no density-dependent stroke), so
 * sharing is safe and every chat open stops allocating 3-4 identical Paints per banner view.
 * Main-thread draw only.
 */
final class BannerShared {
    private BannerShared() {}

    static final int COLOR_PILL_PURPLE = 0xFF6C2DC7;
    static final float PILL_RADIUS_DP = 14f;

    /** Rounded-rect fill of every presence pill (same colour the old bg_watching_strip drawable used). */
    static final Paint PILL = new Paint(Paint.ANTI_ALIAS_FLAG);
    /** Avatar placeholder circle (no bitmap yet). */
    static final Paint PLACEHOLDER = new Paint(Paint.ANTI_ALIAS_FLAG);
    /** White overlay drawn on the pill while the banner is pressed (replaces the full-view ripple foreground). */
    static final Paint PRESSED = new Paint(Paint.ANTI_ALIAS_FLAG);

    static {
        PILL.setStyle(Paint.Style.FILL);
        PILL.setColor(COLOR_PILL_PURPLE);
        PLACEHOLDER.setStyle(Paint.Style.FILL);
        PLACEHOLDER.setColor(0x33FFFFFF);
        PRESSED.setStyle(Paint.Style.FILL);
        PRESSED.setColor(0x26FFFFFF);
    }
}
