package com.callx.app.official;

import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.os.Build;
import androidx.core.app.NotificationCompat;
import com.callx.app.conversation.ChatActivity;
import com.callx.app.lock.ChatLockManager;
import com.callx.app.utils.FirebaseUtils;
import com.google.android.gms.tasks.Tasks;
import com.google.firebase.auth.FirebaseAuth;
import com.google.firebase.database.DatabaseReference;
import java.util.Map;
import java.util.concurrent.TimeUnit;

/** Notification for a data-only FCM message with type=official. Call off the main thread. */
public final class OfficialPush {
    private static final String CHANNEL = "callx_official";

    public static void show(Context c, Map<String, String> data) {
        String uid = FirebaseAuth.getInstance().getUid();
        if (uid == null) return;
        String to = data.get("toUid");
        if (to != null && !to.isEmpty() && !to.equals(uid)) return;
        // Same mute / block switches as any other chat.
        if (isOn(FirebaseUtils.db().getReference("muted").child(uid).child(OfficialAccount.UID))
                || isOn(FirebaseUtils.getBlocksRef(uid).child(OfficialAccount.UID))) return;

        NotificationManager nm = c.getSystemService(NotificationManager.class);
        if (Build.VERSION.SDK_INT >= 26) {
            nm.createNotificationChannel(new NotificationChannel(CHANNEL, "CallX official",
                    NotificationManager.IMPORTANCE_DEFAULT));
        }
        boolean locked = ChatLockManager.getInstance(c).isLocked(OfficialAccount.chatId(uid));
        String title = locked ? OfficialAccount.NAME : data.getOrDefault("title", OfficialAccount.NAME);
        String body = locked ? "New message" : data.getOrDefault("body", "");
        Intent chat = new Intent(c, ChatActivity.class)
                .putExtra("partnerUid", OfficialAccount.UID)
                .putExtra("partnerName", OfficialAccount.NAME)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TOP);
        PendingIntent open = PendingIntent.getActivity(c, 7001, chat,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
        nm.notify(CHANNEL, 7001, new NotificationCompat.Builder(c, CHANNEL)
                .setSmallIcon(android.R.drawable.stat_notify_chat)
                .setContentTitle(title)
                .setContentText(body)
                .setStyle(new NotificationCompat.BigTextStyle().bigText(body))
                .setContentIntent(open)
                .setAutoCancel(true)
                .build());
    }

    private static boolean isOn(DatabaseReference ref) {
        try {
            Object v = Tasks.await(ref.get(), 4, TimeUnit.SECONDS).getValue();
            return v != null && !Boolean.FALSE.equals(v);
        } catch (Exception e) {
            return false;   // offline or slow: better to notify
        }
    }
}
