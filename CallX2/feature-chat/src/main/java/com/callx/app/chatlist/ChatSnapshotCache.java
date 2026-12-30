package com.callx.app.chatlist;

import android.content.Context;
import android.content.SharedPreferences;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.util.Log;
import androidx.annotation.Nullable;

import com.bumptech.glide.Glide;
import com.bumptech.glide.load.engine.DiskCacheStrategy;
import com.bumptech.glide.request.RequestOptions;
import com.callx.app.cache.AvatarVersionSyncManager;
import com.callx.app.cache.ChatAvatarBinder;
import com.callx.app.models.User;
import com.callx.app.utils.AppBgExecutor;
import com.callx.app.utils.AppThermalManager;
import com.callx.app.utils.FirebaseUtils;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.util.ArrayList;
import java.util.List;

/**
 * ChatSnapshotCache — first-paint placeholder for the Chats tab (top {@link #SNAPSHOT_SIZE} chats).
 *
 * WHY: the real list comes from a SQLCipher Room DB (500ms-3s cold) + Firebase. A tiny plaintext
 * snapshot paints the first frame at once, then the real data replaces it.
 *
 * v967 (cold-open path):
 *  - Stored as a small BINARY file (was a JSON string in SharedPreferences parsed with JSONArray
 *    on the main thread). A legacy prefs JSON is still read once (migration) and then removed.
 *  - {@link #prewarm} (called from CallxApp's background "chats-class-preload" thread) parses the
 *    file into an in-memory list, pre-computes the row text layouts (ChatListTextPrecompute) and
 *    warms the top avatars into Glide's cache. {@link #loadInstantSnapshot} then returns copies of
 *    the in-memory list — no disk, no parse on the main thread.
 *  - The file records the owning uid; a snapshot of another account is ignored.
 *
 * Plaintext on purpose (same as before): only what the lock-screen notification already shows.
 */
public final class ChatSnapshotCache {

    private static final String TAG = "ChatSnapshotCache";
    private static final String PREFS_NAME   = "chat_list_snapshot";   // legacy JSON (migration only)
    private static final String KEY_SNAPSHOT = "top_chats_json";
    private static final String FILE_NAME    = "chat_list_snapshot_v2.bin";
    /** 2: + group fields (lastSenderName, localPinned, localMuted, memberCount). Version 1 files are still readable. */
    private static final int FORMAT = 3;
    /** Only the first screenful — this is a first-paint placeholder, not a cache replacement. */
    private static final int SNAPSHOT_SIZE = 30;
    /** Group rows kept in the snapshot (merged with the 1:1 rows by recency) so groups are on the very first frame too. */
    private static final int SNAPSHOT_GROUPS = 15;
    /** Avatars warmed ahead of the first frame. */
    /** v1168: rows that are on the first frame: HIGH-priority warm, never thermal-gated. */
    private static final int FIRST_SCREEN_ROWS = 8;
    /** v1168: rows re-seeded synchronously from raw files on a bind that beat prewarm() / followed a cache trim. */
    private static final int SYNC_SEED_ROWS = 12;
    private static final int WARM_AVATARS = 22;   // v1117: was 14 — covers ~2 screens of DMs + groups
    private static final int MAX_TEXT = 300;
    /** Per-row avatar files (circle-cropped, the same bitmap the row draws) restored at cold start.
     *  v1119: v4 = RAW premultiplied ARGB_8888 (8-byte w/h header + pixels) instead of PNG: restoring is one
     *  read + copyPixelsFromBuffer — no inflate, no BitmapFactory, no colour-space/option setup per avatar. */
    private static final String AV_DIR = "chat_row_avatars_v4";
    private static final String AV_EXT = ".raw";
    /** Max decoded bytes seeded into the strong hot cache at cold start (hot cache is 4 MB / 1.5 MB low-RAM). */
    private static final int AV_SEED_BUDGET_BYTES = 5 * 512 * 1024;   // v1117: 2.5 MB for 22 rows   // v1003: hot cache is now 4 MB (1.5 MB low-RAM); 14 rows ~0.9 MB

    private static final Object IO = new Object();
    /** Parsed snapshot (immutable entries; callers get copies). null = not loaded yet. */
    private static volatile List<User> sMem;
    private static boolean sMemOwnerChecked;
    private static int lastSaveSig = 0;

    private ChatSnapshotCache() {}

    // ───────────────────────── public API ─────────────────────────

