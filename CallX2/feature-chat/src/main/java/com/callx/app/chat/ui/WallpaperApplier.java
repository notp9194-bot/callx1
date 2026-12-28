package com.callx.app.chat.ui;

import android.app.Activity;
import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.drawable.BitmapDrawable;
import android.graphics.drawable.ColorDrawable;
import java.util.Map;
import android.net.Uri;
import android.view.View;
import android.widget.ImageView;

import com.bumptech.glide.Glide;
import com.bumptech.glide.load.engine.DiskCacheStrategy;
import com.callx.app.utils.ChatWallpaperManager;

/**
 * v1072 — the ONE place that paints a chat wallpaper onto the background ImageView (1:1 chat and group
 * chat used to carry two diverging copies).
 *
 * Why this is faster than the old path:
 *  - Baked wallpapers are already screen-aspect JPEGs (see BubblePreviewActivity), so the load is a
 *    single small decode at exactly the view size: no runtime crop, no oversize decode.
 *  - Local baked files skip Glide's disk cache entirely (DiskCacheStrategy.NONE) — copying a file we
 *    already own into the disk cache was pure waste.
 *  - No crossfade (dontAnimate) -> no extra draw passes on first chat frame.
 *  - Repeat calls with an unchanged value are a single tag compare (no Glide request at all).
 *  - {@link #preload} warms the memory cache the moment the user taps Apply, so the chat shows the
 *    wallpaper on its first frame after returning.
 * Legacy wallpapers (raw gallery content:// uri saved by older builds) still work: they now decode at
 * real screen size instead of a 720x720 square, and keep the disk cache because the source is remote.
 */
public final class WallpaperApplier {

    private WallpaperApplier() {}

    /** What the view currently shows. Stored as the view tag so the unchanged path is two int/ref compares. */
    private static final class Painted {
        final String chatId, value;
        final int version;
        final boolean glide;     // a Glide request may be attached to the view (only then is clear() needed)
        Painted(String chatId, String value, int version, boolean glide) {
            this.chatId = chatId; this.value = value; this.version = version; this.glide = glide;
        }
    }

    /** Applies the effective wallpaper for {@code chatId} to {@code iv}. Safe to call repeatedly. */
    public static void apply(Activity act, ImageView iv, String chatId) {
        if (iv == null || act == null || act.isDestroyed()) return;
        final int ver = ChatWallpaperManager.sVersion;
        final Object tag = iv.getTag();
        if (tag instanceof Painted) {
            final Painted p = (Painted) tag;
            // nothing was written since the last paint and same chat -> no prefs lookup, no work at all
            if (p.version == ver && java.util.Objects.equals(p.chatId, chatId)) {
                reassertRootBackground(iv);
                return;
            }
        }
        final String value = ChatWallpaperManager.get(act).getEffectiveWallpaper(chatId);
        final boolean prevGlide = tag instanceof Painted && ((Painted) tag).glide;
        if (tag instanceof Painted && java.util.Objects.equals(((Painted) tag).value, value)) {
            iv.setTag(new Painted(chatId, value, ver, prevGlide));   // version moved but our wallpaper did not
            reassertRootBackground(iv);
            return;
        }

        if (value == null) {
            if (prevGlide) Glide.with(act).clear(iv);          // Glide.with() lookup only when a request exists
            iv.setImageDrawable(null);
            iv.setVisibility(View.GONE);
            restoreRootBackground(iv);                          // no wallpaper -> root paints its own bg again
            iv.setTag(new Painted(chatId, null, ver, false));
        } else if (ChatWallpaperManager.isColorValue(value)) {
            if (prevGlide) Glide.with(act).clear(iv);
            final int color = ChatWallpaperManager.parseColor(value);
            if (android.graphics.Color.alpha(color) == 255) {
                // v1449: opaque solid colour = the ROOT background itself. No full-screen ImageView at all:
                // one fill instead of two, nothing to pin, and the keyboard translate-only path stays allowed.
                iv.setImageDrawable(null);
                iv.setVisibility(View.GONE);
                setRootColor(iv, color);
            } else {
                // translucent colour needs the chat bg behind it -> keep the ImageView layer
                iv.setImageDrawable(new ColorDrawable(color));
                iv.setVisibility(View.VISIBLE);
                restoreRootBackground(iv);
            }
            iv.setTag(new Painted(chatId, value, ver, false));
        } else {
            final Bitmap hit = cached(value);
            if (hit != null) {
                // FAST PATH: baked wallpaper already decoded (hardware bitmap): no Glide request, no builder,
                // no executor hop, no stats listener: one BitmapDrawable and the first frame has it.
                if (prevGlide) Glide.with(act).clear(iv);
                paintBitmap(act, iv, hit);
                iv.setTag(new Painted(chatId, value, ver, false));
                return;
            }
            final boolean owned = ChatWallpaperManager.get(act).isOwnedFile(value);
            if (owned) {
                // v1449: baked local file not decoded yet (first open after process start). Do NOT start a second
                // decode through Glide: wait for the decode preloadFor() already started (or start it now) and paint
                // the moment it lands. Glide stays only as a fallback if the decode fails.
                if (prevGlide) Glide.with(act).clear(iv);
                final Painted p = new Painted(chatId, value, ver, false);
                iv.setTag(p);
                iv.setVisibility(View.VISIBLE);
                whenDecoded(act.getApplicationContext(), value, bmp -> {
                    if (!stillWants(iv, value) || act.isDestroyed()) return;   // another wallpaper took over
                    if (bmp != null) {
                        paintBitmap(act, iv, bmp);
                    } else {
                        final Painted g = new Painted(chatId, value, ver, true);
                        iv.setTag(g);
                        glideInto(act, iv, value, g, true);
                    }
                });
                return;
            }
            // legacy gallery uri (remote-like source): Glide with disk cache + dashboard stats
            final Painted g = new Painted(chatId, value, ver, true);
            iv.setTag(g);
            iv.setVisibility(View.VISIBLE);
            glideInto(act, iv, value, g, false);
        }
    }

