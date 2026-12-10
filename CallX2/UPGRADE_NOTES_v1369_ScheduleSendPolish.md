# v1369 — Scheduled-send polish (on top of v1368)

- **Group chat** (`GroupScheduledSendController`): same lean path as 1:1 — no Firebase listener on open,
  controller built lazily (one Room COUNT on IO), banner from Room, cached SimpleDateFormat.
  Fixed: the group banner looked up `ll_scheduled_banner` by id, which is null while it is still a
  ViewStub, so it never showed; it now inflates the stub.
- **Worker** (`ChatScheduledMessageWorker`): Room-first — reads the queued row locally and goes straight to
  the multi-path write (one network round-trip less). Firebase read only as fallback. Contacts/push and
  Room bookkeeping now run on the worker thread (they ran in a main-thread callback before).
- **Picker** (`SchedulePickerHelper`, shared by 1:1 + group): one-tap presets (In 1 hour / Tonight 8 PM /
  Tomorrow 9 AM); custom path keeps Date+Time dialogs, now with milliseconds zeroed.
- **Banner stub** is pre-inflated (hidden) while the picker is on screen — no inflate on the confirm frame.
- **Dark mode**: manage dialog and banner use theme colours (colorAccent / textColorPrimary / textColorSecondary)
  instead of hardcoded hex; cancel button gets a ripple.
- **ChatIconBarView**: single reusable schedule fade animator (was new ValueAnimator + lambda per typing start).
- **ChatActivity / GroupChatActivity**: schedule listeners are method refs; removed the duplicate long-press
  haptic (ChatIconBarView already fires it).

Known, NOT changed (needs a product decision): group scheduled messages are enqueued with
`schedule(ctx, id, groupId, sendAt)` — chatId/scheduleId swapped vs. the worker's signature — and the worker
publishes to `messages/{chatId}`, not `groupMessages/{groupId}`. So group scheduled sends don't actually
deliver today. Fixing the arg order alone would write into the wrong node; needs a group-aware worker path.
