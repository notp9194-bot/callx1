package com.callx.app.utils;

import android.content.Context;
import android.content.SharedPreferences;
import android.net.Uri;

import java.io.File;

/**
 * ChatWallpaperManager — Per-chat and global wallpaper storage.
 *
 * Only stores/retrieves URI strings. Loading into ImageView is done
 * by the caller (ChatActivity / GroupChatActivity) using Glide,
 * so this class stays Glide-free and safe for the :core module.
 *
 * Priority: per-chat > global > none (theme bg shows)
 *
 * Usage:
 *   String uri = ChatWallpaperManager.get(ctx).getEffectiveWallpaper(chatId);
 *   ChatWallpaperManager.get(ctx).setWallpaper(chatId, uri);
 *   ChatWallpaperManager.get(ctx).setGlobalWallpaper(uri);
 *   ChatWallpaperManager.get(ctx).clearWallpaper(chatId);
 *   ChatWallpaperManager.get(ctx).clearGlobalWallpaper();
 */
public class ChatWallpaperManager {

    private static final String PREF_NAME       = "chat_wallpaper_prefs";
    private static final String KEY_GLOBAL      = "wallpaper_global";
    private static final String PREFIX_PER_CHAT = "wallpaper_";

    // ── Solid-color wallpapers ───────────────────────────────────────────
    // Stored as "color:AARRGGBB" in the SAME string slot as an image URI —
    // getEffectiveWallpaper() stays a single string lookup either way.
    // A solid color is the lowest-cost wallpaper option that exists: no
    // Bitmap decode, no Glide disk/memory cache entry (nothing to evict
    // from the LRU), no GPU texture upload beyond a 1x1 fill — the caller
    // (ChatThemeController#applyWallpaper / GroupChatActivity#applyWallpaper)
    // detects this prefix and sets a plain ColorDrawable instead of loading
    // an image, which is what actually keeps scrolling smooth on top of it.
    private static final String COLOR_PREFIX = "color:";

    private static volatile ChatWallpaperManager instance;

    /**
     * v1073: bumped on EVERY write/clear. Painters compare (chatId, version) and skip even the
     * SharedPreferences lookup when nothing changed since their last paint.
     */
    public static volatile int sVersion;

    /** Single background thread for file deletes / orphan sweeps — never on the UI thread. */
    private static final java.util.concurrent.ExecutorService IO =
            java.util.concurrent.Executors.newSingleThreadExecutor(r -> {
                Thread t = new Thread(r, "wallpaper-io");
                t.setPriority(Thread.MIN_PRIORITY + 1);
                return t;
            });
    private final SharedPreferences prefs;
    private final File ctxFilesDir;

