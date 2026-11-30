package com.callx.app.conversation.canvas;

import android.text.StaticLayout;

import androidx.annotation.Nullable;

import com.callx.app.models.Message;

/**
 * v989 (#1 + #2): per-MESSAGE poll layout + geometry holder (lives in {@code Message.cachedPollLayouts}).
 *
 * WHY: onMeasure() used to resolve the question + every option layout through two static, synchronized,
 * ACCESS-ORDER LinkedHashMaps (a get() on an access-order LRU is a structural write) after building a
 * "len_hash_w" String key per lookup. That happened on every measure, i.e. every bind / scroll-back of a poll.
 * Now the layouts hang off the message itself: a rebind of the same message to ANY view at the same width is
 * a plain field read - no key String, no lock, no map mutation. The static caches stay as the second level
 * (they are what the off-thread precompute fills), so a cold poll still benefits from precompute.
 *
 * It also memoizes the derived card geometry (header/subtitle/row heights, total card height) so a measure
 * for an unchanged (width, text, density/fontScale) is a handful of field copies instead of metric math +
 * layout lookups.
 *
 * Threading: UI thread only (bind + measure). The off-thread precompute never touches this object.
 * Validity: texts are compared by equals() (identity hits first), widths by int, env by {@link #envKey}.
 */
public final class PollLayoutSet {

    private static final String[] EMPTY = new String[0];

    // ── content this holder was built for (identity-refreshed on every sync) ──
    private String qText;
    private String[] oTexts = EMPTY;

    /** density + scaledDensity fingerprint the layouts/geometry were built under (font-scale change => rebuild). */
    int envKey;

    // ── layouts (each valid only for its own width) ──
    int qW = -1;
    @Nullable StaticLayout qLayout;
    int oW = -1;
    @Nullable StaticLayout[] oLayouts;

    // ── derived geometry (valid only while geomValid) ──
    boolean geomValid;
    int gInnerW = -1, gOptW = -1;
    float headerRowH, subtitleH, rowsTopRel, totalCardH;
    float[] rowH = new float[0];

    public PollLayoutSet() { }

    /** Get-or-create the holder stored on the message. */
    public static PollLayoutSet of(Message m) {
        final Object o = m.cachedPollLayouts;
        if (o instanceof PollLayoutSet) return (PollLayoutSet) o;
        final PollLayoutSet s = new PollLayoutSet();
        m.cachedPollLayouts = s;
        return s;
    }

    /**
     * Ties the holder to the poll text actually being bound. Same text => keep everything (only refresh the
     * String references so the next compare is an identity hit); different text => drop layouts + geometry.
     */
    void sync(@Nullable String question, @Nullable java.util.List<String> options) {
        final String q = question != null ? question : "";
        final int n = options != null ? options.size() : 0;
        boolean same = oTexts.length == n && q.equals(qText);
        if (same) {
            for (int i = 0; i < n; i++) {
                String o = options.get(i);
                if (o == null) o = "";
                if (!o.equals(oTexts[i])) { same = false; break; }
            }
        }
        final String[] next = same ? oTexts : new String[n];
        for (int i = 0; i < n; i++) {
            String o = options.get(i);
            next[i] = o != null ? o : "";
        }
        qText = q;
        oTexts = next;
        if (!same) {
            qLayout = null; qW = -1;
            oLayouts = null; oW = -1;
            geomValid = false;
        }
    }

    /** Drop layouts/geometry built under a different density / font scale. */
    void clearLayouts(int newEnvKey) {
        envKey = newEnvKey;
        qLayout = null; qW = -1;
        oLayouts = null; oW = -1;
        geomValid = false;
    }

    void putQuestion(int width, StaticLayout layout) {
        qW = width;
        qLayout = layout;
    }

    void putOption(int i, int n, int width, StaticLayout layout) {
        if (oLayouts == null || oLayouts.length != n || oW != width) {
            oLayouts = new StaticLayout[n];
            oW = width;
        }
        oLayouts[i] = layout;
    }

    void storeGeom(int innerW, int optW, float header, float subtitle, float rowsTop, float cardH, float[] rows) {
        gInnerW = innerW; gOptW = optW;
        headerRowH = header; subtitleH = subtitle; rowsTopRel = rowsTop; totalCardH = cardH;
        if (rowH.length != rows.length) rowH = new float[rows.length];
        System.arraycopy(rows, 0, rowH, 0, rows.length);
        geomValid = true;
    }
}
