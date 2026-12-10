package com.callx.app.conversation.canvas;

import android.graphics.Paint;
import android.text.TextPaint;

import androidx.annotation.Nullable;

import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.List;

/**
 * v1129: process-wide cache for the group sender-name row (name + Admin/Creator pill).
 *
 * Before: every measure of a run-head bubble did 2x getFontMetrics (JNI) + measureText(name), and every
 * recycled view whose sender changed re-measured the "Admin"/"Creator" pill text. All of it is identical
 * across bubbles: one font size, one typeface, a handful of member names.
 *
 * - Font metrics: computed once per text size (font-scale change = new size = recompute).
 * - Badge widths: two fixed labels, measured once per badge text size.
 * - Name widths: name -> width map, stamped with the text size it was measured at. Filled lazily on the
 *   main thread and warmed off-thread (precomputeNames) from the member list on group open, so the first
 *   bind of a run-head row normally does zero measureText.
 *
 * All values are plain statics; the name-width map is guarded by its own lock (warm runs on a bg thread).
 */
final class GroupSenderTextMetrics {

    static final byte ROLE_NONE = 0;
    static final byte ROLE_ADMIN = 1;
    static final byte ROLE_CREATOR = 2;
    /** Pill text by role; index 0 = no pill. Shared constants -> setter compares by identity. */
    static final String[] ROLE_LABEL = {null, "Admin", "Owner"};   // v1334: Telegram naming (creator == owner)

    private GroupSenderTextMetrics() {}

    // ── name row font metrics (main thread) ──────────────────────────────────
    private static float sNameSize = -1f;
    static int sNameTextH;
    static float sNameDescent;
    static float sNameCenterOff;

    static void ensureName(TextPaint p, Paint.FontMetrics scratch) {
        final float s = p.getTextSize();
        if (s == sNameSize) return;
        p.getFontMetrics(scratch);
        sNameTextH = Math.round(scratch.descent - scratch.ascent);
        sNameDescent = scratch.descent;
        sNameCenterOff = (scratch.ascent + scratch.descent) / 2f;
        sNameSize = s;
    }

    // ── badge widths (main thread) ───────────────────────────────────────────
    private static volatile float sBadgeSize = -1f;   // v1335: written last (volatile) so a bg prime is visible to main
    private static final float[] BADGE_W = new float[3];

    static float badgeWidth(TextPaint p, byte role) {
        if (role <= ROLE_NONE || role >= ROLE_LABEL.length) return 0f;
        final float s = p.getTextSize();
        if (s != sBadgeSize) {
            BADGE_W[0] = 0f;
            BADGE_W[ROLE_ADMIN] = p.measureText(ROLE_LABEL[ROLE_ADMIN]);
            BADGE_W[ROLE_CREATOR] = p.measureText(ROLE_LABEL[ROLE_CREATOR]);
            sBadgeSize = s;
        }
        return BADGE_W[role];
    }

    /** Any thread: pre-publish the pill label widths measured off-thread (same paint size/typeface as the view). */
    static synchronized void primeBadge(float size, float adminW, float ownerW) {
        if (sBadgeSize == size) return;
        BADGE_W[0] = 0f; BADGE_W[ROLE_ADMIN] = adminW; BADGE_W[ROLE_CREATOR] = ownerW;
        sBadgeSize = size;
    }

    static byte roleFromLabel(@Nullable String label) {
        if (label == null || label.isEmpty()) return ROLE_NONE;
        if (ROLE_LABEL[ROLE_CREATOR].equals(label)) return ROLE_CREATOR;
        if (ROLE_LABEL[ROLE_ADMIN].equals(label)) return ROLE_ADMIN;
        return ROLE_NONE;
    }

    // ── name widths (any thread) ─────────────────────────────────────────────
    private static final Object LOCK = new Object();
    private static final int MAX_NAMES = 2048;
    private static final ConcurrentHashMap<String, Float> WIDTHS = new ConcurrentHashMap<>(256);   // v1335: lock-free reads
    private static volatile float sWidthSize = -1f;