    public static boolean hasSnapshot(Context ctx) {
        try {
            List<User> m = sMem;
            if (m != null) return !m.isEmpty();
            if (new File(ctx.getApplicationContext().getFilesDir(), FILE_NAME).isFile()) return true;
            String json = ctx.getApplicationContext()
                    .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).getString(KEY_SNAPSHOT, null);
            return json != null && !json.isEmpty();
        } catch (Exception e) {
            return false;
        }
    }

    /** Returns fresh copies (the caller sorts/mutates them). Empty list when there is no snapshot. */
    public static List<User> loadInstantSnapshot(Context ctx) {
        List<User> m = sMem;
        if (m == null) m = loadIntoMemory(ctx.getApplicationContext());
        List<User> out = new ArrayList<>(m.size());
        for (User u : m) if (!u.isGroup) out.add(copyOf(u));   // 1:1 rows only: groups come via loadInstantGroups()
        ensureAvatarsSeeded(ctx);
        return out;
    }

    /**
     * v1004: the group rows of the last snapshot (copies). Groups are NOT part of ChatsFragment's `contacts`
     * (GroupChatListSource owns them), and that source only starts after the first frame + a Room query + a debounce,
     * so before this every open showed the 1:1 rows first and the groups popped in a few hundred ms later.
     */
    public static List<User> loadInstantGroups(Context ctx) {
        List<User> m = sMem;
        if (m == null) m = loadIntoMemory(ctx.getApplicationContext());
        List<User> out = new ArrayList<>();
        for (User u : m) if (u.isGroup) out.add(copyOf(u));
        ensureAvatarsSeeded(ctx);
        return out;
    }

    /**
     * Background-thread warm-up (call off main, e.g. CallxApp "chats-class-preload"): parse the
     * snapshot into memory, pre-compute row text layouts and warm the top avatars. Every step is
     * best-effort — a failure only means the first frame does that work itself, as before.
     */
    public static void prewarm(Context ctx) {
        final Context app = ctx.getApplicationContext();
        List<User> list = loadIntoMemory(app);
        if (list.isEmpty()) return;
        try {
            android.content.res.Resources res = app.getResources();
            ChatListTextPrecompute.init(res);
            List<User> copies = new ArrayList<>(list.size());
            for (User u : list) copies.add(copyOf(u));
            ChatListTextPrecompute.precompute(copies, FirebaseUtils.getCurrentUid(), res, false);
        } catch (Throwable t) { Log.w(TAG, "text prewarm skipped: " + t); }
        try {
            final int n = Math.min(WARM_AVATARS, list.size());
            // 1) Restore the top avatars from the tiny PNG files saved with the snapshot straight into the row
            //    caches: no Glide init / disk-cache open / decode executor on the cold-start critical path.
            final String[] urls = new String[n];
            final String[] photos = new String[n];
            final long[] versions = new long[n];
            final Bitmap[] restored = new Bitmap[n];
            final File dir = avDir(app);
            int usedBytes = 0;
            for (int i = 0; i < n; i++) {
                User u = list.get(i);
                // Exactly the adapter's rule: groups use photoUrl + version 0, DMs thumbUrl + resolved version.
                photos[i] = u.isGroup ? u.photoUrl : u.thumbUrl;
                versions[i] = u.isGroup ? ChatAvatarBinder.GROUP_ROW_VERSION
                        : (u.avatarVersion > 0 ? u.avatarVersion
                            : (u.uid != null && !u.uid.isEmpty()
                                ? AvatarVersionSyncManager.getInstance(app).getCachedVersion(u.uid) : 0L));
                urls[i] = rowUrlFor(app, photos[i], versions[i]);
                if (urls[i] == null) continue;
                final File f = new File(dir, avName(urls[i]));
                if (!f.isFile()) continue;
                final Bitmap bmp = readRawAvatar(f);
                if (bmp == null) { //noinspection ResultOfMethodCallIgnored
                    f.delete(); continue; }
                if (usedBytes + bmp.getByteCount() > AV_SEED_BUDGET_BYTES) continue; // keep the strong hot cache from thrashing
                usedBytes += bmp.getByteCount();
                restored[i] = bmp;
            }
            // Seed bottom-up so the TOP rows are the most recently used entries of the hot LRU.
            for (int i = n - 1; i >= 0; i--) {
                if (restored[i] != null) ChatAvatarBinder.seedRow(app, urls[i], restored[i]);
            }
            sAvSeeded = true;
            // 2) Rows with no stored avatar yet: async decode through the same pipeline (thermal-gated).
            boolean anyMissing = false;
            for (int i = 0; i < n; i++) if (restored[i] == null && urls[i] != null) { anyMissing = true; break; }
            if (anyMissing) warmAvatarHost(app, list);   // v1118: handshake in parallel with the decodes below
            // v1168: first-screen rows (top FIRST_SCREEN_ROWS) are ALWAYS warmed at HIGH priority and are not
            // thermal-gated (they are on the very first frame); only the look-ahead rows are gated / NORMAL.
            for (int i = 0; i < n && i < FIRST_SCREEN_ROWS; i++) {
                if (restored[i] == null && urls[i] != null) ChatAvatarBinder.warmRowHigh(app, photos[i], versions[i]);
            }
            if (n <= FIRST_SCREEN_ROWS || !AppThermalManager.get(app).canBackgroundPreload()) return;
            for (int i = FIRST_SCREEN_ROWS; i < n; i++) {
                if (restored[i] == null && urls[i] != null) ChatAvatarBinder.warmRow(app, photos[i], versions[i]);
            }
        } catch (Throwable t) { Log.w(TAG, "avatar prewarm skipped: " + t); }
    }

    public static void saveSnapshotAsync(Context ctx, List<User> topContacts) {
        saveSnapshotAsync(ctx, topContacts, null);
    }

    /**
     * v1004: {@code groups} = the NON-archived group rows currently shown (may be null/empty). They are merged into
     * the snapshot with the 1:1 rows by recency, so a cold open paints groups on the first frame instead of a few
     * hundred ms later (and their avatars are restored/warmed exactly like the 1:1 ones).
     */
    public static void saveSnapshotAsync(Context ctx, List<User> topContacts, @Nullable List<User> groups) {
        if (topContacts == null || topContacts.isEmpty()) return;
        final Context appCtx = ctx.getApplicationContext();
        // Copy the small slices on the calling thread (just references) so the task never sees a mutating list.
        final List<User> slice = new ArrayList<>(
                topContacts.subList(0, Math.min(SNAPSHOT_SIZE, topContacts.size())));
        final List<User> gslice = groups == null ? new ArrayList<User>() : new ArrayList<>(groups);
        // v1004: coalesce. Contacts AND groups both call this on every update (a busy chat list = many calls/second);
        // only the LATEST state matters, so the work runs once, SAVE_DEBOUNCE_MS after the last call.
        synchronized (SAVE_LOCK) {
            sPendingCtx = appCtx; sPendingSlice = slice; sPendingGroups = gslice;
            if (sSaveScheduled) return;
            sSaveScheduled = true;
        }
        SAVE_HANDLER.postDelayed(() -> {
            final Context c; final List<User> s; final List<User> g;
            synchronized (SAVE_LOCK) {
                sSaveScheduled = false;
                c = sPendingCtx; s = sPendingSlice; g = sPendingGroups;
                sPendingCtx = null; sPendingSlice = null; sPendingGroups = null;
            }
            if (c == null || s == null || g == null) return;   // cleared (logout) while waiting
            doSave(c, s, g);
        }, SAVE_DEBOUNCE_MS);
    }

    private static final long SAVE_DEBOUNCE_MS = 400L;
    private static final Object SAVE_LOCK = new Object();
    private static final android.os.Handler SAVE_HANDLER = new android.os.Handler(android.os.Looper.getMainLooper());
    private static boolean sSaveScheduled;
    private static Context sPendingCtx;
    private static List<User> sPendingSlice, sPendingGroups;

    private static void doSave(final Context appCtx, final List<User> slice, final List<User> gslice) {
        {
        AppBgExecutor.execute(() -> {
            try {
                // Groups: pinned first, then newest; keep the top SNAPSHOT_GROUPS.
                java.util.Collections.sort(gslice, (a, b) -> {
                    if (a.localPinned != b.localPinned) return a.localPinned ? -1 : 1;
                    final long ta = a.lastMessageAt == null ? 0L : a.lastMessageAt;
                    final long tb = b.lastMessageAt == null ? 0L : b.lastMessageAt;
                    return Long.compare(tb, ta);
                });
                final List<User> gtop = gslice.size() > SNAPSHOT_GROUPS
                        ? new ArrayList<>(gslice.subList(0, SNAPSHOT_GROUPS)) : gslice;
                // Two-pointer merge: keeps the 1:1 order (pin tier already applied) and the group order; a group goes
                // first only when pinned or newer. Order only decides which avatars get warmed/saved first.
                final List<User> merged = new ArrayList<>(slice.size() + gtop.size());
                int ci = 0, gi = 0;
                while (ci < slice.size() || gi < gtop.size()) {
                    if (gi >= gtop.size()) { merged.add(slice.get(ci++)); continue; }
                    if (ci >= slice.size()) { merged.add(gtop.get(gi++)); continue; }
                    final User c = slice.get(ci), g = gtop.get(gi);
                    final long tc = c.lastMessageAt == null ? 0L : c.lastMessageAt;
                    final long tg = g.lastMessageAt == null ? 0L : g.lastMessageAt;
                    // pinned rows keep their tier: a pinned 1:1 chat is not pushed behind an unpinned group
                    final boolean takeGroup = (g.localPinned != c.localPinned) ? g.localPinned : tg > tc;
                    if (takeGroup) merged.add(gtop.get(gi++)); else merged.add(slice.get(ci++));
                }
                List<User> keep = new ArrayList<>(merged.size());
                int sig = 17;
                for (User u : merged) {
                    if (u == null || u.uid == null || u.uid.isEmpty()) continue;
                    User c = copyOf(u);
                    keep.add(c);
                    sig = sig * 31 + c.uid.hashCode();
                    sig = sig * 31 + (c.lastMessage == null ? 0 : c.lastMessage.hashCode());
                    sig = sig * 31 + (c.lastMessageAt == null ? 0 : c.lastMessageAt.hashCode());
                    sig = sig * 31 + (c.unread == null ? 0 : c.unread.hashCode());
                    sig = sig * 31 + (c.lastMessageStatus == null ? 0 : c.lastMessageStatus.hashCode());
                    sig = sig * 31 + (c.thumbUrl == null ? 0 : c.thumbUrl.hashCode());
                    sig = sig * 31 + (c.name == null ? 0 : c.name.hashCode());
                    sig = sig * 31 + (c.lastSenderName == null ? 0 : c.lastSenderName.hashCode());
                    // v1145: every other field that writeFile() persists and the row renders (a tick-only /
                    // media-label-only / avatar-only change used to skip the disk write -> stale cold open).
                    sig = sig * 31 + (c.lastMessageType == null ? 0 : c.lastMessageType.hashCode());
                    sig = sig * 31 + (c.lastMessageSenderUid == null ? 0 : c.lastMessageSenderUid.hashCode());
                    sig = sig * 31 + (c.photoUrl == null ? 0 : c.photoUrl.hashCode());
                    sig = sig * 31 + Long.hashCode(c.avatarVersion);
                    sig = sig * 31 + java.util.Objects.hash(c.reactionPreview, c.reactionAt);
                    sig = sig * 31 + (c.localPinned ? 1 : 0) + (c.localMuted ? 2 : 0) + c.memberCount * 7;
                }
                if (keep.isEmpty()) return;
                saveAvatars(appCtx, keep);   // cheap when nothing is new: one exists() per row
                synchronized (IO) {
                    sMem = keep;
                    sMemOwnerChecked = true;
                    if (sig == lastSaveSig) return;        // nothing visible changed: skip the disk write
                    writeFile(appCtx, keep);
                    lastSaveSig = sig;
                    try { // legacy JSON is obsolete now
                        SharedPreferences p = appCtx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
                        if (p.contains(KEY_SNAPSHOT)) p.edit().remove(KEY_SNAPSHOT).apply();
                    } catch (Throwable ignored) { }
                }
            } catch (Exception e) {
                Log.w(TAG, "saveSnapshotAsync failed: " + e.getMessage());
            }
        });
        }
    }

    /**
     * Clear on logout / account switch / deletion so User A's chat preview never flashes for
     * User B. Memory is cleared immediately; file + legacy prefs on a background thread.
     */
    public static void clearSnapshotAsync(Context ctx) {
        final Context appCtx = ctx.getApplicationContext();
        synchronized (SAVE_LOCK) {            // v1004: a debounced save still waiting must not resurrect the cleared snapshot
            sPendingCtx = null; sPendingSlice = null; sPendingGroups = null;
        }
        sMem = new ArrayList<>();
        AppBgExecutor.execute(() -> {
            try {
                synchronized (IO) {
                    lastSaveSig = 0;
                    new File(appCtx.getFilesDir(), FILE_NAME).delete();
                    appCtx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                            .edit().remove(KEY_SNAPSHOT).apply();
                }
            } catch (Exception e) {
                Log.w(TAG, "clearSnapshotAsync failed: " + e.getMessage());
            }
        });
    }

    // ───────────────────────── internals ─────────────────────────

    private static File avDir(Context app) {
        File d = new File(app.getCacheDir(), AV_DIR);
        if (!d.exists()) {
            //noinspection ResultOfMethodCallIgnored
            d.mkdirs();
            // first run of this layout — drop the orphaned PNG folders (v2 / v3) once.
            try {
                for (String oldName : new String[]{"chat_row_avatars_v2", "chat_row_avatars_v3"}) {
                    final File old = new File(app.getCacheDir(), oldName);
                    final File[] fs = old.listFiles();
                    if (fs != null) for (File f : fs) //noinspection ResultOfMethodCallIgnored
                        f.delete();
                    //noinspection ResultOfMethodCallIgnored
                    old.delete();
                }
            } catch (Throwable ignored) { }
        }
        return d;
    }

    /** SHA-1 based file name: a collision would show someone else's avatar, so no 32-bit hashCode here. */
    private static String avName(String url) {
        try {
            byte[] h = java.security.MessageDigest.getInstance("SHA-1")
                    .digest(url.getBytes(java.nio.charset.StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder(24);
            for (int i = 0; i < 10; i++) sb.append(String.format("%02x", h[i]));
            return sb.append(AV_EXT).toString();
        } catch (Exception e) {
            return Integer.toHexString(url.hashCode()) + "_" + url.length() + AV_EXT;
        }
    }

    /** v1119: raw avatar file -> software ARGB_8888 bitmap; null if missing/corrupt (caller deletes the file). */
    private static Bitmap readRawAvatar(File f) {
        try (java.io.FileInputStream in = new java.io.FileInputStream(f);
             java.nio.channels.FileChannel ch = in.getChannel()) {
            final long len = ch.size();
            if (len < 8) return null;
            final java.nio.ByteBuffer hdr = java.nio.ByteBuffer.allocate(8);
            while (hdr.hasRemaining()) if (ch.read(hdr) < 0) return null;
            hdr.flip();
            final int w = hdr.getInt(), h = hdr.getInt();
            if (w <= 0 || h <= 0 || w > 512 || h > 512 || len != 8L + (long) w * h * 4L) return null;
            final java.nio.ByteBuffer px = java.nio.ByteBuffer.allocateDirect(w * h * 4);
            while (px.hasRemaining()) if (ch.read(px) < 0) return null;
            px.rewind();
            final Bitmap b = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888);
            b.copyPixelsFromBuffer(px);
            return b;
        } catch (Throwable t) {
            return null;
        }
    }

    /** v1119: writes {@code b} (converted to ARGB_8888 if needed) as w,h + premultiplied pixels. */
    private static boolean writeRawAvatar(Bitmap b, File out) {
        try {
            if (b.getConfig() != Bitmap.Config.ARGB_8888) {
                b = b.copy(Bitmap.Config.ARGB_8888, false);
                if (b == null) return false;
            }
            final int w = b.getWidth(), h = b.getHeight();
            if (w <= 0 || h <= 0 || w > 512 || h > 512) return false;
            final java.nio.ByteBuffer buf = java.nio.ByteBuffer.allocateDirect(8 + w * h * 4);
            buf.putInt(w).putInt(h);
            b.copyPixelsToBuffer(buf);     // appends w*h*4 bytes at the current position
            buf.rewind();
            try (FileOutputStream fo = new FileOutputStream(out);
                 java.nio.channels.FileChannel ch = fo.getChannel()) {
                while (buf.hasRemaining()) ch.write(buf);
            }
            return true;
        } catch (Throwable t) {
            return false;
        }
    }

    private static String rowUrlFor(Context app, String photo, long version) {
        if (photo == null || photo.isEmpty()) return null;
        String url = ChatAvatarBinder.rowUrl(app, photo, version);
        return (url == null || url.isEmpty()) ? null : url;
    }

    // ── v1117 ─────────────────────────────────────────────────────────────────────────────────────────────
    /** True once the persisted avatar PNGs were seeded into the row caches (prewarm() or the fallback below). */
    private static volatile boolean sAvSeeded;

    /**
     * Fallback for a first frame that binds BEFORE the background prewarm() finished (cold start race): seed the
     * top 8 rows' avatars from their tiny PNG files right now (8 x ~150px decodes, a few ms) instead of drawing
     * placeholders that pop into photos a moment later. No-op once prewarm() (or this) already ran.
     */
    private static void ensureAvatarsSeeded(Context ctx) {
        // v1118: NOT gated on sAvSeeded any more. The seeded bitmaps can be evicted (hot LRU trim on a long
        // background stay, weak L2 GC) between two openings of the Chats tab; the per-row cost when everything is
        // still cached is one URL build + one peek for 8 rows, and the PNG decode only happens for a real miss.
        if (ctx == null) return;
        final List<User> list = sMem;
        if (list == null || list.isEmpty()) return;
        try {
            final Context app = ctx.getApplicationContext();
            final File dir = avDir(app);
            final int n = Math.min(SYNC_SEED_ROWS, list.size());
            for (int i = n - 1; i >= 0; i--) {
                final User u = list.get(i);
                final String photo = u.isGroup ? u.photoUrl : u.thumbUrl;
                final long ver = u.isGroup ? ChatAvatarBinder.GROUP_ROW_VERSION
                        : (u.avatarVersion > 0 ? u.avatarVersion
                            : (u.uid != null && !u.uid.isEmpty()
                                ? AvatarVersionSyncManager.getInstance(app).getCachedVersion(u.uid) : 0L));
                final String url = rowUrlFor(app, photo, ver);
                if (url == null || ChatAvatarBinder.peekRow(app, url) != null) continue;
                final File f = new File(dir, avName(url));
                if (!f.isFile()) continue;
                final Bitmap bmp = readRawAvatar(f);
                if (bmp != null) ChatAvatarBinder.seedRow(app, url, bmp);
            }
            sAvSeeded = true;
            warmAvatarHost(app, list);
        } catch (Throwable t) { Log.w(TAG, "avatar fallback seed skipped: " + t); }
    }

    /** v1118: open the CDN connection for the avatars that will have to be fetched (see AvatarHttpCache.warmConnection). */
    private static void warmAvatarHost(Context app, List<User> list) {
        try {
            final int n = Math.min(8, list.size());
            for (int i = 0; i < n; i++) {
                final User u = list.get(i);
                final String photo = u.isGroup ? u.photoUrl : u.thumbUrl;
                if (photo != null && photo.startsWith("http")) {
                    com.callx.app.cache.AvatarHttpCache.warmConnection(app, photo);
                    return;
                }
            }
        } catch (Throwable ignored) { }
    }

    /** Public entry for ChatsFragment.onResume: re-open the avatar CDN connection after a background stay. */
    public static void warmAvatarHost(Context ctx) {
        if (ctx == null) return;
        final List<User> list = sMem;
        if (list == null || list.isEmpty()) return;
        warmAvatarHost(ctx.getApplicationContext(), list);
    }

    private static final android.os.Handler FLUSH_H = new android.os.Handler(android.os.Looper.getMainLooper());
    private static volatile boolean sFlushQueued;

    /** v1168: no-debounce flush for onPause — a quick background/kill within the 1.5 s debounce window used to
     *  lose the avatars that had just landed. Cheap: one exists() per row, writes only missing files. */
    public static void flushAvatarsNow(Context ctx) {
        if (ctx == null) return;
        final Context app = ctx.getApplicationContext();
        final List<User> snap = sMem;
        if (snap == null || snap.isEmpty()) return;
        AppBgExecutor.execute(() -> saveAvatars(app, snap));
    }

    /**
     * An avatar just finished decoding (ChatRowAvatarView). Persist the not-yet-saved top avatars shortly after,
     * instead of waiting for the next snapshot save — so a changed group icon / new contact is already on disk
     * for the next cold start. Debounced (1.5 s) and cheap: saveAvatars() only writes files that don't exist yet.
     */
    public static void requestAvatarFlush(Context ctx) {
        if (ctx == null || sFlushQueued) return;
        final Context app = ctx.getApplicationContext();
        sFlushQueued = true;
        FLUSH_H.postDelayed(() -> {
            sFlushQueued = false;
            final List<User> snap = sMem;
            if (snap == null || snap.isEmpty()) return;
            AppBgExecutor.execute(() -> saveAvatars(app, snap));
        }, 1500L);
    }

    /**
     * Background thread: persist the avatars the rows currently show (taken from the row caches — nothing is
     * decoded or downloaded here) so the next cold start can restore them without Glide. Files are keyed by the
     * versioned row url; an avatar change = new url = new file. Files of rows no longer in the top set are pruned.
     */
    private static void saveAvatars(Context app, List<User> keep) {
        try {
            final File dir = avDir(app);
            final java.util.HashSet<String> live = new java.util.HashSet<>();
            final int n = Math.min(WARM_AVATARS, keep.size());
            for (int i = 0; i < n; i++) {
                User u = keep.get(i);
                final String photo = u.isGroup ? u.photoUrl : u.thumbUrl;
                final long ver = u.isGroup ? ChatAvatarBinder.GROUP_ROW_VERSION
                        : (u.avatarVersion > 0 ? u.avatarVersion
                            : (u.uid != null && !u.uid.isEmpty()
                                ? AvatarVersionSyncManager.getInstance(app).getCachedVersion(u.uid) : 0L));
                final String url = rowUrlFor(app, photo, ver);
                if (url == null) continue;
                final String name = avName(url);
                live.add(name);
                final File f = new File(dir, name);
                if (f.exists()) continue;
                Bitmap b = ChatAvatarBinder.peekRow(app, url);
                if (b == null || b.isRecycled()) continue;              // not decoded yet: a later save picks it up
                if (b.getConfig() == Bitmap.Config.HARDWARE) b = b.copy(Bitmap.Config.ARGB_8888, false);
                if (b == null) continue;
                final File tmp = new File(f.getPath() + ".tmp");
                if (!writeRawAvatar(b, tmp)) { tmp.delete(); continue; }
                if (!tmp.renameTo(f)) tmp.delete();
            }
            final File[] all = dir.listFiles();
            if (all != null) {
                for (File f : all) {
                    if (f.getName().endsWith(AV_EXT) && live.contains(f.getName())) continue;
                    //noinspection ResultOfMethodCallIgnored
                    f.delete();
                }
            }
        } catch (Throwable t) { Log.w(TAG, "avatar save skipped: " + t); }
    }

    /** Group rows are stored with uid "g:"+groupId but isGroup/groupId are @Exclude (never persisted):
     *  re-derive them so a snapshot group row binds as a GROUP (group icon / group photo), not as a DM with
     *  the person placeholder that is swapped a moment later. */
    private static void inferGroup(User u) {
        final String id = u.uid;
        if (id != null && id.length() > 2 && id.startsWith("g:")) {
            u.isGroup = true;
            u.groupId = id.substring(2);
        }
    }

    private static User copyOf(User s) {
        User u = new User();
        u.uid = s.uid;
        u.name = s.name;
        u.thumbUrl = s.thumbUrl;
        u.photoUrl = s.photoUrl;
        u.avatarVersion = s.avatarVersion;
        u.lastMessage = s.lastMessage;
        u.lastMessageAt = s.lastMessageAt;
        u.unread = s.unread;
        u.lastMessageType = s.lastMessageType;
        u.lastMessageStatus = s.lastMessageStatus;
        u.lastMessageSenderUid = s.lastMessageSenderUid;
        u.lastSenderName = s.lastSenderName;
        u.reactionPreview = s.reactionPreview;
        u.reactionAt = s.reactionAt;
        u.localPinned = s.localPinned;
        u.localMuted = s.localMuted;
        u.memberCount = s.memberCount;
        inferGroup(u);
        return u;
    }

    /** Reads file (or legacy prefs) into sMem once; never null. */
    private static List<User> loadIntoMemory(Context app) {
        synchronized (IO) {
            List<User> m = sMem;
            if (m != null) return m;
            List<User> out = readFile(app);
            if (out == null) out = readLegacyPrefs(app);
            if (out == null) out = new ArrayList<>();
            sMem = out;
            return out;
        }
    }

    private static String cap(String s) {
        return s != null && s.length() > MAX_TEXT ? s.substring(0, MAX_TEXT) : s;
    }

    private static void writeStr(DataOutputStream o, String s) throws java.io.IOException {
        o.writeBoolean(s != null);
        if (s != null) o.writeUTF(cap(s));
    }

    private static String readStr(DataInputStream in) throws java.io.IOException {
        return in.readBoolean() ? in.readUTF() : null;
    }

    private static void writeFile(Context app, List<User> list) {
        File f = new File(app.getFilesDir(), FILE_NAME);
        File tmp = new File(f.getPath() + ".tmp");
        try (DataOutputStream o = new DataOutputStream(new BufferedOutputStream(new FileOutputStream(tmp), 8192))) {
            o.writeInt(FORMAT);
            writeStr(o, FirebaseUtils.getCurrentUid());
            o.writeInt(list.size());
            for (User u : list) {
                writeStr(o, u.uid);
                writeStr(o, u.name);
                writeStr(o, u.thumbUrl);
                writeStr(o, u.photoUrl);
                o.writeLong(u.avatarVersion);
                writeStr(o, u.lastMessage);
                o.writeBoolean(u.lastMessageAt != null);
                if (u.lastMessageAt != null) o.writeLong(u.lastMessageAt);
                o.writeBoolean(u.unread != null);
                if (u.unread != null) o.writeLong(u.unread);
                writeStr(o, u.lastMessageType);
                writeStr(o, u.lastMessageStatus);
                writeStr(o, u.lastMessageSenderUid);
                writeStr(o, u.lastSenderName);
                o.writeBoolean(u.localPinned);
                o.writeBoolean(u.localMuted);
                o.writeInt(u.memberCount);
                writeStr(o, u.reactionPreview);
                o.writeBoolean(u.reactionAt != null);
                if (u.reactionAt != null) o.writeLong(u.reactionAt);
            }
            o.flush();
        } catch (Throwable t) {
            tmp.delete();
            return;
        }
        if (!tmp.renameTo(f)) tmp.delete();
    }

    private static List<User> readFile(Context app) {
        File f = new File(app.getFilesDir(), FILE_NAME);
        if (!f.isFile()) return null;
        try (DataInputStream in = new DataInputStream(new BufferedInputStream(new FileInputStream(f), 8192))) {
            final int fmt = in.readInt();
            if (fmt < 1 || fmt > FORMAT) return null;
            String owner = readStr(in);
            String me = FirebaseUtils.getCurrentUid();
            if (owner != null && me != null && !owner.equals(me)) return new ArrayList<>(); // other account
            int n = in.readInt();
            if (n < 0 || n > 100) return null;
            List<User> out = new ArrayList<>(n);
            for (int i = 0; i < n; i++) {
                User u = new User();
                u.uid = readStr(in);
                u.name = readStr(in);
                u.thumbUrl = readStr(in);
                u.photoUrl = readStr(in);
                u.avatarVersion = in.readLong();
                u.lastMessage = readStr(in);
                u.lastMessageAt = in.readBoolean() ? Long.valueOf(in.readLong()) : null;
                u.unread = in.readBoolean() ? Long.valueOf(in.readLong()) : null;
                u.lastMessageType = readStr(in);
                u.lastMessageStatus = readStr(in);
                u.lastMessageSenderUid = readStr(in);
                if (fmt >= 2) {
                    u.lastSenderName = readStr(in);
                    u.localPinned = in.readBoolean();
                    u.localMuted = in.readBoolean();
                    u.memberCount = in.readInt();
                }
                if (fmt >= 3) {
                    u.reactionPreview = readStr(in);
                    u.reactionAt = in.readBoolean() ? Long.valueOf(in.readLong()) : null;
                }
                inferGroup(u);
                if (u.uid != null && !u.uid.isEmpty()) out.add(u);
            }
            return out;
        } catch (Throwable t) {
            return null;
        }
    }

    /** One-time migration path: the old SharedPreferences JSON. */
    private static List<User> readLegacyPrefs(Context app) {
        try {
            String json = app.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).getString(KEY_SNAPSHOT, null);
            if (json == null || json.isEmpty()) return null;
            JSONArray arr = new JSONArray(json);
            List<User> out = new ArrayList<>(arr.length());
            for (int i = 0; i < arr.length(); i++) {
                JSONObject o = arr.getJSONObject(i);
                User u = new User();
                u.uid                   = o.optString("uid", null);
                u.name                  = o.optString("name", null);
                u.thumbUrl              = o.optString("thumbUrl", null);
                u.photoUrl              = o.optString("photoUrl", null);
                u.avatarVersion         = o.optLong("avatarVersion", 0L);
                u.lastMessage           = o.optString("lastMessage", null);
                u.lastMessageAt         = o.has("lastMessageAt") ? o.optLong("lastMessageAt") : null;
                u.unread                = o.has("unread") ? o.optLong("unread") : null;
                u.lastMessageType       = o.optString("lastMessageType", null);
                u.lastMessageStatus     = o.optString("lastMessageStatus", null);
                u.lastMessageSenderUid  = o.optString("lastMessageSenderUid", null);
                inferGroup(u);
                if (u.uid != null && !u.uid.isEmpty()) out.add(u);
            }
            return out;
        } catch (Throwable t) {
            return null;
        }
    }
}