    /** Shows a decoded wallpaper and drops the (now fully covered) root background. */
    private static void paintBitmap(Activity act, ImageView iv, Bitmap bmp) {
        iv.setImageDrawable(new BitmapDrawable(act.getResources(), bmp));
        iv.setVisibility(View.VISIBLE);
        hideRootBackground(iv);
    }

    private static void glideInto(Activity act, ImageView iv, String value, Painted painted, boolean owned) {
        com.bumptech.glide.RequestBuilder<android.graphics.drawable.Drawable> rb = request(act, value);
        // dashboard stats only for legacy gallery uris; the baked local file needs no per-load bookkeeping
        if (!owned) rb = rb.listener(com.callx.app.cache.CacheDashboardStats.glideListener(act, "wallpaper:" + value));
        rb = rb.addListener(new com.bumptech.glide.request.RequestListener<android.graphics.drawable.Drawable>() {
            @Override public boolean onLoadFailed(com.bumptech.glide.load.engine.GlideException e, Object model,
                    com.bumptech.glide.request.target.Target<android.graphics.drawable.Drawable> t, boolean first) {
                return false;
            }
            @Override public boolean onResourceReady(android.graphics.drawable.Drawable r, Object model,
                    com.bumptech.glide.request.target.Target<android.graphics.drawable.Drawable> t,
                    com.bumptech.glide.load.DataSource ds, boolean first) {
                if (iv.getTag() == painted || stillWants(iv, value)) hideRootBackground(iv);   // wallpaper is on screen: root bg is overdraw
                return false;
            }
        });
        rb.into(iv);
        if (owned) decodeAsync(act.getApplicationContext(), value, null);   // next open uses the fast path
    }

    // ── root background (overdraw) ───────────────────────────────────────────
    // While an opaque wallpaper covers the whole chat, the root's own opaque background is a full-screen fill that is
    // never visible. It is dropped then and put back the moment the wallpaper goes away / is not painted yet.
    private static final java.util.WeakHashMap<View, android.graphics.drawable.Drawable> ORIG_BG =
            new java.util.WeakHashMap<>();

    private static View rootOf(ImageView iv) {
        final android.view.ViewParent outer = iv.getParent() != null ? iv.getParent().getParent() : null;
        return outer instanceof View ? (View) outer : null;
    }

    private static void applyRootBg(ImageView iv, int mode, android.graphics.drawable.Drawable color) {
        final View root = rootOf(iv);
        if (root == null) return;
        if (!ORIG_BG.containsKey(root)) ORIG_BG.put(root, root.getBackground());
        final android.graphics.drawable.Drawable want =
                mode == 0 ? ORIG_BG.get(root) : mode == 1 ? null : color;
        if (root.getBackground() != want) root.setBackground(want);
        ROOT_STATE.put(root, new int[] { mode, mode == 2 ? ((ColorDrawable) color).getColor() : 0 });
    }

