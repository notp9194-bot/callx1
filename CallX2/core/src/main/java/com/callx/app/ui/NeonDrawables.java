package com.callx.app.ui;

import android.content.Context;
import android.content.res.ColorStateList;
import android.content.res.TypedArray;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.ColorFilter;
import android.graphics.LinearGradient;
import android.graphics.Paint;
import android.graphics.PixelFormat;
import android.graphics.Rect;
import android.graphics.RectF;
import android.graphics.Shader;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.InsetDrawable;
import android.graphics.drawable.RippleDrawable;
import android.graphics.drawable.StateListDrawable;
import java.util.LinkedHashMap;
import java.util.Map;
import android.util.StateSet;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.Set;

/**
 * Code replacements for the neon XML drawables (bg_neon_row, bg_call_row_neon, bg_neon_badge,
 * bg_chat_chip_neon, bg_chats_search_neon, bg_header_*_neon, dot_header_online).
 *
 * - Big/gradient/stroked shapes (row, search bar, chip) are baked ONCE per size into a shared static
 *   bitmap; every later draw() is a single drawBitmap().
 * - Small solid shapes (badge pill, header ovals, online dot) draw straight to the canvas with two
 *   pre-built Paints. No allocation in draw() for any of them.
 * - Pixel output matches the old XML (same radii, strokes, insets, gradient direction).
 *
 * v1195: shared cache is a small LRU (no clear-all thrash); bottom-nav selected pill + bar are baked too.
 * v1194: palette + ripple highlight are static-cached; bakes can be pre-done off-thread ({@link #prewarm}) from
 *         sizes persisted on earlier runs, and every baked bitmap is uploaded (prepareToDraw) before first draw.
 * UI thread only. Call these once per ViewHolder / view (not per bind).
 */
public final class NeonDrawables {
    private NeonDrawables() { }

    private static final int ROW = 0, SEARCH = 1, CHIP_ON = 2, CHIP_OFF = 3,
            BADGE = 4, AVATAR = 5, BTN = 6, DOT = 7,
            NAV_SEL = 8, NAV_BAR = 9, MASK = 10;

    /** Kinds drawn as one shared baked bitmap. */
    private static boolean isBaked(int kind) { return kind <= CHIP_OFF || kind == NAV_SEL || kind == NAV_BAR; }

    // ───────────────────────── palette (static, built once per theme/density) ─────────────────────────

    private static final class Pal {
        final float d;
        final int surface, line, bg, cardTop, cardBottom, badge, sig;
        // v1198: read-only Paints shared by every small-shape drawable (draw() never mutates them)
        final Paint badgeFill = new Paint(Paint.ANTI_ALIAS_FLAG), avFill = new Paint(Paint.ANTI_ALIAS_FLAG),
                avStroke = new Paint(Paint.ANTI_ALIAS_FLAG), btnFill = new Paint(Paint.ANTI_ALIAS_FLAG),
                btnStroke = new Paint(Paint.ANTI_ALIAS_FLAG), dotFill = new Paint(Paint.ANTI_ALIAS_FLAG),
                dotStroke = new Paint(Paint.ANTI_ALIAS_FLAG), maskFill = new Paint(Paint.ANTI_ALIAS_FLAG);
        Pal(Context c) {
            d = c.getResources().getDisplayMetrics().density;
            surface = c.getColor(com.callx.app.core.R.color.neon_surface);
            line = c.getColor(com.callx.app.core.R.color.neon_line);
            bg = c.getColor(com.callx.app.core.R.color.neon_bg);
            cardTop = c.getColor(com.callx.app.core.R.color.neon_card_top);
            cardBottom = c.getColor(com.callx.app.core.R.color.neon_card_bottom);
            badge = c.getColor(com.callx.app.core.R.color.neon_badge);
            int h = Float.floatToIntBits(d);
            h = h * 31 + surface;
            h = h * 31 + line;
            h = h * 31 + cardTop;
            h = h * 31 + cardBottom;
            sig = h;
            badgeFill.setColor(badge);
            maskFill.setColor(0xFFFFFFFF);   // v1203: ripple mask (chat row), only its alpha matters
            avFill.setColor(surface);
            avStroke.setStyle(Paint.Style.STROKE); avStroke.setColor(0xFF1BF25E); avStroke.setStrokeWidth(2f * d);
            btnFill.setColor(surface);
            btnStroke.setStyle(Paint.Style.STROKE); btnStroke.setColor(line); btnStroke.setStrokeWidth(d);
            dotFill.setColor(0xFF1BF25E);
            dotStroke.setStyle(Paint.Style.STROKE); dotStroke.setColor(bg); dotStroke.setStrokeWidth(2f * d);
        }
    }

