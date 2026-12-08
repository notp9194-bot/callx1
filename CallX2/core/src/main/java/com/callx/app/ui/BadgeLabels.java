package com.callx.app.ui;

import android.graphics.Paint;

/**
 * Shared notification-badge text + width cache (main-thread use).
 *  - of(n): interned label ("" / "1".."99" / "99+"), so a bind never allocates a String and callers can
 *    compare labels by reference (==) instead of equals().
 *  - width(p, n): measureText result cached per label for the one bold badge paint size; recomputed only if
 *    the text size changes (font-scale change). Only for the 11sp bold chat-row/group pill paints.
 */
public final class BadgeLabels {
    public static final String EMPTY = "";
    public static final String OVERFLOW = "99+";

    private static final String[] LABELS = new String[100];
    private static final float[] WIDTHS = new float[101];   // idx 0..99 = count, 100 = "99+"
    private static float widthsForSize = -1f;

    public static String of(long c) {
        if (c <= 0) return EMPTY;
        if (c > 99) return OVERFLOW;
        final int i = (int) c;
        String s = LABELS[i];
        if (s == null) { s = String.valueOf(i); LABELS[i] = s; }
        return s;
    }

    public static float width(Paint p, long c) {
        final float size = p.getTextSize();
        if (size != widthsForSize) {
            java.util.Arrays.fill(WIDTHS, 0f);
            widthsForSize = size;
        }
        final int idx = c > 99 ? 100 : (int) c;
        float w = WIDTHS[idx];
        if (w == 0f) { w = p.measureText(of(c)); WIDTHS[idx] = w; }
        return w;
    }

    private BadgeLabels() { }
}