    /** What the wallpaper last asked of the root: {mode, solid colour}. */
    private static final java.util.WeakHashMap<View, int[]> ROOT_STATE = new java.util.WeakHashMap<>();

    /**
     * v1567: ChatThemeManager.applyScreenTheme() repaints the root on every theme re-apply, while apply() returns
     * early for an unchanged wallpaper. That brought back the hidden full-screen fill under a photo wallpaper, and
     * painted over a solid colour wallpaper. Puts the wallpaper's root state back; no-op when nothing changed.
     */
    public static void reassertRootBackground(ImageView iv) {
        final View root = iv != null ? rootOf(iv) : null;
        if (root == null) return;
        final int[] state = ROOT_STATE.get(root);
        if (state == null || state[0] == 0) return;      // theme background is the right one
        final android.graphics.drawable.Drawable cur = root.getBackground();
        if (cur == null) {
            if (state[0] == 1) return;
        } else if (state[0] == 2 && cur instanceof ColorDrawable && ((ColorDrawable) cur).getColor() == state[1]) {
            return;
        }
        if (cur != null) ORIG_BG.put(root, cur);         // freshest theme background, for when the wallpaper is removed
        root.setBackground(state[0] == 1 ? null : new ColorDrawable(state[1]));
    }

    /** Root paints its own background again (no wallpaper / translucent colour / not painted yet). */
    private static void restoreRootBackground(ImageView iv) { applyRootBg(iv, 0, null); }

    /** An opaque wallpaper covers the whole chat: the root background would be a hidden full-screen fill. */
    private static void hideRootBackground(ImageView iv) { applyRootBg(iv, 1, null); }

    /** Opaque solid-colour wallpaper: the root background IS the wallpaper. */
    private static void setRootColor(ImageView iv, int color) { applyRootBg(iv, 2, new ColorDrawable(color)); }

    /** True while the view's wallpaper is still the one this callback was started for (tag may be re-created). */
    private static boolean stillWants(ImageView iv, String value) {
        final Object t = iv.getTag();
        return t instanceof Painted && java.util.Objects.equals(((Painted) t).value, value);
    }

    /**
     * v1073: start decoding this chat's wallpaper into Glide's memory cache NOW (call as soon as the chat
     * id is known, before the layout inflates). The decode runs on Glide's executor in parallel with the
     * inflate, so the later {@code into(view)} is a synchronous memory-cache hit: no pop-in, no main
     * thread decode.
     */
    public static void preloadFor(Context ctx, String chatId) {
        try {
            preload(ctx, ChatWallpaperManager.get(ctx).getEffectiveWallpaper(chatId));
        } catch (Throwable ignored) { /* best effort */ }
    }

    /** Warms Glide's memory cache for a freshly saved wallpaper (call right after saving). */
    public static void preload(Context ctx, String value) {
        if (value == null || ChatWallpaperManager.isColorValue(value)) return;
        try {
            final Context app = ctx.getApplicationContext();
            if (ChatWallpaperManager.get(app).isOwnedFile(value)) {
                decodeAsync(app, value);            // no-op when already cached / in flight
                return;
            }
            if (value.equals(sGlideWarm)) return;   // already requested: don't rebuild the request every chat open
            sGlideWarm = value;
            request(app, value).preload(width(ctx), height(ctx));
        } catch (Throwable ignored) { /* best effort */ }
    }

    // ── decoded baked-wallpaper cache ────────────────────────────────────────
    // Up to 3 recently used baked wallpapers as HARDWARE bitmaps (GPU memory, texture already uploaded).
    // SoftReference: the system may drop them under pressure; apply() then just falls back to Glide.
    private static final java.util.LinkedHashMap<String, java.lang.ref.SoftReference<Bitmap>> CACHE =
            new java.util.LinkedHashMap<String, java.lang.ref.SoftReference<Bitmap>>(4, 0.75f, true) {
                @Override protected boolean removeEldestEntry(Map.Entry<String, java.lang.ref.SoftReference<Bitmap>> e) {
                    return size() > 3;
                }
            };
    private static final java.util.HashSet<String> IN_FLIGHT = new java.util.HashSet<>();
    private static volatile String sGlideWarm;
    private static final java.util.concurrent.ExecutorService DEC =
            java.util.concurrent.Executors.newSingleThreadExecutor(r -> {
                final Thread t = new Thread(r, "wallpaper-decode");
                t.setPriority(Thread.MIN_PRIORITY + 1);
                return t;
            });