    private static Pal sPal;
    private static int sPalKey;

    private static Pal pal(Context c) {
        final android.content.res.Resources res = c.getResources();
        final int key = res.getConfiguration().uiMode * 31 + Float.floatToIntBits(res.getDisplayMetrics().density);
        Pal p = sPal;
        if (p != null && sPalKey == key) return p;
        p = new Pal(c);
        sPal = p;
        sPalKey = key;
        return p;
    }

    private static ColorStateList sHl;
    private static int sHlKey;

    private static ColorStateList highlight(Context c) {
        final int key = c.getResources().getConfiguration().uiMode;
        if (sHl != null && sHlKey == key) return sHl;
        final TypedArray ta = c.obtainStyledAttributes(new int[]{android.R.attr.colorControlHighlight});
        try {
            final ColorStateList l = ta.getColorStateList(0);
            sHl = l != null ? l : ColorStateList.valueOf(0x1F000000);
            sHlKey = key;
            return sHl;
        } finally {
            ta.recycle();
        }
    }

    // ───────────────────────── factories ─────────────────────────

    /** Status / calls row background: inset(8,4) → ripple → gradient card with 1dp stroke. */
    public static Drawable row(Context c) {
        final Pal p = pal(c);
        if (sRowProto == null || sRowPal != p) {
            final int ix = Math.round(8f * p.d), iy = Math.round(4f * p.d);
            final Drawable card = new Shape(c, ROW);
            final Drawable ripple = new RippleDrawable(highlight(c), card, null);
            sRowProto = new InsetDrawable(ripple, ix, iy, ix, iy);
            sRowPal = p;
        }
        final Drawable.ConstantState cs = sRowProto.getConstantState();
        if (cs != null) return cs.newDrawable();   // v1196: shared state, no per-ViewHolder rebuild
        final int ix = Math.round(8f * p.d), iy = Math.round(4f * p.d);
        return new InsetDrawable(new RippleDrawable(highlight(c), new Shape(c, ROW), null), ix, iy, ix, iy);
    }

    private static Drawable sRowProto, sChipProto;
    private static Pal sRowPal, sChipPal;

    /** Solid pill (neon notification badge). */
    public static Drawable badge(Context c) { return proto(c, BADGE); }

    private static final Drawable.ConstantState[] sProto = new Drawable.ConstantState[11];
    private static final Pal[] sProtoPal = new Pal[11];

    /** One ConstantState per kind (per palette); every call is a cheap newDrawable(). */
    private static Drawable proto(Context c, int kind) {
        final Pal p = pal(c);
        if (sProto[kind] == null || sProtoPal[kind] != p) {
            final Drawable d = new Shape(c, kind);
            sProto[kind] = d.getConstantState();
            sProtoPal[kind] = p;
            return d;
        }
        return sProto[kind].newDrawable();
    }

    /** Filter chip: selected = green gradient, idle = surface + hairline. */
    public static Drawable chip(Context c) {
        final Pal p = pal(c);
        if (sChipProto == null || sChipPal != p) {
            sChipProto = newChip(c);
            sChipPal = p;
        }
        final Drawable.ConstantState cs = sChipProto.getConstantState();
        return cs != null ? cs.newDrawable() : newChip(c);
    }

    private static Drawable newChip(Context c) {
        final StateListDrawable s = new StateListDrawable();
        s.addState(new int[]{android.R.attr.state_selected}, new Shape(c, CHIP_ON));
        s.addState(StateSet.WILD_CARD, new Shape(c, CHIP_OFF));
        return s;
    }

    /** Glowing search capsule (2-layer: 3dp glow stroke + surface with 1.2dp stroke). */
    public static Drawable search(Context c) { return proto(c, SEARCH); }

