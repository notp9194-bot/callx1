# v1132 — Group chat: ack storm, off-main parse, listener diffing (on top of v1131)

Build NOT verified here (no Android SDK; javac syntax-only pass, no new parse errors vs v1131) — compile + device-check before shipping.

## 1. Receipts / ticks (`GroupChatActivity.markRead`, `GroupMessageStatusSync`)
- Skip what is already done: the message snapshot's `deliveredBy`/`readBy` (my receipt) and `status` (aggregate) decide.
  `stamp` (transaction) only if my receipt is missing; `checkAggregate` only if shared status hasn't reached the stage
  (still self-heals a stuck aggregate). Re-opening a group no longer re-acks the last 20 already-acked messages.
- Batched: delivered acks coalesce (48 ms); read acks keep a per-message 900 ms gap via a due-time queue + one timer
  (grey tick still precedes blue). New `ackDeliveredBatch` / `ackReadBatch`: ONE live-members read per batch, no
  per-message `HashSet(N)` copy (shared member-uid snapshot, invalidated wherever memberNames' key set changes).
- Old single-message APIs untouched (CallxMessagingService still uses them).

## 2. Message listeners parse off-main
- `onChildAdded`: `getValue(Message.class)` (reflection mapper) now runs inside the sender-sharded decrypt task
  (shard key = snapshot's `senderId`, same string as before -> per-sender FIFO preserved).
- `onChildChanged`: parsed on main only when `MessagePagingAdapter.hasLocalEditMark(id)` (possible echo of our own
  edit, rare); every other change is parsed off-main. Shared body = `processChangedMessage`.

## 3. Typing header
- `typingListener` builds into a reused scratch map and refreshes subtitle + strip only if who-is-typing changed.

## 4. Watching banner / viewing dots (`GroupWatchingController`)
- `chatViewing` and `chatPresence`: whole-node ValueEventListener -> ChildEventListener with persistent maps
  (uid->messageId, sorted active-watcher set = same order as before). One render per main-loop turn, only when the
  set/map really changed. No per-tick re-parse / HashSet / banner rebuild.

Not done (needs backend): `onlineCount` aggregate so big groups needn't download all of `memberPresence`.

Files: group/{GroupChatActivity, GroupWatchingController}.java, conversation/MessagePagingAdapter.java,
core/utils/GroupMessageStatusSync.java
