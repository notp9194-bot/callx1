package com.callx.app.utils;

import android.content.Context;
import android.content.SharedPreferences;

import org.json.JSONArray;
import org.json.JSONObject;

/**
 * v1589: group push log kept on the phone (last 100), so a group message costs no Firebase write.
 * Shown by AllNotificationsActivity together with older notification_log entries.
 */
public final class LocalGroupNotifLog {
    private static final String PREFS = "group_notif_log";
    private static final int MAX = 100;

    private static final java.util.concurrent.ExecutorService IO =
            java.util.concurrent.Executors.newSingleThreadExecutor();

    private LocalGroupNotifLog() {}

    private static SharedPreferences prefs(Context c) {
        return c.getApplicationContext().getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

    public static synchronized JSONArray read(Context c, String uid) {
        try { return new JSONArray(prefs(c).getString(uid, "[]")); }
        catch (Exception e) { return new JSONArray(); }
    }

    public static void add(Context c, String uid, String title, String body,
                           String senderUid, String senderName, String senderPhoto,
                           String groupId) {
        final Context app = c.getApplicationContext();
        final long now = System.currentTimeMillis();
        IO.execute(() -> write(app, uid, title, body, senderUid, senderName, senderPhoto, groupId, now));
    }

    private static synchronized void write(Context c, String uid, String title, String body,
                                           String senderUid, String senderName, String senderPhoto,
                                           String groupId, long now) {
        try {
            JSONArray old = read(c, uid);
            JSONArray out = new JSONArray();
            for (int i = Math.max(0, old.length() - MAX + 1); i < old.length(); i++) out.put(old.get(i));
            out.put(new JSONObject()
                    .put("id", String.valueOf(System.nanoTime()))
                    .put("title", title).put("body", body)
                    .put("senderUid", senderUid).put("senderName", senderName)
                    .put("senderPhoto", senderPhoto).put("groupId", groupId)
                    .put("timestamp", now).put("read", false));
            prefs(c).edit().putString(uid, out.toString()).apply();
        } catch (Exception ignored) {}
    }

    /** id == null marks every entry read. */
    public static synchronized void markRead(Context c, String uid, String id) {
        try {
            JSONArray a = read(c, uid);
            for (int i = 0; i < a.length(); i++) {
                JSONObject o = a.getJSONObject(i);
                if (id == null || id.equals(o.optString("id"))) o.put("read", true);
            }
            prefs(c).edit().putString(uid, a.toString()).apply();
        } catch (Exception ignored) {}
    }
}