    /** MainActivity header avatar ring. */
    public static Drawable headerAvatar(Context c) { return proto(c, AVATAR); }

    /** MainActivity header round button (ripple over an oval). */
    public static Drawable headerButton(Context c) {
        final Pal p = pal(c);
        if (sBtnProto == null || sBtnPal != p) {
            sBtnProto = new RippleDrawable(highlight(c), new Shape(c, BTN), null);
            sBtnPal = p;
        }
        final Drawable.ConstantState cs = sBtnProto.getConstantState();   // v1197: 3 header buttons share one state
        return cs != null ? cs.newDrawable() : new RippleDrawable(highlight(c), new Shape(c, BTN), null);
    }

    private static Drawable sBtnProto;
    private static Pal sBtnPal;

    /** v1203: chat-row press feedback (replaces fg_chat_row_ripple_neon.xml, which was parsed per ViewHolder):
     *  ripple with a 30dp rounded mask, one shared ConstantState, every call is a cheap newDrawable(). */
    public static Drawable chatRowRipple(Context c) {
        final Pal p = pal(c);
        if (sRowRippleProto == null || sRowRipplePal != p) {
            sRowRippleProto = new RippleDrawable(highlight(c), null, new Shape(c, MASK));
            sRowRipplePal = p;
        }
        final Drawable.ConstantState cs = sRowRippleProto.getConstantState();
        return cs != null ? cs.newDrawable() : new RippleDrawable(highlight(c), null, new Shape(c, MASK));
    }

    private static Drawable sRowRippleProto;
    private static Pal sRowRipplePal;

    /** Bottom-nav selected pill (green gradient + hairline), baked per size. */
    public static Drawable navSelected(Context c) { return proto(c, NAV_SEL); }

    /** Bottom-nav floating bar (surface + hairline, 32dp radius), baked per size. */
    public static Drawable navBar(Context c) { return proto(c, NAV_BAR); }

    /** Green online dot with background-coloured ring. */
    public static Drawable onlineDot(Context c) { return proto(c, DOT); }

    // ───────────────────────── shared bitmap cache ─────────────────────────

    private static final int CACHE_MAX = 32;
    private static final LinkedHashMap<Long, Bitmap> CACHE = new LinkedHashMap<Long, Bitmap>(16, 0.75f, true) {
        @Override protected boolean removeEldestEntry(Map.Entry<Long, Bitmap> e) {
            return size() > CACHE_MAX;   // not recycled: a display list may still hold one
        }
    };
    private static int sSig;

    /** Day/night or density change → drop everything. (Old bitmaps are NOT recycled: a display list may still hold one.) */
    private static void checkSig(int sig) {
        if (sig != sSig) {
            CACHE.clear();
            sSig = sig;
        }
    }

    /** v1196: ROW is a vertical 3-slice (gradient is horizontal only) → one bitmap per width, whatever the row height. */
    private static int rowCapH(float d) { return Math.round(61f * d); }

    /** v1204: rows up to 120dp tall are baked at their exact height → ONE drawBitmap per row per frame (was 3 blits
     *  for every status / call row taller than 61dp). Only very tall rows fall back to the capped 3-slice. */
    private static int rowBakeH(int h, float d) { return h <= Math.round(120f * d) ? h : rowCapH(d); }

    /** v1202: SEARCH / CHIP_* / NAV_* are horizontally 3-sliced (max radius 32dp < half of 72dp) → width-independent. */
    private static int capW(float d) { return Math.round(72f * d); }

    private static long key(int kind, int w, int h) {
        return ((long) w << 32) | ((long) h << 4) | kind;
    }

    // ───────────────────────── off-thread pre-bake ─────────────────────────

    private static final String PREF_KEY = "d2";   // ordered LRU "kind:w:h:screenW" (oldest first)
    private static final int MAX_SIZES = 24;
    private static final Set<String> SEEN = new HashSet<>();   // UI thread only

    private static java.util.concurrent.ExecutorService io() { return NeonExec.io(); }   // v1198: shared pool

    private static android.os.Handler main() { return NeonExec.main(); }

