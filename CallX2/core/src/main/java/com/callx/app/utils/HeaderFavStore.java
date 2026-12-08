package com.callx.app.utils;

import android.content.Context;
import android.content.SharedPreferences;

/**
 * HeaderFavStore — Chats tab (neon) ke header avatar me "heart" kiya hua contact yaad rakhta hai.
 *
 * WHY a tiny SharedPreferences store (and not Firebase / Room):
 *  - Requirement: "koi extra call ya cost mat jodna". Yeh sirf ek local, device-only choice hai,
 *    isliye na network call, na Room migration, na naya listener.
 *  - feature-chat (jahan heart dabta hai) aur app module (jahan header hai) ek dusre ko import nahi
 *    kar sakte. Dono core ko dekhte hain, isliye shared prefs hi sabse saaf bridge hai:
 *    feature-chat likhta hai -> MainActivity OnSharedPreferenceChangeListener se turant update karta hai.
 *  - Keys ke saath owner uid store hota hai: account badla to purana heart dusre account me nahi dikhega.
 */
public final class HeaderFavStore {

    private static final String PREFS = "header_fav_avatar";
    private static final String K_OWNER = "owner";   // current user's uid (jisne heart kiya)
    private static final String K_UID   = "uid";     // hearted contact's uid
    private static final String K_NAME  = "name";
    private static final String K_PHOTO = "photo";
    private static final String K_AVATAR = "avatar"; // row-tier (50dp) URL the chat list already loads -> header reuses it

    private HeaderFavStore() {}

    /** Immutable snapshot of the hearted contact. */
    public static final class Fav {
        public final String uid, name, photo, avatar;
        Fav(String uid, String name, String photo, String avatar) {
            this.uid = uid; this.name = name; this.photo = photo; this.avatar = avatar;
        }
    }

    public static SharedPreferences prefs(Context c) {
        return c.getApplicationContext().getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

    // In-memory snapshot (immutable, volatile): every read after the first is a field access, no prefs lookup, no
    // allocation. This class is the ONLY writer of the prefs file, so the snapshot cannot go stale.
    private static final class Snap {
        final String owner; final Fav fav;
        Snap(String owner, Fav fav) { this.owner = owner; this.fav = fav; }
    }
    private static final Snap NONE = new Snap(null, null);
    private static volatile Snap sSnap;

    private static Snap snap(Context c) {
        Snap s = sSnap;
        if (s != null) return s;
        SharedPreferences p = prefs(c);
        String uid = p.getString(K_UID, null), owner = p.getString(K_OWNER, null);
        if (uid == null || uid.isEmpty() || owner == null) s = NONE;
        else {
            String photo = p.getString(K_PHOTO, ""), avatar = p.getString(K_AVATAR, "");
            s = new Snap(owner, new Fav(uid, p.getString(K_NAME, ""), photo, avatar.isEmpty() ? photo : avatar));
        }
        sSnap = s;
        return s;
    }

    /** Hearted contact for {@code myUid}, or null when none is set / belongs to another account. */
    public static Fav get(Context c, String myUid) {
        if (myUid == null) return null;
        Snap s = snap(c);
        return myUid.equals(s.owner) ? s.fav : null;
    }

    public static boolean isFavorite(Context c, String myUid, String contactUid) {
        Fav f = get(c, myUid);
        return f != null && f.uid.equals(contactUid);
    }

    /** One avatar slot only: hearting a new contact replaces the previous one. */
    public static void set(Context c, String myUid, String uid, String name, String photo, String avatar) {
        String n = name == null ? "" : name, p = photo == null ? "" : photo, a = avatar == null ? "" : avatar;
        sSnap = new Snap(myUid, new Fav(uid, n, p, a.isEmpty() ? p : a));
        prefs(c).edit()
                .putString(K_OWNER, myUid).putString(K_UID, uid)
                .putString(K_NAME, n).putString(K_PHOTO, p).putString(K_AVATAR, a)
                .apply();
    }

    /**
     * Keeps the header photo fresh when the contact changes it. Runs from every chat-list refresh with data the list
     * already holds (zero network). Unchanged -> one volatile read + string compares: no prefs access, no write.
     */
    public static void refreshIfChanged(Context c, String myUid, String uid, String photo, String avatar) {
        if (uid == null || myUid == null) return;
        Snap s = snap(c);
        Fav f = s.fav;
        if (f == null || !myUid.equals(s.owner) || !uid.equals(f.uid)) return;
        String np = photo == null ? "" : photo, na = avatar == null ? "" : avatar;
        if (np.isEmpty() && na.isEmpty()) return;   // list has no photo info yet: keep what we have
        if (np.equals(f.photo) && (na.isEmpty() ? np : na).equals(f.avatar)) return;
        sSnap = new Snap(s.owner, new Fav(f.uid, f.name, np, na.isEmpty() ? np : na));
        prefs(c).edit().putString(K_PHOTO, np).putString(K_AVATAR, na).apply();
    }

    public static void clear(Context c) {
        sSnap = NONE;
        prefs(c).edit().clear().apply();
    }

    /** Used when a chat is deleted: if that contact was the hearted one, drop the heart too. */
    public static void clearIfUid(Context c, String uid) {
        Fav f = snap(c).fav;
        if (uid != null && f != null && uid.equals(f.uid)) clear(c);
    }
}
