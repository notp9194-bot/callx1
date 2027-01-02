package com.callx.app.official;

import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.os.Build;
import androidx.core.app.NotificationCompat;
import com.callx.app.lock.ChatLockManager;
import com.google.firebase.auth.FirebaseAuth;
import java.util.Map;

/** Notification for a data-only FCM message with type=official. */
public final class OfficialPush {
    private static final String CHANNEL = "callx_official";

    public static void show(Context c, Map<String, String> data) {
        String uid = FirebaseAuth.getInstance().getUid();
        if (uid == null) return;
        String to = data.get("toUid");
        if (to != null && !to.isEmpty() && !to.equals(uid)) return;
        if (OfficialStore.prefs(c).getBoolean("blocked", false)) return;
        String media = data.get("mediaUrl");
        if (media != null && !media.isEmpty()) {   // disk cache only, no decode
            com.bumptech.glide.Glide.with(c.getApplicationContext()).downloadOnly()
                    .load(OfficialUi.sized(media, "video".equals(data.get("mediaType")))).submit();
        }
        if (OfficialStore.prefs(c).getBoolean("muted", false)) return;
        NotificationManager nm = c.getSystemService(NotificationManager.class);
        if (Build.VERSION.SDK_INT >= 26) {
            nm.createNotificationChannel(new NotificationChannel(CHANNEL, "CallX official",
                    NotificationManager.IMPORTANCE_DEFAULT));
        }
        boolean locked = ChatLockManager.getInstance(c).isLocked(OfficialStore.CHAT_ID);
        String title = locked ? OfficialStore.NAME : data.getOrDefault("title", OfficialStore.NAME);
        String body = locked ? "New message" : data.getOrDefault("body", "");
        PendingIntent open = PendingIntent.getActivity(c, 7001,
                new Intent(c, OfficialChatActivity.class)
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TOP),
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
        nm.notify(CHANNEL, data.getOrDefault("messageId", "").hashCode(),
                new NotificationCompat.Builder(c, CHANNEL)
                        .setSmallIcon(android.R.drawable.stat_notify_chat)
                        .setContentTitle(title)
                        .setContentText(body)
                        .setStyle(new NotificationCompat.BigTextStyle().bigText(body))
                        .setContentIntent(open)
                        .setAutoCancel(true)
                        .build());
    }
}