    /** Call once from Application.onCreate (UI thread). Re-bakes, off the UI thread, newest-first, only the sizes seen
     *  on earlier runs at THIS screen width, so the first list/fragment draw finds the bitmap already in CACHE. */
    public static void prewarm(Context app) {
        try {
            final Context ctx = app.getApplicationContext() != null ? app.getApplicationContext() : app;
            final Pal p = pal(ctx);
            final int sw = NeonExec.screenW(ctx);
            io().execute(() -> {
                try {
                    final java.util.List<String> saved = NeonExec.lruGet(NeonExec.prefs(ctx), PREF_KEY);
                    for (int i = saved.size() - 1; i >= 0; i--) {
                        final String[] f = saved.get(i).split(":");
                        if (f.length != 4) continue;
                        final int kind = Integer.parseInt(f[0]), w = Integer.parseInt(f[1]), h = Integer.parseInt(f[2]);
                        if (Integer.parseInt(f[3]) != sw) continue;
                        if (!isBaked(kind) || w <= 0 || h <= 0) continue;
                        final Bitmap bmp = bakeBitmap(kind, w, h, p);
                        main().post(() -> {
                            if (sSig != 0 && sSig != p.sig) return;   // a real (different) palette already won
                            sSig = p.sig;
                            final long k = key(kind, w, h);
                            if (!CACHE.containsKey(k)) CACHE.put(k, bmp);
                        });
                    }
                } catch (Throwable ignored) { }
            });
        } catch (Throwable ignored) { }
    }

    /** First time a size is baked this process: remember it (off the UI thread) for the next cold start. */
    private static void remember(Context app, int kind, int w, int h) {
        final String e = kind + ":" + w + ":" + h + ":" + NeonExec.screenW(app);
        if (!SEEN.add(e)) return;
        io().execute(() -> {
            try { NeonExec.lruPut(NeonExec.prefs(app), PREF_KEY, e, MAX_SIZES); }
            catch (Throwable ignored) { }
        });
    }

