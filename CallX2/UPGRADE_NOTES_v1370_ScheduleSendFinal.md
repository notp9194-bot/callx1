# v1370 — Scheduled-send: final pass (on top of v1369)

1. **Group scheduled send now actually delivers.** The group controller passed (id, groupId) to a
   (chatId, scheduleId) API, and the worker only knew 1:1 (`messages/{chatId}`). Args fixed; worker has a
   group path (`isGroup` input): reads the queue entry (keeps reply-to), encrypts with the group Sender Key
   exactly like a live group send (plaintext fallback on failure), writes `groupMessages/{groupId}/{id}`,
   and does the same groups/{id} lastMessage* update + `notifyGroupMessage`.
   Not re-checked at fire time: admins-only / slow-mode (same as before for scheduled sends).
2. **Zero DB on chat open.** `ScheduledPendingIndex` — process-wide in-memory set of chats with a pending
   send, loaded by one DISTINCT query the first time any chat opens in a process; kept current by
   schedule / cancel / worker fire. 1:1 and group open paths answer from memory.
3. **Baseline profile** rules added for ChatScheduledSendController, GroupScheduledSendController,
   SchedulePickerHelper, ScheduledPendingIndex, ChatScheduledMessageWorker, ChatScheduledAlarmReceiver, DAO.
4. **Timing accuracy:** `ChatScheduledAlarmReceiver` (AlarmManager.setAndAllowWhileIdle, no exact-alarm
   permission) re-enqueues the unique work with zero delay at sendAt; the delayed WorkManager job stays as the
   reboot/process-death backup. Message id == scheduleId, so a double run rewrites the same node (no duplicates).
   Cancel also disarms the alarm. Manifest: receiver registered in feature-chat.

Deliberately NOT done:
- Reserving the schedule slot's width to avoid a layout pass: with attach/camera kept visible while typing it
  would leave a permanent blank gap in the idle input bar; the layout runs once on empty→text only.
- Manage dialog → RecyclerView/XML: tap-only, a handful of rows, no measurable gain.
