package com.callx.app.ui;

import android.content.Context;
import android.content.res.ColorStateList;
import android.content.res.TypedArray;
import android.graphics.drawable.ColorDrawable;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
import android.graphics.drawable.StateListDrawable;
import android.util.SparseArray;

/**
 * Default-theme counterpart of {@link NeonDrawables}: row / chip / badge / header backgrounds are built ONCE,
 * kept as a shared ConstantState, and every ViewHolder / view only gets a cheap newDrawable().
 * No XML parse, no ?attr resolve, no selector/shape inflation per ViewHolder.
 *
 * Pixel output matches the old XML drawables (same colours, radii, ripple mask).
 * UI thread only. State is rebuilt automatically on day/night (uiMode) or density change.
 */
public final class DefaultDrawables {
    private DefaultDrawables() { }

    private static int sKey = Integer.MIN_VALUE;

    /** uiMode/density change → drop every cached state (colours are theme dependent). */
    private static void check(Context c) {
        final android.content.res.Resources r = c.getResources();
        final int key = r.getConfiguration().uiMode * 31 + Float.floatToIntBits(r.getDisplayMetrics().density);
        if (key == sKey) return;
        sKey = key;
        sHl = null;
        sSelectable = sCallRow = sChatRowRipple = sHeaderBtn = sBorderless = null;
        sPill.clear();
        sSolid.clear();
        sRes.clear();
        sCsl.clear();
    }

    private static Drawable fresh(Drawable.ConstantState cs, Context c) {
        return cs.newDrawable(c.getResources());
    }

    // ───────────────────────── ripple colour (colorControlHighlight), resolved once ─────────────────────────

    private static ColorStateList sHl;

    private static ColorStateList highlight(Context c) {
        if (sHl != null) return sHl;
        final TypedArray ta = c.obtainStyledAttributes(new int[]{android.R.attr.colorControlHighlight});
        try {
            final ColorStateList l = ta.getColorStateList(0);
            sHl = l != null ? l : ColorStateList.valueOf(0x1F000000);
        } finally {
            ta.recycle();
        }
        return sHl;
    }

    // ───────────────────────── factories ─────────────────────────

    private static Drawable.ConstantState sSelectable;

    /** Replaces android:background="?attr/selectableItemBackground" (status rows): bounded ripple, shared state. */
    public static Drawable selectable(Context c) {
        check(c);
        if (sSelectable == null) {
            final Drawable d = new RippleDrawable(highlight(c), null, new ColorDrawable(0xFF000000));
            sSelectable = d.getConstantState();
            if (sSelectable == null) return d;
        }
        return fresh(sSelectable, c);
    }

    private static Drawable.ConstantState sCallRow;

    /** Replaces bg_call_row.xml: grey ripple, tint while activated (selection). */
    public static Drawable callRow(Context c) {
        check(c);
        if (sCallRow == null) {
            final StateListDrawable s = new StateListDrawable();
            s.addState(new int[]{android.R.attr.state_activated}, new ColorDrawable(0x335B5BF6));
            final Drawable d = new RippleDrawable(ColorStateList.valueOf(0x26808080), s, new ColorDrawable(0xFF000000));
            sCallRow = d.getConstantState();
            if (sCallRow == null) return d;
        }
        return fresh(sCallRow, c);
    }

    private static Drawable.ConstantState sChatRowRipple;

    /** Replaces fg_chat_row_ripple.xml (chat-list row foreground): ripple with a 16dp rounded mask. */
    public static Drawable chatRowRipple(Context c) {
        check(c);
        if (sChatRowRipple == null) {
            final GradientDrawable mask = new GradientDrawable();
            mask.setShape(GradientDrawable.RECTANGLE);
            mask.setColor(0xFFFFFFFF);
            mask.setCornerRadius(16f * c.getResources().getDisplayMetrics().density);
            final Drawable d = new RippleDrawable(highlight(c), null, mask);
            sChatRowRipple = d.getConstantState();
            if (sChatRowRipple == null) return d;
        }
        return fresh(sChatRowRipple, c);
    }

    private static Drawable.ConstantState sHeaderBtn;

    /** Replaces bg_header_btn_ripple.xml: bounded circular ripple (3 header buttons share one state). */
    public static Drawable headerButton(Context c) {
        check(c);
        if (sHeaderBtn == null) {
            final GradientDrawable mask = new GradientDrawable();
            mask.setShape(GradientDrawable.OVAL);
            mask.setColor(0xFFFFFFFF);
            final Drawable d = new RippleDrawable(highlight(c), null, mask);
            sHeaderBtn = d.getConstantState();
            if (sHeaderBtn == null) return d;
        }
        return fresh(sHeaderBtn, c);
    }

    private static Drawable.ConstantState sBorderless;

