package com.callx.app.utils;

import android.content.Context;
import android.util.Log;

import androidx.annotation.NonNull;

import com.google.firebase.auth.FirebaseAuth;
import com.google.firebase.database.DatabaseReference;
import com.google.firebase.database.ServerValue;

import java.util.HashMap;
import java.util.Map;

/**
 * PresenceManager — Firebase pe online/offline + lastSeen accurately set karta hai.
 *
 * Pattern:
 *   - App foreground  → online = true
 *   - App background  → online = false, lastSeen = ServerValue.TIMESTAMP
 *   - App killed      → onDisconnect handler automatically online=false + lastSeen set karta hai
 *
 * Usage:
 *   CallxApp.onCreate()       → PresenceManager.init(this)
 *   Activity.onResume()       → PresenceManager.getInstance().goOnline()
 *   Activity.onStop() (last)  → PresenceManager.getInstance().goOffline()
 *
 * Thread safety: main thread pe call karo.
 */
public class PresenceManager {

    private static final String TAG = "PresenceManager";
    private static PresenceManager sInstance;

    private boolean isOnline = false;
    private String  cachedUid = null;
    private Context appContext = null;

    private PresenceManager() {}

    public static PresenceManager getInstance() {
        if (sInstance == null) sInstance = new PresenceManager();
        return sInstance;
    }

    /** Call once from CallxApp.onCreate() so goOnline() can start GlobalDeliveryAckManager. */
    public void init(Context context) {
        this.appContext = context.getApplicationContext();
    }

    // ──────────────────────────────────────────────────────────────────────
    // Called when any activity comes to foreground (sActivityRefs: 0→1)
    // ──────────────────────────────────────────────────────────────────────
    public void goOnline() {
        String uid = getUid();
        if (uid == null) return;
        if (isOnline) return; // already online, avoid duplicate writes

        isOnline = true;
        cachedUid = uid;

        registerDisconnect(uid);
        PresenceMirror.publish(uid, true, false, true);
        watchConnection();

        // TICK ADVANCE: app-wide delivery ACK — see GlobalDeliveryAckManager.
        // Started here so it tracks the exact same foreground window as presence.
        if (appContext != null) {
            try { GlobalDeliveryAckManager.getInstance().start(appContext); } catch (Exception ignored) {}
        }

        Log.d(TAG, "goOnline: " + uid);
    }

    // ──────────────────────────────────────────────────────────────────────
    // Called when all activities go to background (sActivityRefs: 1→0)
    // ──────────────────────────────────────────────────────────────────────
    public void goOffline() {
        String uid = cachedUid != null ? cachedUid : getUid();
        if (uid == null) return;

        isOnline = false;

        // Cancel the onDisconnect handlers (we're writing explicitly)
        try {
            FirebaseUtils.getUserRef(uid).onDisconnect().cancel();
            FirebaseUtils.getPresenceRef(uid).onDisconnect().cancel();
        } catch (Exception ignored) {}

        // ONE multi-path write: users + userPresence, online=false + server lastSeen
        PresenceMirror.publish(uid, false, true, true);

        try { GlobalDeliveryAckManager.getInstance().stop(); } catch (Exception ignored) {}

        Log.d(TAG, "goOffline: " + uid);
    }

    // ──────────────────────────────────────────────────────────────────────
    // Call after login/registration to immediately mark online
    // ──────────────────────────────────────────────────────────────────────
    public void onLogin() {
        cachedUid = null; // force fresh UID read
        isOnline = false;
        goOnline();
    }

    // ──────────────────────────────────────────────────────────────────────
    // Call on logout — clear state
    // ──────────────────────────────────────────────────────────────────────
    public void onLogout() {
        goOffline();
        cachedUid = null;
        isOnline  = false;
    }

    /** Server-side offline fallback (app killed / network cut): both nodes, registered once per (re)connect. */
    private void registerDisconnect(String uid) {
        try {
            Map<String, Object> offlineUpdate = new HashMap<>();
            offlineUpdate.put("online",   false);
            offlineUpdate.put("lastSeen", ServerValue.TIMESTAMP);
            FirebaseUtils.getUserRef(uid).onDisconnect().updateChildren(offlineUpdate);
            FirebaseUtils.getPresenceRef(uid).onDisconnect().updateChildren(offlineUpdate);
        } catch (Exception e) {
            Log.w(TAG, "onDisconnect register failed: " + e.getMessage());
        }
    }

    private com.google.firebase.database.ValueEventListener connListener;
    private boolean connFirst = true;

    /** After a reconnect the server has already run onDisconnect: re-arm it and re-publish online (dedup would skip it). */
    private void watchConnection() {
        if (connListener != null) return;
        connListener = new com.google.firebase.database.ValueEventListener() {
            @Override public void onDataChange(@NonNull com.google.firebase.database.DataSnapshot s) {
                final boolean connected = Boolean.TRUE.equals(s.getValue(Boolean.class));
                if (!connected) { PresenceMirror.reset(); return; }
                if (connFirst) { connFirst = false; return; }
                if (isOnline && cachedUid != null) {
                    registerDisconnect(cachedUid);
                    PresenceMirror.publish(cachedUid, true, false, true);
                }
            }
            @Override public void onCancelled(@NonNull com.google.firebase.database.DatabaseError e) {}
        };
        try {
            FirebaseUtils.db().getReference(".info/connected").addValueEventListener(connListener);
        } catch (Exception e) { connListener = null; }
    }

    private String getUid() {
        try {
            com.google.firebase.auth.FirebaseUser u =
                    FirebaseAuth.getInstance().getCurrentUser();
            return u != null ? u.getUid() : null;
        } catch (Exception e) {
            return null;
        }
    }
}
