package com.callx.app.conversation.canvas;

import java.util.Map;

/**
 * Hybrid album layout: Telegram-style aspect-ratio driven cell geometry, WhatsApp-style cap
 * (at most {@link #MAX_VISIBLE} tiles, the last one carries the "+N" overlay).
 *
 * Pure and cheap: {@link #compute} writes into a caller-owned float[] (only a 6-float scratch is
 * allocated), so it is safe to call from bind/measure and from the adapter (decode sizing) with
 * the SAME inputs and get the SAME rects — the bitmap decode target always matches the cell drawn.
 *
 * Output layout of {@code out}: [0]=gridW px, [1]=gridH px, then per cell i: l,t,r,b at 2+4*i.
 * Cell rects are relative to the grid's top-left and tile exactly (edges are rounded once).
 */
public final class MediaGroupLayout {
    private MediaGroupLayout() {}

    public static final int   MAX_VISIBLE = 6;
    public static final float WIDTH_DP    = 240f;
    public static final float GAP_DP      = 4f;   // v1316: was 2dp

    private static final float R_MIN = 0.6f, R_MAX = 1.8f;   // clamp extreme panoramas / tall shots
    private static final float WIDE  = 1.2f;                  // "first photo is wide" threshold
    private static final int[][] PATS_5 = {{2, 3}, {3, 2}};
    private static final int[][] PATS_6 = {{3, 3}, {2, 4}, {4, 2}};

    /** Offset of the clamped-aspect scratch inside {@code out} (v1060: was a per-call new float[6]). */
    private static final int RO = 2 + 4 * MAX_VISIBLE;

    /** Size of the caller-owned buffer: 2 header + 4/cell + MAX_VISIBLE scratch floats (zero allocation in compute). */
    public static int outLength() { return RO + MAX_VISIBLE; }

    /** width/height of one media item map ("width"/"height" keys); 1f when unknown (audio/file/old msgs). */
    public static float aspectOf(Map<String, Object> item) {
        if (item == null) return 1f;
        Object w = item.get("width"), h = item.get("height");
        if (w instanceof Number && h instanceof Number) {
            float fw = ((Number) w).floatValue(), fh = ((Number) h).floatValue();
            if (fw > 0f && fh > 0f) return fw / fh;
        }
        return 1f;
    }

    /** Sentinel-safe aspect for GridItem.aspect (0 = unknown). */
    public static float normalize(float aspect) {
        return aspect > 0f ? aspect : 1f;
    }

    public static void compute(float[] aspects, int n, float density, float[] out) {
        compute(aspects, n, density, Math.round(WIDTH_DP * density), out);
    }