    /** Replaces android:background="?attr/selectableItemBackgroundBorderless": unbounded ripple, shared state. */
    public static Drawable borderless(Context c) {
        check(c);
        if (sBorderless == null) {
            final Drawable d = new RippleDrawable(highlight(c), null, null);
            sBorderless = d.getConstantState();
            if (sBorderless == null) return d;
        }
        return fresh(sBorderless, c);
    }

    private static final SparseArray<Drawable.ConstantState> sPill = new SparseArray<>();

    /** Solid pill (corner radius 999dp in the XML = fully round): replaces bg_unread_badge.xml. */
    public static Drawable pill(Context c, int color) {
        check(c);
        Drawable.ConstantState cs = sPill.get(color);
        if (cs == null) {
            final GradientDrawable g = new GradientDrawable();
            g.setShape(GradientDrawable.RECTANGLE);
            g.setColor(color);
            g.setCornerRadius(999f * c.getResources().getDisplayMetrics().density);
            cs = g.getConstantState();
            if (cs == null) return g;
            sPill.put(color, cs);
        }
        return fresh(cs, c);
    }

    private static final SparseArray<Drawable.ConstantState> sSolid = new SparseArray<>();

    /** Solid rounded rectangle, one shared state per (colour, radiusDp). */
    public static Drawable round(Context c, int color, int radiusDp) {
        check(c);
        final int k = color * 31 + radiusDp;
        Drawable.ConstantState cs = sSolid.get(k);
        if (cs == null) {
            final GradientDrawable g = new GradientDrawable();
            g.setShape(GradientDrawable.RECTANGLE);
            g.setColor(color);
            g.setCornerRadius(radiusDp * c.getResources().getDisplayMetrics().density);
            cs = g.getConstantState();
            if (cs == null) return g;
            sSolid.put(k, cs);
        }
        return fresh(cs, c);
    }

    // ───────────────────────── generic: any XML drawable, parsed once ─────────────────────────

    private static final SparseArray<Drawable.ConstantState> sRes = new SparseArray<>();

    /** Parses the XML drawable once (per day/night); every later call is a cheap newDrawable(). */
    public static Drawable res(Context c, int resId) {
        check(c);
        Drawable.ConstantState cs = sRes.get(resId);
        if (cs == null) {
            final Drawable d = androidx.core.content.ContextCompat.getDrawable(c, resId);
            if (d == null) return null;
            cs = d.getConstantState();
            if (cs == null) return d;
            sRes.put(resId, cs);
        }
        return fresh(cs, c);
    }

    private static final SparseArray<ColorStateList> sCsl = new SparseArray<>();

    /** Colour-state-list resource, parsed once (per day/night). */
    public static ColorStateList csl(Context c, int resId) {
        check(c);
        ColorStateList l = sCsl.get(resId);
        if (l == null) {
            l = androidx.core.content.ContextCompat.getColorStateList(c, resId);
            if (l != null) sCsl.put(resId, l);
        }
        return l;
    }

    /** Shared single-colour ColorStateList (FAB tints etc.), no allocation after the first call per colour. */
    private static final SparseArray<ColorStateList> sSolidCsl = new SparseArray<>();

    public static ColorStateList solidCsl(int color) {
        ColorStateList l = sSolidCsl.get(color);
        if (l == null) {
            l = ColorStateList.valueOf(color);
            sSolidCsl.put(color, l);
        }
        return l;
    }

    // ───────────────────────── v1213: cold-start prewarm ─────────────────────────

    /**
     * Parses the given XML drawables on a background thread (ContextCompat.getDrawable is thread-safe) and hands the
     * ConstantStates to the UI thread, so the first list/chip draw is a cheap newDrawable() instead of an XML parse.
     * Only pass drawables without ?attr references (the app context's theme is used here).
     */
    public static void prewarm(Context app, int... resIds) {
        if (resIds == null || resIds.length == 0) return;
        final Context ctx = app.getApplicationContext() != null ? app.getApplicationContext() : app;
        final android.os.Handler main = new android.os.Handler(android.os.Looper.getMainLooper());
        final Thread t = new Thread(() -> {
            try {
                final int n = resIds.length;
                final int[] ids = new int[n];
                final Drawable.ConstantState[] states = new Drawable.ConstantState[n];
                int m = 0;
                for (int id : resIds) {
                    try {
                        final Drawable d = androidx.core.content.ContextCompat.getDrawable(ctx, id);
                        final Drawable.ConstantState cs = d != null ? d.getConstantState() : null;
                        if (cs != null) { ids[m] = id; states[m] = cs; m++; }
                    } catch (Throwable ignored) { }
                }
                final int cnt = m;
                main.post(() -> {
                    check(ctx);
                    for (int i = 0; i < cnt; i++) {
                        if (sRes.get(ids[i]) == null) sRes.put(ids[i], states[i]);
                    }
                });
            } catch (Throwable ignored) { }
        }, "DefaultDrawables-prewarm");
        t.setPriority(Thread.MIN_PRIORITY);
        t.start();
    }
}
