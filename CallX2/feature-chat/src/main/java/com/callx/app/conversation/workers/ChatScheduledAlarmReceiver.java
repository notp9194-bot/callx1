package com.callx.app.conversation.workers;

import android.app.AlarmManager;
import android.app.PendingIntent;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.os.Build;

/**
 * v1370: wakes the scheduled-send worker at the chosen minute even under Doze.
 *
 * A WorkManager initial delay alone is batched/deferred by the system when the device is idle, so a
 * scheduled message could land minutes late. This alarm (setAndAllowWhileIdle — no exact-alarm
 * permission needed) fires at sendAt and enqueues the same unique work with zero delay, which
 * REPLACEs the delayed backup. The delayed work stays as the reboot/process-death safety net, and
 * the worker is idempotent (message id == scheduleId), so a double run can't double-send.
 */
public class ChatScheduledAlarmReceiver extends BroadcastReceiver {

    private static final String EXTRA_CHAT_ID     = "chat_id";
    private static final String EXTRA_SCHEDULE_ID = "schedule_id";
    private static final String EXTRA_IS_GROUP    = "is_group";

    @Override
    public void onReceive(Context context, Intent intent) {
        if (intent == null) return;
        String chatId = intent.getStringExtra(EXTRA_CHAT_ID);
        String scheduleId = intent.getStringExtra(EXTRA_SCHEDULE_ID);
        if (chatId == null || scheduleId == null) return;
        ChatScheduledMessageWorker.runNow(context.getApplicationContext(), chatId, scheduleId,
                intent.getBooleanExtra(EXTRA_IS_GROUP, false));
    }

    static void arm(Context ctx, String chatId, String scheduleId, boolean isGroup, long sendAtMs) {
        try {
            AlarmManager am = (AlarmManager) ctx.getSystemService(Context.ALARM_SERVICE);
            if (am == null) return;
            PendingIntent pi = pendingIntent(ctx, chatId, scheduleId, isGroup, PendingIntent.FLAG_UPDATE_CURRENT);
            if (pi == null) return;
            if (Build.VERSION.SDK_INT >= 23) am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, sendAtMs, pi);
            else am.set(AlarmManager.RTC_WAKEUP, sendAtMs, pi);
        } catch (Exception ignored) {
            // Alarm is an accuracy boost only — the delayed WorkManager job still fires.
        }
    }

    static void disarm(Context ctx, String chatId, String scheduleId) {
        try {
            AlarmManager am = (AlarmManager) ctx.getSystemService(Context.ALARM_SERVICE);
            if (am == null) return;
            PendingIntent pi = pendingIntent(ctx, chatId, scheduleId, false, PendingIntent.FLAG_NO_CREATE);
            if (pi != null) { am.cancel(pi); pi.cancel(); }
        } catch (Exception ignored) {}
    }

    private static PendingIntent pendingIntent(Context ctx, String chatId, String scheduleId,
                                               boolean isGroup, int baseFlag) {
        Intent i = new Intent(ctx, ChatScheduledAlarmReceiver.class);
        i.setAction("com.callx.app.SCHEDULED_SEND." + scheduleId);   // unique per message (Intent.filterEquals)
        i.putExtra(EXTRA_CHAT_ID, chatId);
        i.putExtra(EXTRA_SCHEDULE_ID, scheduleId);
        i.putExtra(EXTRA_IS_GROUP, isGroup);
        int flags = baseFlag | (Build.VERSION.SDK_INT >= 23 ? PendingIntent.FLAG_IMMUTABLE : 0);
        return PendingIntent.getBroadcast(ctx, scheduleId.hashCode(), i, flags);
    }
}