    private static Bitmap cached(String value) {
        synchronized (CACHE) {
            final java.lang.ref.SoftReference<Bitmap> r = CACHE.get(value);
            final Bitmap b = r != null ? r.get() : null;
            if (b != null && !b.isRecycled()) return b;
            if (r != null) CACHE.remove(value);
            return null;
        }
    }

    /** Callers waiting for an in-flight decode (value -> callbacks). Guarded by CACHE. */
    private static final java.util.HashMap<String, java.util.ArrayList<java.util.function.Consumer<Bitmap>>> WAITERS =
            new java.util.HashMap<>();
    private static final android.os.Handler MAIN = new android.os.Handler(android.os.Looper.getMainLooper());

    private static void decodeAsync(Context app, String value) {
        decodeAsync(app, value, null);
    }

    /** Runs {@code cb} on the main thread with the decoded bitmap (null if the decode failed). */
    private static void whenDecoded(Context app, String value, java.util.function.Consumer<Bitmap> cb) {
        decodeAsync(app, value, cb);
    }

    private static void decodeAsync(Context app, String value, java.util.function.Consumer<Bitmap> cb) {
        synchronized (CACHE) {
            final Bitmap have = cached(value);
            if (have != null) {
                if (cb != null) MAIN.post(() -> cb.accept(have));
                return;
            }
            if (cb != null) {
                java.util.ArrayList<java.util.function.Consumer<Bitmap>> l = WAITERS.get(value);
                if (l == null) { l = new java.util.ArrayList<>(2); WAITERS.put(value, l); }
                l.add(cb);
            }
            if (!IN_FLIGHT.add(value)) return;   // already decoding: the waiter above gets called when it lands
        }
        DEC.execute(() -> {
            Bitmap b = null;
            try {
                final String path = Uri.parse(value).getPath();
                final BitmapFactory.Options o = new BitmapFactory.Options();
                if (android.os.Build.VERSION.SDK_INT >= 26) o.inPreferredConfig = Bitmap.Config.HARDWARE;
                b = BitmapFactory.decodeFile(path, o);
                if (b == null && o.inPreferredConfig == Bitmap.Config.HARDWARE) {
                    o.inPreferredConfig = Bitmap.Config.ARGB_8888;
                    b = BitmapFactory.decodeFile(path, o);
                    if (b != null) b.prepareToDraw();   // software fallback: upload the texture off the first frame
                }
            } catch (Throwable ignored) { /* best effort: Glide path keeps working */ }
            final Bitmap result = b;
            final java.util.ArrayList<java.util.function.Consumer<Bitmap>> waiting;
            synchronized (CACHE) {
                if (result != null) CACHE.put(value, new java.lang.ref.SoftReference<>(result));
                IN_FLIGHT.remove(value);
                waiting = WAITERS.remove(value);
            }
            if (waiting != null) MAIN.post(() -> { for (java.util.function.Consumer<Bitmap> w : waiting) w.accept(result); });
        });
    }

    private static com.bumptech.glide.RequestBuilder<android.graphics.drawable.Drawable> request(Context ctx, String value) {
        final boolean owned = ChatWallpaperManager.get(ctx).isOwnedFile(value);
        return Glide.with(ctx)
                .load(Uri.parse(value))
                .diskCacheStrategy(owned ? DiskCacheStrategy.NONE : DiskCacheStrategy.RESOURCE)
                .centerCrop()
                .override(width(ctx), height(ctx))
                .dontAnimate();
    }

    /** Output / decode width: screen width capped at 1080 (more pixels are invisible behind bubbles). */
    public static int width(Context ctx) {
        final int w = ctx.getResources().getDisplayMetrics().widthPixels;
        return Math.min(w, 1080);
    }

    /** Height keeps the real screen aspect so the baked file and the view match exactly. */
    public static int height(Context ctx) {
        final android.util.DisplayMetrics dm = ctx.getResources().getDisplayMetrics();
        final int w = width(ctx);
        return Math.round(w * (dm.heightPixels / (float) dm.widthPixels));
    }
}
