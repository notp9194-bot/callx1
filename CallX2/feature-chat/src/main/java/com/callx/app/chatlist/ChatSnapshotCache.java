package com.callx.app.chatlist;

import android.content.Context;
import android.content.SharedPreferences;
import android.util.Log;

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
    private static final int FORMAT = 1;
    /** Only the first screenful — this is a first-paint placeholder, not a cache replacement. */
    private static final int SNAPSHOT_SIZE = 30;
    /** Avatars warmed ahead of the first frame. */
    private static final int WARM_AVATARS = 10;
    private static final int MAX_TEXT = 300;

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
        for (User u : m) out.add(copyOf(u));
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
            if (!AppThermalManager.get(app).canBackgroundPreload()) return;
            int n = Math.min(WARM_AVATARS, list.size());
            for (int i = 0; i < n; i++) {
                User u = list.get(i);
                long version = u.avatarVersion > 0 ? u.avatarVersion
                        : (u.uid != null && !u.uid.isEmpty()
                            ? AvatarVersionSyncManager.getInstance(app).getCachedVersion(u.uid) : 0L);
                String url = ChatAvatarBinder.url(app, u.thumbUrl, version);
                if (url == null || url.isEmpty()) continue;
                // Same request shape as ChatsFragment#preloadAvatarsForPage -> same Glide cache key.
                Glide.with(app).asBitmap().load(url)
                        .apply(RequestOptions.circleCropTransform()
                                .format(ChatAvatarBinder.AVATAR_FORMAT)
                                .diskCacheStrategy(DiskCacheStrategy.RESOURCE))
                        .preload();
            }
        } catch (Throwable t) { Log.w(TAG, "avatar prewarm skipped: " + t); }
    }

    public static void saveSnapshotAsync(Context ctx, List<User> topContacts) {
        if (topContacts == null || topContacts.isEmpty()) return;
        final Context appCtx = ctx.getApplicationContext();
        // Copy the small slice on the calling thread (just references) so the task never sees a mutating list.
        final List<User> slice = new ArrayList<>(
                topContacts.subList(0, Math.min(SNAPSHOT_SIZE, topContacts.size())));
        AppBgExecutor.execute(() -> {
            try {
                List<User> keep = new ArrayList<>(slice.size());
                int sig = 17;
                for (User u : slice) {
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
                }
                if (keep.isEmpty()) return;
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

    /**
     * Clear on logout / account switch / deletion so User A's chat preview never flashes for
     * User B. Memory is cleared immediately; file + legacy prefs on a background thread.
     */
    public static void clearSnapshotAsync(Context ctx) {
        final Context appCtx = ctx.getApplicationContext();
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
            if (in.readInt() != FORMAT) return null;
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
                if (u.uid != null && !u.uid.isEmpty()) out.add(u);
            }
            return out;
        } catch (Throwable t) {
            return null;
        }
    }
}
