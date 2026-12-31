package com.callx.app.services;
import android.app.NotificationManager;
import androidx.core.app.NotificationCompat;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.os.Bundle;
import androidx.core.app.RemoteInput;
import androidx.work.Data;
import androidx.work.Constraints;
import androidx.work.NetworkType;
import androidx.work.OneTimeWorkRequest;
import androidx.work.WorkManager;
import com.callx.app.utils.Constants;
import com.callx.app.utils.FirebaseUtils;
import com.callx.app.utils.PushNotify;
import com.callx.app.db.AppDatabase;
import com.google.firebase.auth.FirebaseAuth;
import com.google.firebase.database.DatabaseReference;
import com.google.firebase.database.ServerValue;
import java.util.HashMap;
import java.util.Map;
import com.callx.app.call.CallActivity;
import com.callx.app.incoming.IncomingCallActivity;
public class NotificationActionReceiver extends BroadcastReceiver {
    /**
     * v1588: replies run as expedited work (Android 12+; older versions would need a foreground
     * notification) and wait for a network instead of failing.
     */
    private static OneTimeWorkRequest.Builder replyBuilder() {
        OneTimeWorkRequest.Builder b = new OneTimeWorkRequest.Builder(
                com.callx.app.workers.NotificationReplyWorker.class)
                .setConstraints(new androidx.work.Constraints.Builder()
                        .setRequiredNetworkType(androidx.work.NetworkType.CONNECTED)
                        .build());
        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.S) {
            b.setExpedited(androidx.work.OutOfQuotaPolicy.RUN_AS_NON_EXPEDITED_WORK_REQUEST);
        }
        return b;
    }

    /** Removes one chat's notification, and the group summary once no other chat is left under it. */
    private static void cancelChat(NotificationManager nm, int notifId, String groupKey) {
        if (nm == null) return;
        nm.cancel(notifId);
        try {
            android.service.notification.StatusBarNotification summary = null;
            for (android.service.notification.StatusBarNotification n : nm.getActiveNotifications()) {
                if (!groupKey.equals(n.getNotification().getGroup())) continue;
                if ((n.getNotification().flags & android.app.Notification.FLAG_GROUP_SUMMARY) != 0) summary = n;
                else if (n.getId() != notifId) return;   // another chat is still showing
                // the cancelled one may still be listed for a moment: ignored
            }
            if (summary != null) nm.cancel(summary.getTag(), summary.getId());
        } catch (RuntimeException e) {
            android.util.Log.w("NotificationActionReceiver", "summary check failed", e);
        }
    }

    @Override public void onReceive(Context context, Intent intent) {
        // Fix 3: goAsync() — OS ko batao ki background kaam chal raha hai
        // Bina iske killed state mein receiver finish hote hi Thread/Firebase drop ho jaata hai
        final PendingResult pendingResult = goAsync();

        String action = intent.getAction();
        if (action == null) { pendingResult.finish(); return; }
        String chatId       = intent.getStringExtra(Constants.EXTRA_CHAT_ID);
        String partnerUid   = intent.getStringExtra(Constants.EXTRA_PARTNER_UID);
        String partnerName  = intent.getStringExtra(Constants.EXTRA_PARTNER_NAME);
        String partnerPhoto = intent.getStringExtra(Constants.EXTRA_PARTNER_PHOTO);
        int notifId         = intent.getIntExtra(Constants.EXTRA_NOTIF_ID, 0);
        if (FirebaseAuth.getInstance().getCurrentUser() == null) { pendingResult.finish(); return; }
        final String myUid  = FirebaseUtils.getCurrentUid();
        final String myName = FirebaseUtils.getCurrentName();
        NotificationManager nm = (NotificationManager)
            context.getSystemService(Context.NOTIFICATION_SERVICE);
        if (Constants.ACTION_MARK_READ.equals(action)) {
            cancelChat(nm, notifId, Constants.GROUP_KEY_MESSAGES);
            if (partnerUid != null) {
                com.callx.app.sync.MarkReadWorker.start(context, false, partnerUid, chatId, pendingResult);
            } else {
                pendingResult.finish();
            }
            return;
        }
        // (Feature 1) Mute — sound off. Future notifications silent show honge.
        if (Constants.ACTION_MUTE.equals(action)) {
            if (partnerUid != null) {
                FirebaseUtils.db().getReference("muted")
                    .child(myUid).child(partnerUid).setValue(true);
            }
            cancelChat(nm, notifId, Constants.GROUP_KEY_MESSAGES);
            // Fix 4: Toast removed — background/killed state mein crash karta hai
            pendingResult.finish();
            return;
        }
        // (Feature 2) Block — future me real notification ki jagah
        // "Unblock {sender}" prompt aayega.
        if (Constants.ACTION_BLOCK.equals(action)) {
            if (partnerUid != null) {
                FirebaseUtils.db().getReference("blocked")
                    .child(myUid).child(partnerUid).setValue(true);
            }
            cancelChat(nm, notifId, Constants.GROUP_KEY_MESSAGES);
            // Fix 4: Toast removed
            pendingResult.finish();
            return;
        }
        // (Feature 3) Unblock — block hata do, agla message normally aayega
        if (Constants.ACTION_UNBLOCK.equals(action)) {
            if (partnerUid != null) {
                FirebaseUtils.db().getReference("blocked")
                    .child(myUid).child(partnerUid).removeValue();
            }
            if (nm != null) nm.cancel(notifId);
            // Fix 4: Toast removed
            pendingResult.finish();
            return;
        }
          
          // ── Snooze actions (1h / 8h / 24h) ──────────────────────────────────
          if (Constants.ACTION_SNOOZE_1H.equals(action)  ||
              Constants.ACTION_SNOOZE_8H.equals(action)  ||
              Constants.ACTION_SNOOZE_24H.equals(action)) {
              cancelChat(nm, notifId, Constants.GROUP_KEY_MESSAGES);
              long delay;
              if (Constants.ACTION_SNOOZE_1H.equals(action))  delay = 60 * 60 * 1000L;
              else if (Constants.ACTION_SNOOZE_8H.equals(action)) delay = 8 * 60 * 60 * 1000L;
              else delay = 24 * 60 * 60 * 1000L;
              try {
                  com.callx.app.services.NotificationSnoozeReceiver.snoozePi(
                      context, action, notifId,
                      chatId, partnerName, partnerUid,
                      intent.getStringExtra("snooze_message")).send();
              } catch (android.app.PendingIntent.CanceledException e) {
                  android.util.Log.w("NotificationActionReceiver", "Snooze PendingIntent cancelled", e);
              }
              // Re-schedule via AlarmManager
              android.app.AlarmManager am = (android.app.AlarmManager)
                  context.getSystemService(android.content.Context.ALARM_SERVICE);
              if (am != null) {
                  Intent fireIntent = new Intent(context,
                      com.callx.app.services.NotificationSnoozeReceiver.class)
                      .setAction(com.callx.app.services.NotificationSnoozeReceiver.ACTION_SNOOZE_FIRE)
                      .putExtra(com.callx.app.services.NotificationSnoozeReceiver.EXTRA_NOTIF_ID, notifId)
                      .putExtra(com.callx.app.services.NotificationSnoozeReceiver.EXTRA_CHAT_ID, chatId)
                      .putExtra(com.callx.app.services.NotificationSnoozeReceiver.EXTRA_PARTNER_NAME, partnerName)
                      .putExtra(com.callx.app.services.NotificationSnoozeReceiver.EXTRA_PARTNER_UID, partnerUid)
                      .putExtra(com.callx.app.services.NotificationSnoozeReceiver.EXTRA_MESSAGE,
                          intent.getStringExtra("snooze_message"));
                  android.app.PendingIntent firePi = android.app.PendingIntent.getBroadcast(
                      context, notifId, fireIntent,
                      android.app.PendingIntent.FLAG_UPDATE_CURRENT |
                      android.app.PendingIntent.FLAG_IMMUTABLE);
                  if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.M)
                      am.setExactAndAllowWhileIdle(android.app.AlarmManager.RTC_WAKEUP,
                          System.currentTimeMillis() + delay, firePi);
                  else am.setExact(android.app.AlarmManager.RTC_WAKEUP,
                          System.currentTimeMillis() + delay, firePi);
              }
              // Fix 4: Toast removed — background mein crash karta hai
              android.util.Log.d("NotificationActionReceiver", "Snoozed");
              pendingResult.finish();
              return;
          }

          // ── Call back (missed call — voice) ───────────────────────────────
          if (Constants.ACTION_CALL_BACK.equals(action)) {
              if (nm != null) nm.cancel(notifId);
              if (partnerUid != null && !partnerUid.isEmpty()) {
                  context.getSharedPreferences("callx_missed_counts", Context.MODE_PRIVATE)
                      .edit().remove(Constants.PREF_MISSED_CALL_COUNT + "voice_" + partnerUid).apply();
                  // Clear multi-caller list too so summary is reset
                  com.callx.app.services.IncomingRingService.clearMissedCallersList(context);
                  boolean cbIsVideo = intent.getBooleanExtra(Constants.EXTRA_IS_VIDEO, false);
                  String  cbPhoto   = intent.getStringExtra(Constants.EXTRA_PARTNER_PHOTO);
                  try {
                      Intent callIntent = new Intent(context, com.callx.app.call.CallActivity.class);
                      callIntent.putExtra(Constants.EXTRA_PARTNER_UID,  partnerUid);
                      callIntent.putExtra(Constants.EXTRA_PARTNER_NAME, partnerName);
                      if (cbPhoto != null) callIntent.putExtra("partnerPhoto", cbPhoto);
                      callIntent.putExtra(Constants.EXTRA_IS_VIDEO, cbIsVideo);
                      callIntent.putExtra("isCaller", true);
                      callIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TOP);
                      context.startActivity(callIntent);
                  } catch (Exception callFailed) {
                      // Feature 7: Call failed → re-show notification with failure message
                      String missedAt = new java.text.SimpleDateFormat("h:mm a", java.util.Locale.getDefault())
                          .format(new java.util.Date());
                      com.callx.app.services.IncomingRingService.onCallBackFailed(
                          context, notifId, partnerName != null ? partnerName : "Unknown",
                          "voice call", missedAt);
                  }
              }
              pendingResult.finish();
              return;
          }

          // ── Call back (missed call — video) ───────────────────────────────
          if (Constants.ACTION_VIDEO_CALL_BACK.equals(action)) {
              if (nm != null) nm.cancel(notifId);
              if (partnerUid != null && !partnerUid.isEmpty()) {
                  context.getSharedPreferences("callx_missed_counts", Context.MODE_PRIVATE)
                      .edit().remove(Constants.PREF_MISSED_CALL_COUNT + "video_" + partnerUid).apply();
                  String cbPhoto = intent.getStringExtra(Constants.EXTRA_PARTNER_PHOTO);
                  try {
                      Intent vcIntent = new Intent(context, com.callx.app.call.CallActivity.class);
                      vcIntent.putExtra(Constants.EXTRA_PARTNER_UID,  partnerUid);
                      vcIntent.putExtra(Constants.EXTRA_PARTNER_NAME, partnerName);
                      if (cbPhoto != null) vcIntent.putExtra("partnerPhoto", cbPhoto);
                      vcIntent.putExtra(Constants.EXTRA_IS_VIDEO, true);
                      vcIntent.putExtra("isCaller", true);
                      vcIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TOP);
                      context.startActivity(vcIntent);
                  } catch (Exception callFailed) {
                      // Feature 7: Call failed → re-show notification with failure message
                      String missedAt = new java.text.SimpleDateFormat("h:mm a", java.util.Locale.getDefault())
                          .format(new java.util.Date());
                      com.callx.app.services.IncomingRingService.onCallBackFailed(
                          context, notifId, partnerName != null ? partnerName : "Unknown",
                          "video call", missedAt);
                  }
              }
              pendingResult.finish();
              return;
          }

          // ── FEATURE 2: Quick Reply chips ──────────────────────────────────
          if (Constants.ACTION_QUICK_REPLY_1.equals(action) ||
              Constants.ACTION_QUICK_REPLY_2.equals(action) ||
              Constants.ACTION_QUICK_REPLY_3.equals(action)) {
              String qrText = intent.getStringExtra(Constants.EXTRA_QUICK_REPLY_TEXT);
              if (qrText != null && !qrText.isEmpty() &&
                  partnerUid != null && !partnerUid.isEmpty()) {
                  String chatId2 = FirebaseUtils.getChatId(myUid, partnerUid);
                  Data inputData = new Data.Builder()
                      .putString("myUid",      myUid)
                      .putString("myName",     myName != null ? myName : "")
                      .putString("chatId",     chatId2)
                      .putString("partnerUid", partnerUid)
                      .putString("text",       qrText)
                      .putInt("notifId",       notifId)
                      .putBoolean("isGroup",   false)
                      .build();
                  // ── Feature 2: Offline-safe WorkManager delivery ───────────
                  // Constraints.NONE (not NetworkType.CONNECTED) → message queued
                  // locally in Room and delivered when network is available.
                  Constraints replyConstraints = new Constraints.Builder()
                      .setRequiredNetworkType(NetworkType.CONNECTED)
                      .build();
                  OneTimeWorkRequest replyWork = replyBuilder()
                      .setInputData(inputData)
                      .setConstraints(replyConstraints)
                      .build();
                  WorkManager.getInstance(context.getApplicationContext()).enqueue(replyWork);
              }
              // Show "Sent ✓" update
              if (nm != null && partnerName != null) {
                  android.app.Notification sentNotif =
                      new NotificationCompat.Builder(context, Constants.CHANNEL_CALLS_MISSED)
                          .setSmallIcon(android.R.drawable.ic_dialog_email)
                          .setContentTitle(partnerName)
                          .setContentText("Sent ✓")
                          .setPriority(NotificationCompat.PRIORITY_MIN)
                          .setAutoCancel(true)
                          .build();
                  nm.notify(notifId, sentNotif);
              }
              pendingResult.finish();
              return;
          }

          // ── FEATURE 6: Missed Call Snooze (10 min) ───────────────────────
          if (Constants.ACTION_MISSED_CALL_SNOOZE.equals(action)) {
              if (nm != null) nm.cancel(notifId);
              if (partnerUid != null && !partnerUid.isEmpty()) {
                  boolean snoozeIsVideo = intent.getBooleanExtra(Constants.EXTRA_IS_VIDEO, false);
                  String  snoozePhoto   = intent.getStringExtra(Constants.EXTRA_PARTNER_PHOTO);
                  // Use MISSED_CALL_SNOOZE_FIRE so snooze receiver reshows full missed call notif
                  android.app.PendingIntent firePi =
                      com.callx.app.services.NotificationSnoozeReceiver.missedCallSnoozePi(
                          context, notifId, partnerUid, partnerName,
                          snoozePhoto != null ? snoozePhoto : "", snoozeIsVideo);
                  android.app.AlarmManager am = (android.app.AlarmManager)
                      context.getSystemService(android.content.Context.ALARM_SERVICE);
                  if (am != null) {
                      long triggerAt = System.currentTimeMillis() + Constants.MISSED_CALL_SNOOZE_MS;
                      if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.M)
                          am.setExactAndAllowWhileIdle(android.app.AlarmManager.RTC_WAKEUP, triggerAt, firePi);
                      else
                          am.setExact(android.app.AlarmManager.RTC_WAKEUP, triggerAt, firePi);
                  }
              }
              pendingResult.finish();
              return;
          }
  
          // ── Call actions ────────────────────────────────────────────────
          String callId = intent.getStringExtra(Constants.EXTRA_CALL_ID);
          boolean isVid = intent.getBooleanExtra(Constants.EXTRA_IS_VIDEO, false);
          // Decline call — reject without opening app
          if (Constants.ACTION_DECLINE_CALL.equals(action)) {
              if (nm != null) nm.cancel(Constants.CALL_RING_NOTIF_ID);
              context.stopService(new android.content.Intent(context,
                  com.callx.app.services.IncomingRingService.class));
              if (callId != null && !callId.isEmpty()) {
                  com.callx.app.utils.FirebaseUtils.db()
                      .getReference("activeCalls").child(callId)
                      .child("status").setValue("rejected");
              }
              // FIX-2: Caller ko missed call notification bhejo
              // partnerUid here = the CALLER (who rang us), myUid = us (who declined)
              if (partnerUid != null && !partnerUid.isEmpty()) {
                  PushNotify.notifyMissedCall(
                      partnerUid,  // caller ko bhejo
                      myUid,       // hum hai receiver (missed by us = caller ke liye missed)
                      myName != null ? myName : "",
                      callId != null ? callId : "",
                      isVid,
                      partnerPhoto != null ? partnerPhoto : ""  // BUG-3 FIX: caller avatar bhi bhejo
                  );
              }
              pendingResult.finish();
              return;
          }

          // ── NEW: Reject with Voice Note — background/killed state ──────────────
          // Receiver incoming call notification se voice note record karke caller ko bhej sakta hai
          if (Constants.ACTION_REJECT_WITH_VOICE_NOTE.equals(action) ||
              Constants.ACTION_REJECT_WITH_VIDEO_NOTE.equals(action)) {
              final boolean noteIsVideo = Constants.ACTION_REJECT_WITH_VIDEO_NOTE.equals(action);
              if (nm != null) nm.cancel(Constants.CALL_RING_NOTIF_ID);
              context.stopService(new android.content.Intent(context,
                  com.callx.app.services.IncomingRingService.class));
              // Firebase pe call reject karo
              if (callId != null && !callId.isEmpty()) {
                  com.callx.app.utils.FirebaseUtils.db()
                      .getReference("activeCalls").child(callId)
                      .child("status").setValue("rejected");
              }
              // Caller ko missed call notification bhejo
              if (partnerUid != null && !partnerUid.isEmpty()) {
                  PushNotify.notifyMissedCall(
                      partnerUid,  // caller ko bhejo
                      myUid,       // hum receiver hain
                      myName != null ? myName : "",
                      callId != null ? callId : "",
                      isVid,
                      partnerPhoto != null ? partnerPhoto : ""
                  );
              }
              // AddNoteActivity kholo — receiver yahan mic/camera se note record karega
              if (partnerUid != null && !partnerUid.isEmpty()) {
                  String noteReceiverChatId = myUid.compareTo(partnerUid) < 0
                      ? myUid + "_" + partnerUid
                      : partnerUid + "_" + myUid;
                  try {
                      android.content.Intent noteIntent = new android.content.Intent(context,
                          com.callx.app.notes.AddNoteActivity.class);
                      noteIntent.putExtra(com.callx.app.notes.AddNoteActivity.EXTRA_PARTNER_UID,
                          partnerUid);
                      noteIntent.putExtra(com.callx.app.notes.AddNoteActivity.EXTRA_PARTNER_NAME,
                          partnerName != null ? partnerName : "");
                      noteIntent.putExtra(com.callx.app.notes.AddNoteActivity.EXTRA_PARTNER_PHOTO,
                          partnerPhoto != null ? partnerPhoto : "");
                      noteIntent.putExtra(com.callx.app.notes.AddNoteActivity.EXTRA_CHAT_ID,
                          noteReceiverChatId);
                      noteIntent.putExtra(com.callx.app.notes.AddNoteActivity.EXTRA_IS_VIDEO,
                          noteIsVideo);
                      noteIntent.addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK
                          | android.content.Intent.FLAG_ACTIVITY_CLEAR_TOP);
                      context.startActivity(noteIntent);
                  } catch (Exception noteEx) {
                      android.util.Log.w("NotificationActionReceiver",
                          "AddNoteActivity launch failed from notification", noteEx);
                  }
              }
              pendingResult.finish();
              return;
          }

          // Accept call — dismiss ring notification, open IncomingCallActivity
          if (Constants.ACTION_ACCEPT_CALL.equals(action)) {
              if (nm != null) nm.cancel(Constants.CALL_RING_NOTIF_ID);
              context.stopService(new android.content.Intent(context,
                  com.callx.app.services.IncomingRingService.class));
              android.content.Intent open = new android.content.Intent(context,
                  com.callx.app.incoming.IncomingCallActivity.class);
              open.addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK
                  | android.content.Intent.FLAG_ACTIVITY_CLEAR_TOP);
              open.putExtra(Constants.EXTRA_CALL_ID,       callId);
              open.putExtra(Constants.EXTRA_PARTNER_UID,   partnerUid);
              open.putExtra(Constants.EXTRA_PARTNER_NAME,  partnerName);
              open.putExtra(Constants.EXTRA_PARTNER_PHOTO, partnerPhoto); // BUG-1 FIX: photo pass karo
              // BUG-1 FIX: partnerThumb bhi pass karo (fast avatar for CallActivity)
              String acceptThumb = intent.getStringExtra("partnerThumb");
              if (acceptThumb != null) open.putExtra("partnerThumb", acceptThumb);
              open.putExtra(Constants.EXTRA_IS_VIDEO,      isVid);
              context.startActivity(open);
              pendingResult.finish();
              return;
          }
          // ── End call — hang up from notification shade during active call ──
          if (Constants.ACTION_END_CALL.equals(action)) {
              if (nm != null) nm.cancel(Constants.CALL_ONGOING_NOTIF_ID);
              context.stopService(new android.content.Intent(context,
                  com.callx.app.services.CallForegroundService.class));
              if (callId != null && !callId.isEmpty()) {
                  com.callx.app.utils.FirebaseUtils.db()
                      .getReference("activeCalls").child(callId)
                      .child("status").setValue("ended");
              }
              pendingResult.finish();
              return;
          }

          // ── Mute / Unmute mic from notification ────────────────────────
          if (Constants.ACTION_TOGGLE_MIC.equals(action)) {
              com.callx.app.services.CallForegroundService.micOn =
                  !com.callx.app.services.CallForegroundService.micOn;
              boolean nowMicOn = com.callx.app.services.CallForegroundService.micOn;
              // CallActivity ko broadcast karo taaki WebRTC track bhi toggle ho
              Intent micBroadcast = new Intent("com.callx.app.INTERNAL_TOGGLE_MIC");
              micBroadcast.putExtra(Constants.EXTRA_MIC_ON, nowMicOn);
              context.sendBroadcast(micBroadcast);
              // Service restart karo taaki notification update ho
              Intent svcIntent = new Intent(context,
                  com.callx.app.services.CallForegroundService.class);
              svcIntent.putExtra(Constants.EXTRA_MIC_ON, nowMicOn);
              context.startService(svcIntent);
              pendingResult.finish();
              return;
          }

          // ── Camera On/Off from notification ────────────────────────────
          if (Constants.ACTION_TOGGLE_CAMERA.equals(action)) {
              com.callx.app.services.CallForegroundService.camOn =
                  !com.callx.app.services.CallForegroundService.camOn;
              boolean nowCamOn = com.callx.app.services.CallForegroundService.camOn;
              // CallActivity ko broadcast karo
              Intent camBroadcast = new Intent("com.callx.app.INTERNAL_TOGGLE_CAMERA");
              camBroadcast.putExtra(Constants.EXTRA_CAM_ON, nowCamOn);
              context.sendBroadcast(camBroadcast);
              // Notification refresh
              Intent svcIntent = new Intent(context,
                  com.callx.app.services.CallForegroundService.class);
              svcIntent.putExtra(Constants.EXTRA_CAM_ON, nowCamOn);
              context.startService(svcIntent);
              pendingResult.finish();
              return;
          }

          // ── Missed call → Inline message reply ─────────────────────────
          if (Constants.ACTION_MISSED_CALL_MESSAGE.equals(action)) {
              // RemoteInput se typed text nikalo
              Bundle remoteResults = RemoteInput.getResultsFromIntent(intent);
              if (remoteResults != null) {
                  // Inline reply — text notification se hi type hua
                  CharSequence replyCs = remoteResults.getCharSequence(Constants.KEY_MISSED_CALL_REPLY);
                  String replyText = replyCs != null ? replyCs.toString().trim() : "";
                  if (!replyText.isEmpty() && partnerUid != null && !partnerUid.isEmpty()) {
                      // chatId compute karo (same pattern jo app mein hai)
                      String chatId2 = FirebaseUtils.getChatId(myUid, partnerUid);
                      Data inputData = new Data.Builder()
                          .putString("myUid",      myUid)
                          .putString("myName",     myName != null ? myName : "")
                          .putString("chatId",     chatId2)
                          .putString("partnerUid", partnerUid)
                          .putString("text",       replyText)
                          .putInt("notifId",       notifId)
                          .putBoolean("isGroup",   false)
                          .build();
                      // ── Feature 2: offline-queued delivery ──────────────────
                      Constraints mcConstraints = new Constraints.Builder()
                          .setRequiredNetworkType(NetworkType.CONNECTED)
                          .build();
                      OneTimeWorkRequest replyWork = replyBuilder()
                          .setInputData(inputData)
                          .setConstraints(mcConstraints)
                          .build();
                      WorkManager.getInstance(context.getApplicationContext()).enqueue(replyWork);

                      // Notification ko "Sent ✓" mein update karo — dismiss mat karo,
                      // taaki user ko pata chale message gaya
                      if (nm != null) {
                          android.app.Notification updatedNotif =
                              new NotificationCompat.Builder(context,
                                      Constants.CHANNEL_CALLS_MISSED)
                                  .setSmallIcon(android.R.drawable.ic_dialog_email)
                                  .setContentTitle(partnerName != null ? partnerName : "")
                                  .setContentText("Sent ✓")
                                  .setPriority(NotificationCompat.PRIORITY_MIN)
                                  .setAutoCancel(true)
                                  .build();
                          nm.notify(notifId, updatedNotif);
                      }
                  } else {
                      // Empty text — sirf dismiss karo
                      if (nm != null) nm.cancel(notifId);
                  }
              } else {
                  // RemoteInput nahi mila — fallback: ChatActivity kholo
                  if (nm != null) nm.cancel(notifId);
                  if (partnerUid != null && !partnerUid.isEmpty()) {
                      Intent msgOpenIntent = new Intent();
                      msgOpenIntent.setClassName(context, "com.callx.app.conversation.ChatActivity");
                      msgOpenIntent.putExtra(Constants.EXTRA_PARTNER_UID,   partnerUid);
                      msgOpenIntent.putExtra(Constants.EXTRA_PARTNER_NAME,  partnerName);
                      msgOpenIntent.putExtra("partnerPhoto", partnerPhoto != null ? partnerPhoto : "");
                      msgOpenIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TOP);
                      context.startActivity(msgOpenIntent);
                  }
              }
              pendingResult.finish();
              return;
          }
        // (v32.10) Small Window — notification se direct floating window launch
        if (Constants.ACTION_OPEN_SMALL_WINDOW.equals(action)) {
            if (nm != null) nm.cancel(notifId); // notification dismiss karo
            android.content.Context appCtx = context.getApplicationContext();
            // SYSTEM_ALERT_WINDOW check — agar permission nahi hai to Settings kholo
            if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.M
                    && !android.provider.Settings.canDrawOverlays(appCtx)) {
                Intent permIntent = new Intent(
                    android.provider.Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                    android.net.Uri.parse("package:" + appCtx.getPackageName()));
                permIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                appCtx.startActivity(permIntent);
                pendingResult.finish();
                return;
            }
            // SmallWindowService start karo (cross-module: Class.forName)
            try {
                Class<?> svcClass = Class.forName("com.callx.app.smallwindow.SmallWindowService");
                Intent svc = new Intent(appCtx, svcClass);
                svc.putExtra("userId", partnerUid != null ? partnerUid : "");
                svc.putExtra("name",   partnerName != null ? partnerName : "Chat");
                svc.putExtra("photo",  partnerPhoto != null ? partnerPhoto : "");
                svc.putExtra("status", "Online"); // live presence listener overwrites this immediately
                if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.O) {
                    appCtx.startForegroundService(svc);
                } else {
                    appCtx.startService(svc);
                }
            } catch (ClassNotFoundException e) {
                android.util.Log.w("NotifActionReceiver", "SmallWindowService not found", e);
            }
            pendingResult.finish();
            return;
        }
        // (Feature 4 / 12) Permanent block — sender ka koi notification nahi.
        // Sender ko ek baar return notification jaata hai.
        if (Constants.ACTION_PERMA_BLOCK.equals(action)) {
            if (partnerUid != null) {
                FirebaseUtils.db().getReference("permaBlocked")
                    .child(myUid).child(partnerUid).setValue(true);
                FirebaseUtils.db().getReference("blocked")
                    .child(myUid).child(partnerUid).setValue(true);
                PushNotify.notifyPermaBlock(partnerUid, myUid, myName);
            }
            cancelChat(nm, notifId, Constants.GROUP_KEY_MESSAGES);
            // Fix 4: Toast removed — background mein crash karta hai
            pendingResult.finish();
            return;
        }
        if (Constants.ACTION_SPECIAL_UNBLOCK.equals(action)) {
            if (partnerUid != null) {
                FirebaseUtils.db().getReference("blocked")
                    .child(myUid).child(partnerUid).removeValue();
                FirebaseUtils.db().getReference("permaBlocked")
                    .child(myUid).child(partnerUid).removeValue();
                FirebaseUtils.db().getReference("specialRequests")
                    .child(myUid).child(partnerUid).removeValue();
                FirebaseUtils.db().getReference("seenRequests")
                    .child(myUid).child(partnerUid).removeValue();
            }
            if (nm != null) nm.cancel(notifId);
            // Fix 4: Toast removed
            pendingResult.finish();
            return;
        }
        if (Constants.ACTION_REPLY.equals(action)) {
            Bundle remote = RemoteInput.getResultsFromIntent(intent);
            if (remote == null) { pendingResult.finish(); return; }
            CharSequence reply = remote.getCharSequence(Constants.KEY_TEXT_REPLY);
            if (reply == null) { pendingResult.finish(); return; }
            String text = reply.toString().trim();
            if (text.isEmpty() || chatId == null || partnerUid == null) { pendingResult.finish(); return; }

            // Fix 3: WorkManager use karo — killed state mein bhi guaranteed run karega
            // new Thread() OS kill kar deta tha jab receiver finish hota tha
            Data inputData = new Data.Builder()
                .putString("myUid",      myUid)
                .putString("myName",     myName)
                .putString("chatId",     chatId)
                .putString("partnerUid", partnerUid)
                .putString("text",       text)
                .putInt("notifId",       notifId)
                .putBoolean("isGroup",   false)
                .build();
            OneTimeWorkRequest replyWork = replyBuilder()
                .setInputData(inputData)
                .build();
            WorkManager.getInstance(context.getApplicationContext()).enqueue(replyWork);

            if (nm != null) nm.cancel(notifId);
            pendingResult.finish();
            return;
        }

        // ==================== GROUP NOTIFICATION ACTIONS ====================
        String groupId   = intent.getStringExtra(Constants.EXTRA_GROUP_ID);
        String groupName = intent.getStringExtra(Constants.EXTRA_GROUP_NAME);

        // Group: Mark as read — local notification cancel + server unread reset
        if (Constants.ACTION_GROUP_MARK_READ.equals(action)) {
            cancelChat(nm, notifId, Constants.GROUP_KEY_GROUPS);
            if (groupId != null && !groupId.isEmpty()) {
                com.callx.app.sync.MarkReadWorker.start(context, true, groupId, null, pendingResult);
            } else {
                pendingResult.finish();
            }
            return;
        }
        // Group: Mute
        if (Constants.ACTION_GROUP_MUTE.equals(action)) {
            if (groupId != null && !groupId.isEmpty()) {
                FirebaseUtils.db().getReference("groups")
                    .child(groupId).child("mutedBy").child(myUid).setValue(true);
            }
            cancelChat(nm, notifId, Constants.GROUP_KEY_GROUPS);
            // Fix 4: Toast removed
            pendingResult.finish();
            return;
        }
        // Group: Unmute
        if (Constants.ACTION_GROUP_UNMUTE.equals(action)) {
            if (groupId != null && !groupId.isEmpty()) {
                FirebaseUtils.db().getReference("groups")
                    .child(groupId).child("mutedBy").child(myUid).removeValue();
            }
            if (nm != null) nm.cancel(notifId);
            // Fix 4: Toast removed
            pendingResult.finish();
            return;
        }
        // Group: Leave
        if (Constants.ACTION_GROUP_LEAVE.equals(action)) {
            if (groupId != null && !groupId.isEmpty()) {
                Map<String, Object> upd = new HashMap<>();
                upd.put("groups/" + groupId + "/members/" + myUid, null);
                upd.put("groups/" + groupId + "/admins/"  + myUid, null);
                upd.put("groups/" + groupId + "/mutedBy/" + myUid, null);
                upd.put("groups/" + groupId + "/unread/"  + myUid, null);
                upd.put("userGroups/" + myUid + "/" + groupId, null);
                FirebaseUtils.db().getReference().updateChildren(upd);
                DatabaseReference sysRef = FirebaseUtils
                    .getGroupMessagesRef(groupId).push();
                Map<String, Object> sys = new HashMap<>();
                sys.put("id",         sysRef.getKey());
                sys.put("senderId",   "system");
                sys.put("senderName", "System");
                sys.put("text",       myName + " left the group");
                sys.put("type",       "system");
                sys.put("timestamp",  System.currentTimeMillis());
                // Feature 8: system-row avatar — same eventUid/eventPhoto
                // shape GroupInfoActivity#doLeaveGroup's postSystemMessage
                // overload writes for the in-app "Leave group" flow, so
                // leaving via this notification quick-action also shows
                // the leaver's avatar on the row.
                String myPhoto = FirebaseUtils.getCurrentPhotoUrl();
                sys.put("eventUid", myUid);
                if (myPhoto != null && !myPhoto.isEmpty()) sys.put("eventPhoto", myPhoto);
                sysRef.setValue(sys);
            }
            cancelChat(nm, notifId, Constants.GROUP_KEY_GROUPS);
            // Fix 4: Toast removed
            pendingResult.finish();
            return;
        }
        // Group: Inline reply — Fix 8: WorkManager use karo (same as 1-1 reply Fix 3)
        // Fix 2 + 11: groupName bhi pass karo taaki reply ke baad GroupChatActivity khul sake
        if (Constants.ACTION_GROUP_REPLY.equals(action)) {
            Bundle remote = RemoteInput.getResultsFromIntent(intent);
            if (remote == null) { pendingResult.finish(); return; }
            CharSequence reply = remote.getCharSequence(Constants.KEY_GROUP_TEXT_REPLY);
            if (reply == null) { pendingResult.finish(); return; }
            String text = reply.toString().trim();
            if (text.isEmpty() || groupId == null || groupId.isEmpty()) { pendingResult.finish(); return; }

            // Fix 11: groupName bhi include karo (pehle missing tha)
            Data inputData = new Data.Builder()
                .putString("myUid",     myUid)
                .putString("myName",    myName)
                .putString("chatId",    groupId)
                .putString("groupName", groupName != null ? groupName : "")
                .putString("text",      text)
                .putInt("notifId",      notifId)
                .putBoolean("isGroup",  true)
                .build();
            OneTimeWorkRequest replyWork = replyBuilder()
                .setInputData(inputData)
                .build();
            WorkManager.getInstance(context.getApplicationContext()).enqueue(replyWork);

            // Fix 2: Reply ke baad GroupChatActivity kholo
            // Note: feature-calls module mein GroupChatActivity class visible nahi —
            // string-based Intent use karo (no cross-module dependency needed)
            Intent openGroup = new Intent();
            openGroup.setClassName(context, "com.callx.app.group.GroupChatActivity");
            openGroup.putExtra("groupId",    groupId);
            openGroup.putExtra("groupName",  groupName != null ? groupName : "");
            openGroup.putExtra("groupPhoto", "");
            openGroup.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TOP
                | Intent.FLAG_ACTIVITY_SINGLE_TOP);
            try { context.startActivity(openGroup); } catch (Exception ignored) {}

            if (nm != null) nm.cancel(notifId);
            pendingResult.finish();
        }
    }
}
