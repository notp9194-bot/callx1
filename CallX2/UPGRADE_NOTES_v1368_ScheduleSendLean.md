# v1368 — Scheduled-send: zero cost on chat open

Before (every 1:1 chat open, +600ms): new ChatScheduledSendController, a persistent
Firebase `addValueEventListener` on `scheduledMessages/{chatId}`, reflection parse +
sort + new SimpleDateFormat per snapshot — even for chats that never scheduled anything.

After:
- ChatActivity runs ONE indexed Room `COUNT(*)` on the IO executor. The controller is only
  built (and the banner only loaded) when count > 0.
- Banner is driven by Room (`getPendingSync`), no Firebase listener. Room is written on
  schedule, deleted on cancel and by ChatScheduledMessageWorker on fire.
- SimpleDateFormat instances are lazy + cached per controller.
- Self-heal: rows >24h past sendAt are purged; worker also clears the Room row when the
  Firebase entry is already gone.

Bug fix: cancelling a scheduled message now also removes the Firebase queue entry
(it was left behind, so the old listener-driven banner kept showing it).

Files: ChatActivity, ChatScheduledSendController, ChatScheduledMessageWorker,
ScheduledMessageDao (queries only, no Room schema/version change).
Known tradeoff: a message scheduled from another device/after reinstall won't show a banner
on this device (Room is local); it still fires normally.