    /** Main thread. Cache hit = one uncontended lock + one map lookup, no allocation. */
    static float nameWidth(TextPaint p, String name) {
        final float s = p.getTextSize();
        if (s != sWidthSize) {                       // rare: font-scale change / first use
            synchronized (LOCK) { if (s != sWidthSize) { WIDTHS.clear(); sWidthSize = s; } }
        }
        final Float w = WIDTHS.get(name);            // hot path: no lock, no allocation
        if (w != null) return w;
        final float v = p.measureText(name);
        if (s == sWidthSize) {
            if (WIDTHS.size() >= MAX_NAMES) WIDTHS.clear();
            WIDTHS.put(name, v);
        }
        return v;
    }


    // ── v1131: width-capped ellipsized label (very long names) ───────────────
    /** name -> last ellipsized form. One entry per name (view width is constant in practice), so a hit
     *  allocates nothing; a different cap just replaces the entry. */
    static final class Ellipsized {
        final String text;
        final float width;
        final int maxW;
        Ellipsized(String text, float width, int maxW) { this.text = text; this.width = width; this.maxW = maxW; }
    }
    private static final HashMap<String, Ellipsized> ELLIPSIZED = new HashMap<>(32);
    private static float sEllSize = -1f;
    private static final String ELLIPSIS = "\u2026";

    /**
     * Main thread. {@code name} is wider than {@code maxW} px: returns the cached "Nam…" form (text + its
     * width) for this name/cap. Built with one breakText + one measureText on first use, then reused by every
     * bind/record of that name -> no per-bind allocation, no per-bind shaping.
     */
    static Ellipsized ellipsize(TextPaint p, String name, int maxW) {
        final float s = p.getTextSize();
        if (s != sEllSize) { ELLIPSIZED.clear(); sEllSize = s; }
        final Ellipsized hit = ELLIPSIZED.get(name);
        if (hit != null && hit.maxW == maxW) return hit;
        final float ellW = p.measureText(ELLIPSIS);
        final float room = maxW - ellW;
        String text;
        float w;
        if (room <= 0f) {
            text = ELLIPSIS; w = ellW;
        } else {
            int n = p.breakText(name, true, room, null);
            if (n > 0 && Character.isHighSurrogate(name.charAt(n - 1))) n--; // never split an emoji pair
            while (n > 0 && Character.isWhitespace(name.charAt(n - 1))) n--;
            if (n <= 0) { text = ELLIPSIS; w = ellW; }
            else { text = name.substring(0, n).concat(ELLIPSIS); w = p.measureText(text); }
        }
        if (ELLIPSIZED.size() >= MAX_NAMES) ELLIPSIZED.clear();
        final Ellipsized e = new Ellipsized(text, w, maxW);
        ELLIPSIZED.put(name, e);
        return e;
    }

    private static TextPaint sWarmPaint; // bg thread only, guarded by WARM_LOCK
    private static final Object WARM_LOCK = new Object();

    /** Any thread (normally the bg executor). {@code textSizePx} = the name paint's size. */
    static void warm(Collection<String> names, float textSizePx) {
        if (names == null || names.isEmpty() || textSizePx <= 0f) return;
        final List<String> todo = new ArrayList<>(names.size());
        synchronized (LOCK) {
            if (sWidthSize < 0f) sWidthSize = textSizePx;      // first open of the process: claim the stamp
            if (sWidthSize != textSizePx) return;               // views use another size -> their lazy path wins
            for (String n : names) {
                if (n != null && !n.isEmpty() && !WIDTHS.containsKey(n)) todo.add(n);
            }
        }
        if (todo.isEmpty()) return;
        final float[] out = new float[todo.size()];
        synchronized (WARM_LOCK) {
            TextPaint p = sWarmPaint;
            if (p == null || p.getTextSize() != textSizePx) {
                p = new TextPaint(Paint.ANTI_ALIAS_FLAG);
                p.setTextSize(textSizePx);
                p.setTypeface(android.graphics.Typeface.DEFAULT_BOLD); // mirror groupSenderPaint exactly (v1130)
                sWarmPaint = p;
            }
            for (int i = 0; i < out.length; i++) out[i] = p.measureText(todo.get(i));
        }
        if (sWidthSize != textSizePx) return;
        for (int i = 0; i < out.length; i++) {
            if (WIDTHS.size() >= MAX_NAMES) break;
            WIDTHS.put(todo.get(i), out[i]);
        }
    }
}
