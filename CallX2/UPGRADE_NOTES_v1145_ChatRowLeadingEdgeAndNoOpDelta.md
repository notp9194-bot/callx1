# v1145 — Chats-tab 1:1 row: leading-edge delta, no-op delta skip, ordered passes, snapshot signature
Build NOT verified here (no Android SDK / javac in sandbox; brace balance checked only). Client-only: rules (v819) and
server files are unchanged from v1144.

## 1. Leading-edge delta dispatch (ChatsFragment.scheduleContactsDelta / runContactsDelta)
Before: every contacts child event waited a full 120 ms trailing debounce (and a continuous burst kept extending it).
Now: once the initial-burst pass has been dispatched, the first event after idle is processed IMMEDIATELY (incoming
message row updates ~120 ms sooner). Events inside the window still coalesce (trailing), with a 300 ms max-wait cap.
The initial 60-row onChildAdded replay is unchanged: one pass (not primed until it has been dispatched).

## 2. No-op delta skip
`userRowSig(User)` hashes every field User can carry. A row whose parsed content equals the last merged one is dropped in
the background pass: no enrichment, no Room write (syncedAt always differed, so it always wrote), no merge/sort/diff,
no snapshot/ViewModel copy, no main-thread hop. Contact-row keys with no User field (typing, mutedBy, ...) therefore cost
nothing. Signatures are committed on the same serial thread right after the Room write, removals clear theirs, onDestroy
clears the map.

## 3. Ordered delta passes (needed by 1)
Passes run on one serial thread (ChatContactsDelta). Old rule "drop result if ticket != latest" could throw away a
finished older pass's rows (not re-sent: accumulators are cleared at dispatch) and let two Room writes race. Now every pass
is merged in dispatch order; the main-thread guard only rejects a result older than one already applied.

## 4. ChatSnapshotCache signature
sig now also covers lastMessageType, lastMessageSenderUid, photoUrl, avatarVersion (all persisted by writeFile). A tick-,
media-label- or avatar-only change used to skip the disk write -> stale cold-open row.

## Not done on purpose
Moving merge/sort/buildDisplayList off main (contacts is main-owned; ~60 rows is sub-millisecond). Profile first.

## Device check
Receive a message with Chats open: row updates without the old ~120 ms lag. Send 5 quick messages from the other phone:
no row lost, order correct. Change only an unmapped key on contacts/{me}/{partner} (e.g. via console): no Room write /
no submitList. Tick flip only -> kill app -> cold open shows the new tick.
