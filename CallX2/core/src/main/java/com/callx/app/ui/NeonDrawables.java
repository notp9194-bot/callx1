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
            NAV_SEL = 8, NAV_BAR = 9;

    /** Kinds drawn as one shared baked bitmap. */
    private static boolean isBaked(int kind) { return kind <= CHIP_OFF || kind == NAV_SEL || kind == NAV_BAR; }

    // ───────────────────────── palette (static, built once per theme/density) ─────────────────────────

    private static final class Pal {
        final float d;
        final int surface, line, bg, cardTop, cardBottom, badge, sig;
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
        final int ix = Math.round(8f * pal(c).d), iy = Math.round(4f * pal(c).d);
        final Drawable card = new Shape(c, ROW);
        final Drawable ripple = new RippleDrawable(highlight(c), card, null);
        return new InsetDrawable(ripple, ix, iy, ix, iy);
    }

    /** Solid pill (neon notification badge). */
    public static Drawable badge(Context c) { return new Shape(c, BADGE); }

    /** Filter chip: selected = green gradient, idle = surface + hairline. */
    public static Drawable chip(Context c) {
        final StateListDrawable s = new StateListDrawable();
        s.addState(new int[]{android.R.attr.state_selected}, new Shape(c, CHIP_ON));
        s.addState(StateSet.WILD_CARD, new Shape(c, CHIP_OFF));
        return s;
    }

    /** Glowing search capsule (2-layer: 3dp glow stroke + surface with 1.2dp stroke). */
    public static Drawable search(Context c) { return new Shape(c, SEARCH); }

    /** MainActivity header avatar ring. */
    public static Drawable headerAvatar(Context c) { return new Shape(c, AVATAR); }

    /** MainActivity header round button (ripple over an oval). */
    public static Drawable headerButton(Context c) {
        return new RippleDrawable(highlight(c), new Shape(c, BTN), null);
    }

    /** Bottom-nav selected pill (green gradient + hairline), baked per size. */
    public static Drawable navSelected(Context c) { return new Shape(c, NAV_SEL); }

    /** Bottom-nav floating bar (surface + hairline, 32dp radius), baked per size. */
    public static Drawable navBar(Context c) { return new Shape(c, NAV_BAR); }

    /** Green online dot with background-coloured ring. */
    public static Drawable onlineDot(Context c) { return new Shape(c, DOT); }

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

    private static long key(int kind, int w, int h) {
        return ((long) w << 32) | ((long) h << 4) | kind;
    }

    // ───────────────────────── off-thread pre-bake ─────────────────────────

    private static final String PREF = "neon_drawables_sizes", PREF_KEY = "k";
    private static final int MAX_SIZES = 24;   // ≤ CACHE_MAX
    private static final Set<String> SEEN = new HashSet<>();   // UI thread only
    private static java.util.concurrent.ExecutorService sIo;
    private static android.os.Handler sMain;

    private static synchronized java.util.concurrent.ExecutorService io() {
        if (sIo == null) {
            sIo = java.util.concurrent.Executors.newSingleThreadExecutor(r -> {
                final Thread t = new Thread(r, "neon-bake");
                t.setDaemon(true);
                t.setPriority(Thread.NORM_PRIORITY - 1);
                return t;
            });
        }
        return sIo;
    }

    private static android.os.Handler main() {
        if (sMain == null) sMain = new android.os.Handler(android.os.Looper.getMainLooper());
        return sMain;
    }

    /** Call once from Application.onCreate (UI thread). Re-bakes, off the UI thread, every row/search/chip size seen
     *  on earlier runs, so the first list/fragment draw finds the bitmap already in CACHE and uploaded. */
    public static void prewarm(Context app) {
        try {
            final Context ctx = app.getApplicationContext() != null ? app.getApplicationContext() : app;
            final Pal p = pal(ctx);
            io().execute(() -> {
                try {
                    final Set<String> saved = ctx.getSharedPreferences(PREF, 0).getStringSet(PREF_KEY, null);
                    if (saved == null) return;
                    for (String e : new ArrayList<>(saved)) {
                        final String[] f = e.split(":");
                        if (f.length != 3) continue;
                        final int kind = Integer.parseInt(f[0]), w = Integer.parseInt(f[1]), h = Integer.parseInt(f[2]);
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
        final String e = kind + ":" + w + ":" + h;
        if (!SEEN.add(e)) return;
        io().execute(() -> {
            try {
                final android.content.SharedPreferences sp = app.getSharedPreferences(PREF, 0);
                final Set<String> cur = new HashSet<>(sp.getStringSet(PREF_KEY, new HashSet<String>()));
                if (cur.contains(e)) return;
                if (cur.size() >= MAX_SIZES) cur.clear();
                cur.add(e);
                sp.edit().putStringSet(PREF_KEY, cur).apply();
            } catch (Throwable ignored) { }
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
        private final Paint fill, stroke;     // null for baked kinds (ROW/SEARCH/CHIP_*)
        private final RectF r;
        private Bitmap baked;

        Shape(Context c, int kind) {
            this.kind = kind;
            pal = pal(c);
            final boolean isBaked = isBaked(kind);
            app = isBaked ? (c.getApplicationContext() != null ? c.getApplicationContext() : c) : null;
            if (isBaked) { fill = null; stroke = null; r = null; return; }
            final float d = pal.d;
            fill = new Paint(Paint.ANTI_ALIAS_FLAG);
            stroke = new Paint(Paint.ANTI_ALIAS_FLAG);
            r = new RectF();
            stroke.setStyle(Paint.Style.STROKE);
            fill.setStyle(Paint.Style.FILL);
            switch (kind) {
                case BADGE:
                    fill.setColor(pal.badge);
                    break;
                case AVATAR:
                    fill.setColor(pal.surface);
                    stroke.setColor(0xFF1BF25E);
                    stroke.setStrokeWidth(2f * d);
                    break;
                case BTN:
                    fill.setColor(pal.surface);
                    stroke.setColor(pal.line);
                    stroke.setStrokeWidth(d);
                    break;
                case DOT:
                    fill.setColor(0xFF1BF25E);
                    stroke.setColor(pal.bg);
                    stroke.setStrokeWidth(2f * d);
                    break;
                default:
                    break;
            }
        }

        @Override protected void onBoundsChange(Rect b) {
            baked = null;
        }

        @Override public void draw(Canvas c) {
            final Rect b = getBounds();
            if (b.isEmpty()) return;
            if (isBaked(kind)) {
                if (baked == null) baked = bake(b.width(), b.height());
                c.drawBitmap(baked, b.left, b.top, null);
                return;
            }
            r.set(b);
            if (kind == BADGE) {
                final float rad = Math.min(r.width(), r.height()) / 2f;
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
    }
}