    private ChatWallpaperManager(Context ctx) {
        prefs = ctx.getApplicationContext()
                   .getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE);
        ctxFilesDir = ctx.getApplicationContext().getFilesDir();
    }

    public static ChatWallpaperManager get(Context ctx) {
        ChatWallpaperManager i = instance;
        if (i == null) {
            synchronized (ChatWallpaperManager.class) {
                i = instance;
                if (i == null) instance = i = new ChatWallpaperManager(ctx);
            }
        }
        return i;
    }

    // ── Save ──────────────────────────────────────────────────────────────

    public void setWallpaper(String chatId, Uri uri) {
        if (chatId == null || uri == null) return;
        final String key = PREFIX_PER_CHAT + chatId;
        final String old = prefs.getString(key, null);
        prefs.edit().putString(key, uri.toString()).apply();
        releaseIfUnused(old);
    }

    public void setGlobalWallpaper(Uri uri) {
        if (uri == null) return;
        final String old = prefs.getString(KEY_GLOBAL, null);
        prefs.edit().putString(KEY_GLOBAL, uri.toString()).apply();
        releaseIfUnused(old);
    }

    /** Sets a flat, low-CPU/GPU solid-color wallpaper for one chat/group. */
    public void setWallpaperColor(String chatId, int color) {
        if (chatId == null) return;
        final String key = PREFIX_PER_CHAT + chatId;
        final String old = prefs.getString(key, null);
        prefs.edit().putString(key, COLOR_PREFIX + Integer.toHexString(color)).apply();
        releaseIfUnused(old);
    }

    /** Sets a flat, low-CPU/GPU solid-color wallpaper as the global default. */
    public void setGlobalWallpaperColor(int color) {
        final String old = prefs.getString(KEY_GLOBAL, null);
        prefs.edit().putString(KEY_GLOBAL, COLOR_PREFIX + Integer.toHexString(color)).apply();
        releaseIfUnused(old);
    }

    // ── Clear ─────────────────────────────────────────────────────────────

    public void clearWallpaper(String chatId) {
        if (chatId == null) return;
        final String key = PREFIX_PER_CHAT + chatId;
        final String old = prefs.getString(key, null);
        prefs.edit().remove(key).apply();
        releaseIfUnused(old);
    }

    public void clearGlobalWallpaper() {
        final String old = prefs.getString(KEY_GLOBAL, null);
        prefs.edit().remove(KEY_GLOBAL).apply();
        releaseIfUnused(old);
    }

    // ── Query ─────────────────────────────────────────────────────────────

    /**
     * Returns the effective URI string for this chat, or null if none set.
     * Per-chat takes priority over global.
     */
    public String getEffectiveWallpaper(String chatId) {
        if (chatId != null) {
            String perChat = prefs.getString(PREFIX_PER_CHAT + chatId, null);
            if (perChat != null) return perChat;
        }
        return prefs.getString(KEY_GLOBAL, null);
    }

    public boolean hasPerChatWallpaper(String chatId) {
        return chatId != null && prefs.contains(PREFIX_PER_CHAT + chatId);
    }

    public boolean hasGlobalWallpaper() {
        return prefs.contains(KEY_GLOBAL);
    }

    // ── Solid-color helpers ──────────────────────────────────────────────

    /** True if the stored value (from getEffectiveWallpaper) is a solid color, not an image URI. */
    public static boolean isColorValue(String value) {
        return value != null && value.startsWith(COLOR_PREFIX);
    }

    /** Parses a "color:AARRGGBB" value back into an Android color int. Caller must check isColorValue() first. */
    public static int parseColor(String value) {
        return (int) Long.parseLong(value.substring(COLOR_PREFIX.length()), 16);
    }

    // ── Baked wallpaper files (v1072) ────────────────────────────────────
    // A picked photo is cropped/positioned by the user on the preview screen and then BAKED once into
    // a screen-aspect JPEG inside app-private storage ("files/chat_wallpapers"). The chat only ever
    // loads that small file: no gallery-URI permission to lose, no runtime crop/resample, and no
    // double decode. These helpers own that directory's lifecycle.

    /** Directory for baked wallpapers (created lazily). */
    public static File wallpaperDir(Context ctx) {
        File d = new File(ctx.getApplicationContext().getFilesDir(), "chat_wallpapers");
        if (!d.exists()) //noinspection ResultOfMethodCallIgnored
            d.mkdirs();
        return d;
    }

    /** True if {@code value} points to a baked file we own (file:// inside our wallpaper dir). */
    public boolean isOwnedFile(String value) {
        if (value == null || !value.startsWith("file:")) return false;
        try {
            final File f = new File(Uri.parse(value).getPath());
            final File dir = new File(ctxFilesDir, "chat_wallpapers");
            return f.getParentFile() != null && f.getParentFile().equals(dir);
        } catch (Throwable t) {
            return false;
        }
    }

    /** Deletes a baked file once no chat (and not the global slot) references it any more. */
    private void releaseIfUnused(String oldValue) {
        sVersion++;                                   // every mutation funnels through here
        if (!isOwnedFile(oldValue)) return;
        // prefs.getAll() copies the whole map and File.delete() hits disk -> off the UI thread
        IO.execute(() -> {
            for (java.util.Map.Entry<String, ?> e : prefs.getAll().entrySet()) {
                if (oldValue.equals(e.getValue())) return;   // still used elsewhere
            }
            try {
                //noinspection ResultOfMethodCallIgnored
                new File(Uri.parse(oldValue).getPath()).delete();
            } catch (Throwable ignored) { /* best effort */ }
        });
    }

    /**
     * v1073: call once from a background thread at app idle time. (1) Forces the prefs file to be parsed
     * so the first chat open never blocks on it; (2) sweeps baked files nobody references any more
     * (e.g. process killed between "file saved" and "pref written") that are older than 10 minutes.
     * Returns the global wallpaper value (may be null) so the caller can warm the image cache.
     */
    public String prewarm() {
        final String global = prefs.getString(KEY_GLOBAL, null);
        IO.execute(() -> {
            try {
                final File[] files = new File(ctxFilesDir, "chat_wallpapers").listFiles();
                if (files == null || files.length == 0) return;
                final java.util.HashSet<String> used = new java.util.HashSet<>();
                for (java.util.Map.Entry<String, ?> e : prefs.getAll().entrySet()) {
                    if (e.getValue() instanceof String) {
                        final String v = (String) e.getValue();
                        if (v.startsWith("file:")) used.add(new File(Uri.parse(v).getPath()).getName());
                    }
                }
                final long cutoff = System.currentTimeMillis() - 10 * 60 * 1000L;
                for (File f : files) {
                    if (!used.contains(f.getName()) && f.lastModified() < cutoff) {
                        //noinspection ResultOfMethodCallIgnored
                        f.delete();
                    }
                }
            } catch (Throwable ignored) { /* best effort */ }
        });
        return global;
    }
}
