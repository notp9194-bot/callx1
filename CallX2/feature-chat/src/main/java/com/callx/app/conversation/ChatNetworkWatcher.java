package com.callx.app.conversation;

import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.NetworkRequest;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;

/**
 * v1527: online/offline for 1:1 and group chat. Follows the DEFAULT network (losing Wi-Fi while mobile data
 * takes over is not "offline") and reports only real changes, so opening a chat online does no UI rework.
 */
public final class ChatNetworkWatcher {
    public interface Listener {
        /** Runs on the main thread. */
        void onNetworkChanged(boolean online);
    }

    private static final long LEGACY_RECHECK_MS = 700L;

    private final ConnectivityManager cm;
    private final Listener listener;
    private final Handler main = new Handler(Looper.getMainLooper());
    private boolean online;

    private ChatNetworkWatcher(ConnectivityManager cm, boolean online, Listener listener) {
        this.cm = cm;
        this.online = online;
        this.listener = listener;
    }

    /** @return the registered callback (caller unregisters it), or null if registration failed. */
    public static ConnectivityManager.NetworkCallback register(ConnectivityManager cm, boolean onlineNow,
                                                               Listener listener) {
        final ChatNetworkWatcher w = new ChatNetworkWatcher(cm, onlineNow, listener);
        final ConnectivityManager.NetworkCallback cb = new ConnectivityManager.NetworkCallback() {
            @Override public void onAvailable(Network n) {
                w.main.post(() -> w.set(true));
            }
            @Override public void onLost(Network n) {
                if (Build.VERSION.SDK_INT >= 24) w.main.post(() -> w.set(false));
                else w.main.postDelayed(() -> w.set(w.hasInternet()), LEGACY_RECHECK_MS);   // another network may remain
            }
        };
        try {
            if (Build.VERSION.SDK_INT >= 24) {
                cm.registerDefaultNetworkCallback(cb);
            } else {
                cm.registerNetworkCallback(new NetworkRequest.Builder()
                        .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET).build(), cb);
            }
        } catch (Exception e) {
            return null;
        }
        return cb;
    }

    private void set(boolean now) {
        if (now == online) return;
        online = now;
        listener.onNetworkChanged(now);
    }

    private boolean hasInternet() {
        final Network n = cm.getActiveNetwork();
        final NetworkCapabilities c = n == null ? null : cm.getNetworkCapabilities(n);
        return c != null && c.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET);
    }
}