    /** Same layout for a custom grid width: gaps stay GAP_DP, heights follow the width. */
    public static void compute(float[] aspects, int n, float density, int W, float[] out) {
        if (n <= 0) { out[0] = 0; out[1] = 0; return; }
        if (n > MAX_VISIBLE) n = MAX_VISIBLE;
        final int g = Math.max(1, Math.round(GAP_DP * density));
        final float[] r = out;   // v1060: clamped aspects live in out[RO..RO+n) -> no allocation at all
        for (int i = 0; i < n; i++) r[RO + i] = clamp(aspects[i], R_MIN, R_MAX);
        final float w = W;

        float H;
        if (n == 1) {
            H = clamp(w / r[RO], 0.55f * w, 1.25f * w);
            set(out, 0, 0, 0, W, Math.round(H));
        } else if (n == 2) {
            if (r[RO] > 1.35f && r[RO + 1] > 1.35f) {                       // both wide -> stack
                int h0 = Math.round(clamp(w / r[RO], 0.40f * w, 0.62f * w));
                int h1 = Math.round(clamp(w / r[RO + 1], 0.40f * w, 0.62f * w));
                set(out, 0, 0, 0, W, h0);
                set(out, 1, 0, h0 + g, W, h0 + g + h1);
                H = h0 + g + h1;
            } else {                                                   // side by side, width ~ ratio
                float rh = clamp((w - g) / (r[RO] + r[RO + 1]), 0.75f * w, 0.90f * w);  // v1319: min ~180dp
                row(out, r, 0, 2, 0, rh, W, g);
                H = Math.round(rh);
            }
        } else if (n == 3) {
            if (r[RO] > WIDE) {                                         // wide first: 1 on top, 2 below
                float h0 = clamp(w / r[RO], 0.45f * w, 0.75f * w);
                float h1 = clamp((w - g) / (r[RO + 1] + r[RO + 2]), 0.30f * w, 0.55f * w);
                row(out, r, 0, 1, 0, h0, W, g);
                int top1 = Math.round(h0) + g;
                row(out, r, 1, 3, top1, h1, W, g);
                H = top1 + Math.round(h1);
            } else {                                                   // tall/square first: big left, 2 stacked right
                int wL = Math.round(0.62f * (W - g));
                float hh = clamp(wL / r[RO], 0.65f * w, 1.15f * w);
                int Hi = Math.round(hh);
                set(out, 0, 0, 0, wL, Hi);
                column(out, 1, 2, wL + g, W, Hi, g);
                H = Hi;
            }
        } else if (n == 4) {
            if (r[RO] > WIDE) {                                         // wide first: 1 on top, 3 below
                float h0 = clamp(w / r[RO], 0.40f * w, 0.70f * w);
                float h1 = clamp((w - 2 * g) / (r[RO + 1] + r[RO + 2] + r[RO + 3]), 0.25f * w, 0.45f * w);
                row(out, r, 0, 1, 0, h0, W, g);
                int top1 = Math.round(h0) + g;
                row(out, r, 1, 4, top1, h1, W, g);
                H = top1 + Math.round(h1);
            } else {                                                   // big left, 3 stacked right
                int wL = Math.round(0.66f * (W - g));
                float hh = clamp(wL / r[RO], 0.80f * w, 1.25f * w);
                int Hi = Math.round(hh);
                set(out, 0, 0, 0, wL, Hi);
                column(out, 1, 3, wL + g, W, Hi, g);
                H = Hi;
            }
        } else {                                                       // 5..6: best of a few 2-row splits
            final int[][] pats = (n == 5) ? PATS_5 : PATS_6;
            int best = 0; float bestScore = Float.MAX_VALUE, bestH = 0;
            for (int p = 0; p < pats.length; p++) {
                int a = pats[p][0], b = pats[p][1];
                float h0 = (w - (a - 1) * g) / sum(r, RO + 0, RO + a);
                float h1 = (w - (b - 1) * g) / sum(r, RO + a, RO + a + b);
                float tot = h0 + g + h1;
                float score = Math.abs(tot - 0.90f * w);
                // Never pick a split whose row would make tiny thumbnails (e.g. 4 cells at ~50dp tall).
                float minRowH = Math.min(h0, h1);
                if (minRowH < 0.28f * w) score += (0.28f * w - minRowH) * 10f;
                if (score < bestScore) { bestScore = score; best = p; bestH = tot; }
            }
            int a = pats[best][0], b = pats[best][1];
            float h0 = (w - (a - 1) * g) / sum(r, RO + 0, RO + a);
            float h1 = (w - (b - 1) * g) / sum(r, RO + a, RO + a + b);
            float scale = clamp(bestH, 0.55f * w, 1.20f * w) / bestH;  // uniform squeeze, center-crop hides it
            h0 *= scale; h1 *= scale;
            row(out, r, 0, a, 0, h0, W, g);
            int top1 = Math.round(h0) + g;
            row(out, r, a, a + b, top1, h1, W, g);
            H = top1 + Math.round(h1);
        }
        out[0] = W;
        out[1] = Math.round(H);
    }

    // ── helpers ──────────────────────────────────────────────────────────
    private static void row(float[] out, float[] r, int from, int to, int top, float rowH, int W, int g) {
        final int c = to - from;
        final float avail = W - (c - 1) * g;
        final float s = sum(r, RO + from, RO + to);
        final int t = top, b = top + Math.round(rowH);
        float x = 0f;
        for (int i = from; i < to; i++) {
            float cw = avail * r[RO + i] / s;
            int l = Math.round(x);
            int rt = (i == to - 1) ? W : Math.round(x + cw);
            set(out, i, l, t, rt, b);
            x += cw + g;
        }
    }

    private static void column(float[] out, int from, int count, int left, int right, int H, int g) {
        final float ch = (H - (count - 1) * g) / (float) count;
        float y = 0f;
        for (int k = 0; k < count; k++) {
            int t = Math.round(y);
            int b = (k == count - 1) ? H : Math.round(y + ch);
            set(out, from + k, left, t, right, b);
            y += ch + g;
        }
    }

    private static void set(float[] out, int i, int l, int t, int r, int b) {
        int o = 2 + 4 * i;
        out[o] = l; out[o + 1] = t; out[o + 2] = r; out[o + 3] = b;
    }

    private static float sum(float[] r, int from, int to) {
        float s = 0f;
        for (int i = from; i < to; i++) s += r[i];
        return s;
    }

    private static float clamp(float v, float lo, float hi) {
        return v < lo ? lo : (v > hi ? hi : v);
    }
}