    /** Thread-safe: owns its Paints/RectF, touches no shared state. */
    private static Bitmap bakeBitmap(int kind, int w, int h, Pal p) {
        final float d = p.d;
        final Paint fill = new Paint(Paint.ANTI_ALIAS_FLAG);
        final Paint stroke = new Paint(Paint.ANTI_ALIAS_FLAG);
        stroke.setStyle(Paint.Style.STROKE);
        final RectF r = new RectF();
        final Bitmap bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888);
        bmp.setDensity(Bitmap.DENSITY_NONE);
        final Canvas c = new Canvas(bmp);
        switch (kind) {
            case ROW: {
                final float in = d / 2f;
                r.set(in, in, w - in, h - in);
                final float rad = Math.min(30f * d, Math.min(r.width(), r.height()) / 2f);
                fill.setShader(new LinearGradient(r.left, 0, r.right, 0, p.cardTop, p.cardBottom, Shader.TileMode.CLAMP));
                stroke.setColor(p.line);
                stroke.setStrokeWidth(d);
                c.drawRoundRect(r, rad, rad, fill);
                c.drawRoundRect(r, rad, rad, stroke);
                break;
            }
            case SEARCH: {
                float in = 1.5f * d;   // layer 1: 3dp glow ring
                r.set(in, in, w - in, h - in);
                float rad = Math.min(24f * d, Math.min(r.width(), r.height()) / 2f);
                stroke.setColor(0x331BF25E);
                stroke.setStrokeWidth(3f * d);
                c.drawRoundRect(r, rad, rad, stroke);
                final float off = d;   // layer 2: 1dp-inset surface with 1.2dp stroke
                in = off + 0.6f * d;
                r.set(in, in, w - in, h - in);
                rad = Math.min(23f * d, Math.min(w - 2 * off, h - 2 * off) / 2f);
                fill.setColor(p.surface);
                c.drawRoundRect(r, rad, rad, fill);
                stroke.setColor(0xCC1BF25E);
                stroke.setStrokeWidth(1.2f * d);
                c.drawRoundRect(r, rad, rad, stroke);
                break;
            }
            case CHIP_ON: {
                r.set(0, 0, w, h);
                final float rad = Math.min(18f * d, Math.min(w, h) / 2f);
                fill.setShader(new LinearGradient(0, 0, 0, h, 0xFF1BF25E, 0xFF00B83F, Shader.TileMode.CLAMP));
                c.drawRoundRect(r, rad, rad, fill);
                break;
            }
            case NAV_SEL: {   // GradientDrawable TOP_BOTTOM 0x1A00E652→0x4D00C845, r30, 1dp stroke
                final float in = d / 2f;
                r.set(in, in, w - in, h - in);
                final float rad = Math.min(30f * d, Math.min(r.width(), r.height()) / 2f);
                fill.setShader(new LinearGradient(0, r.top, 0, r.bottom, 0x1A00E652, 0x4D00C845, Shader.TileMode.CLAMP));
                stroke.setColor(0xAA1BF25E);
                stroke.setStrokeWidth(d);
                c.drawRoundRect(r, rad, rad, fill);
                c.drawRoundRect(r, rad, rad, stroke);
                break;
            }
            default: {   // CHIP_OFF / NAV_BAR
                final float in = d / 2f;
                r.set(in, in, w - in, h - in);
                final float rad = Math.min((kind == NAV_BAR ? 32f : 18f) * d, Math.min(r.width(), r.height()) / 2f);
                fill.setColor(p.surface);
                stroke.setColor(p.line);
                stroke.setStrokeWidth(d);
                c.drawRoundRect(r, rad, rad, fill);
                c.drawRoundRect(r, rad, rad, stroke);
                break;
            }
        }
        bmp.prepareToDraw();   // upload now (off the draw path when called from the bake thread)
        return bmp;
    }

    // ───────────────────────── the drawable ─────────────────────────

    private static final class Shape extends Drawable {
        private final int kind;
        private final Pal pal;
        private final Context app;
        private final Context appForUnbaked;
        private final Paint fill, stroke;     // null for baked kinds (ROW/SEARCH/CHIP_*)
        private final RectF r;
        private Bitmap baked;
        private int bakedH, bakedW;
        private Rect src, dst;   // ROW 3-slice only

        Shape(Context c, int kind) {
            this.kind = kind;
            pal = pal(c);
            final boolean isBaked = isBaked(kind);
            app = isBaked ? (c.getApplicationContext() != null ? c.getApplicationContext() : c) : null;
            appForUnbaked = isBaked ? null : (c.getApplicationContext() != null ? c.getApplicationContext() : c);
            if (isBaked) { fill = null; stroke = null; r = null; return; }
            r = new RectF();
            switch (kind) {
                case AVATAR: fill = pal.avFill; stroke = pal.avStroke; break;
                case BTN:    fill = pal.btnFill; stroke = pal.btnStroke; break;
                case DOT:    fill = pal.dotFill; stroke = pal.dotStroke; break;
                case MASK:   fill = pal.maskFill; stroke = null; break;
                default:     fill = pal.badgeFill; stroke = null; break;   // BADGE: solid pill, no stroke
            }
        }

        @Override protected void onBoundsChange(Rect b) {
            if (baked != null && isBaked(kind)) {   // v1203: same baked size after a re-layout -> keep it, skip the LRU lookup
                final int w = b.width(), h = b.height();
                final int tw, th;
                if (kind == ROW) { tw = w; th = rowBakeH(h, pal.d); }
                else { tw = Math.min(w, capW(pal.d)); th = h; }
                if (tw == bakedW && th == bakedH && tw > 0 && th > 0) return;
            }
            baked = null;
        }

        @Override public void draw(Canvas c) {
            final Rect b = getBounds();
            if (b.isEmpty()) return;
            if (isBaked(kind)) {
                final int w = b.width(), h = b.height();
                if (baked == null) {
                    if (kind == ROW) { bakedW = w; bakedH = rowBakeH(h, pal.d); }
                    else { bakedW = Math.min(w, capW(pal.d)); bakedH = h; }   // v1202: one bitmap per height, any width
                    baked = bake(bakedW, bakedH);
                }
                if (w == bakedW && h == bakedH) {
                    c.drawBitmap(baked, b.left, b.top, null);
                    return;
                }
                if (src == null) { src = new Rect(); dst = new Rect(); }
                if (kind == ROW) {   // taller than the baked slice: top cap, stretched 1px middle, bottom cap
                    final int half = bakedH / 2, rest = bakedH - half;
                    src.set(0, 0, w, half);
                    dst.set(b.left, b.top, b.right, b.top + half);
                    c.drawBitmap(baked, src, dst, null);
                    src.set(0, half, w, half + 1);
                    dst.set(b.left, b.top + half, b.right, b.bottom - rest);
                    c.drawBitmap(baked, src, dst, null);
                    src.set(0, half, w, bakedH);
                    dst.set(b.left, b.bottom - rest, b.right, b.bottom);
                    c.drawBitmap(baked, src, dst, null);
                } else {   // wider than the baked slice: left cap, stretched 1px column, right cap
                    final int half = bakedW / 2, rest = bakedW - half;
                    src.set(0, 0, half, h);
                    dst.set(b.left, b.top, b.left + half, b.bottom);
                    c.drawBitmap(baked, src, dst, null);
                    src.set(half, 0, half + 1, h);
                    dst.set(b.left + half, b.top, b.right - rest, b.bottom);
                    c.drawBitmap(baked, src, dst, null);
                    src.set(half, 0, bakedW, h);
                    dst.set(b.right - rest, b.top, b.right, b.bottom);
                    c.drawBitmap(baked, src, dst, null);
                }
                return;
            }
            r.set(b);
            if (kind == BADGE) {
                final float rad = Math.min(r.width(), r.height()) / 2f;
                c.drawRoundRect(r, rad, rad, fill);
            } else if (kind == MASK) {   // v1203: 30dp corners, clamped to half the short side (same as the XML shape)
                final float rad = Math.min(30f * pal.d, Math.min(r.width(), r.height()) / 2f);
                c.drawRoundRect(r, rad, rad, fill);
            } else {   // AVATAR / BTN / DOT: oval, stroke centred on the edge inset by half its width
                final float in = stroke.getStrokeWidth() / 2f;
                r.inset(in, in);
                c.drawOval(r, fill);
                c.drawOval(r, stroke);
            }
        }

        private Bitmap bake(int w, int h) {
            checkSig(pal.sig);
            final long k = key(kind, w, h);
            Bitmap bmp = CACHE.get(k);
            if (bmp != null) return bmp;
            bmp = bakeBitmap(kind, w, h, pal);
            CACHE.put(k, bmp);
            remember(app, kind, w, h);
            return bmp;
        }

        @Override public void setAlpha(int a) { }
        @Override public void setColorFilter(ColorFilter f) { }
        @Override public int getOpacity() { return PixelFormat.TRANSLUCENT; }

        @Override public ConstantState getConstantState() {
            final Context ctx = app != null ? app : null;
            if (ctx == null && isBaked(kind)) return null;
            final Context cc = ctx != null ? ctx : appForUnbaked;
            if (cc == null) return null;
            return shapeState(cc, kind);
        }
    }

    // v1205: one immutable ConstantState per kind. Shape.getConstantState() used to allocate a fresh anonymous
    // object per call, and RippleDrawable / InsetDrawable / LayerState copy their children through it on every
    // newDrawable() — i.e. once per ViewHolder for row(), chip(), headerButton(), chatRowRipple().
    // The state only holds (app context, kind); the palette is re-read in the Shape constructor, so sharing is safe.
    private static final Drawable.ConstantState[] sShapeStates = new Drawable.ConstantState[11];
    private static Context sShapeStatesCtx;

    private static Drawable.ConstantState shapeState(Context cc, int kind) {
        if (sShapeStatesCtx != cc) {
            java.util.Arrays.fill(sShapeStates, null);
            sShapeStatesCtx = cc;
        }
        Drawable.ConstantState cs = sShapeStates[kind];
        if (cs == null) {
            cs = new ShapeState(cc, kind);
            sShapeStates[kind] = cs;
        }
        return cs;
    }

    private static final class ShapeState extends Drawable.ConstantState {
        private final Context cc;
        private final int k;
        ShapeState(Context cc, int k) { this.cc = cc; this.k = k; }
        @Override public Drawable newDrawable() { return new Shape(cc, k); }
        @Override public int getChangingConfigurations() { return 0; }
    }
}
