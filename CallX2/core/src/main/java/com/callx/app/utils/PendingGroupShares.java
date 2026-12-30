package com.callx.app.utils;

import android.content.Context;
import android.content.SharedPreferences;

/**
 * Clock / failed state for group rows, kept only on this phone (the group node is shared by all members).
 * Value: "status|time|type|preview".
 */
public final class PendingGroupShares {
    private PendingGroupShares() {}

    public static SharedPreferences prefs(Context c) {
        return c.getApplicationContext().getSharedPreferences("share_pending_groups", Context.MODE_PRIVATE);
    }

    public static void pending(Context c, String groupId, long at, String type, String preview) {
        prefs(c).edit().putString(groupId, ShareRowState.PENDING + "|" + at + "|" + type + "|" + preview).apply();
    }

    public static void failed(Context c, String groupId) {
        final String v = prefs(c).getString(groupId, null);
        if (v == null || !v.startsWith(ShareRowState.PENDING)) return;
        prefs(c).edit().putString(groupId,
                ShareRowState.FAILED + v.substring(ShareRowState.PENDING.length())).apply();
    }
}
