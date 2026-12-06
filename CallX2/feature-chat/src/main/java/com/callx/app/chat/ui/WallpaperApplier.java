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
            if (p.version == ver && java.util.Objects.equals(p.chatId, chatId)) return;
        }
        final String value = ChatWallpaperManager.get(act).getEffectiveWallpaper(chatId);
        final boolean prevGlide = tag instanceof Painted && ((Painted) tag).glide;
        if (tag instanceof Painted && java.util.Objects.equals(((Painted) tag).value, value)) {
            iv.setTag(new Painted(chatId, value, ver, prevGlide));   // version moved but our wallpaper did not
            return;
        }

        if (value == null) {
            if (prevGlide) Glide.with(act).clear(iv);          // Glide.with() lookup only when a request exists
            iv.setImageDrawable(null);
            iv.setVisibility(View.GONE);
            iv.setTag(new Painted(chatId, null, ver, false));
        } else if (ChatWallpaperManager.isColorValue(value)) {
            if (prevGlide) Glide.with(act).clear(iv);
            iv.setImageDrawable(new ColorDrawable(ChatWallpaperManager.parseColor(value)));
            iv.setVisibility(View.VISIBLE);
            iv.setTag(new Painted(chatId, value, ver, false));
        } else {
            final Bitmap hit = cached(value);
            if (hit != null) {
                // FAST PATH: baked wallpaper already decoded (hardware bitmap): no Glide request, no builder,
                // no executor hop, no stats listener — one BitmapDrawable and the first frame has it.
                if (prevGlide) Glide.with(act).clear(iv);
                iv.setImageDrawable(new BitmapDrawable(act.getResources(), hit));
                iv.setVisibility(View.VISIBLE);
                iv.setTag(new Painted(chatId, value, ver, false));
                return;
            }
            iv.setTag(new Painted(chatId, value, ver, true));
            iv.setVisibility(View.VISIBLE);
            final boolean owned = ChatWallpaperManager.get(act).isOwnedFile(value);
            com.bumptech.glide.RequestBuilder<android.graphics.drawable.Drawable> rb = request(act, value);
            // dashboard stats only for legacy gallery uris; the baked local file needs no per-load bookkeeping
            if (!owned) rb = rb.listener(com.callx.app.cache.CacheDashboardStats.glideListener(act, "wallpaper:" + value));
            rb.into(iv);
            if (owned) decodeAsync(act.getApplicationContext(), value);   // next open uses the fast path
        }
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

    private static void decodeAsync(Context app, String value) {
        synchronized (CACHE) {
            if (cached(value) != null || !IN_FLIGHT.add(value)) return;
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
                }
            } catch (Throwable ignored) { /* best effort: Glide path keeps working */ }
            synchronized (CACHE) {
                if (b != null) CACHE.put(value, new java.lang.ref.SoftReference<>(b));
                IN_FLIGHT.remove(value);
            }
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
