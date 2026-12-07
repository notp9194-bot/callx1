# v1128 — Group open + Message Info: "ultra" pass (includes v1127)

Build NOT verified here (no Android SDK/javac in the sandbox) — compile + device-check before shipping.

## 1. Open-path disk restores moved off the main thread
- New `group/GroupOpenPrefetch`. Chat-list row tap (`ChatListAdapter.openGroupChat`) and group-list tap
  (`GroupAdapter`) call `GroupOpenPrefetch.start(ctx, groupId)`: `ChatAvatarBinder.restoreInlineAvatars` +
  `GroupMemberSnapshot.restore` run on `AppBgExecutor` while the Activity is launching.
- `GroupChatActivity.onCreate` does `GroupOpenPrefetch.take(groupId, 24ms)`. Normal case: result is already there,
  zero main-thread I/O/decode. Not started (notification / deep link) or pool slow (> 24 ms) -> falls back to the old
  synchronous restore, so the v1127 "no rebind ~600 ms after open" guarantee is never lost.

## 2. One member's photo no longer invalidates every strip
- `MessagePagingAdapter.onMemberPhotosChanged` no longer calls `bumpSeenByEpoch()` + `bumpPhotosEpoch()`.
  `notePhotosChanged(uids)` stamps the changed uids with a sequence number; each seen-by / reactor / poll-voter memo
  keeps the sequence it was verified at and is rebuilt on its next bind only if one of ITS uids changed
  (<= 5 HashMap lookups once, then re-verified). `setGroupMemberPhotos` (whole map replaced) still bumps everything.

## 3. Info sheet shell pre-built at idle
- `MessageInfoBottomSheet.prewarmShell`: BottomSheetDialog (window + decor + bottom-sheet container) and
  `bottom_sheet_message_info` are built in two idle passes. The sheet returns them from `onCreateDialog` /
  `onCreateView` via `SheetPoolHost.takePrebuiltInfoShell()`. One-shot: re-built after the sheet closes; dropped on
  Activity destroy and on day/night flip (rows pool too).

## 4. Work starts at SELECT, not at Info tap
- Multi-select listener, count == 1 and own message: `prepareInfoForSelection()` warms the first screen of Info-row
  avatars and attaches the live `GroupMessageReadObserver` (bubble ticks + readBy are fresh before the tap).
  `showGroupMessageInfoDialog` adopts that observer (same msg id + member count) instead of detach/attach/wait.
  Deselect / other action -> `cancelInfoPrep()` detaches an un-adopted observer. Observer creation extracted to
  `attachInfoReadByObserver`.

## 5. Baseline profile
- `app/src/main/baseline-prof.txt`: GroupMemberSnapshot, GroupOpenPrefetch, GroupMemberProfiles, MessageInfo*
  (sheet, adapter, row builder, row, data, bridge), GroupMessageReadObserver, RowAvatarTarget, the new
  GroupChatActivity / MessagePagingAdapter methods. Re-run the profile generator when convenient.

## 6. Live tick = incremental, off-main
- `MessageInfoRowBuilder.RowCache`: member rows are reused by uid when name/photo/time/tick/section are unchanged ->
  only the member that moved is re-formatted/re-URL'd; it lands in its new section because the list is still
  assembled per section. `MessageInfoRow.contentEquals` has an identity fast path.
- `MessageInfoAdapter` list is an immutable snapshot; the `DiffUtil` pass now runs on the row executor
  (`MessageInfoAdapter.diff`) and main only `applyDiff`s it (falls back to a sync diff if the list moved on).

## 7. Server (functions/index.js — deploy separately)
- `mirrorPresenceOnLastSeenChange`: while the user is online, a lastSeen write is mirrored only when it crosses a
  minute boundary; offline writes always mirror; online flips unchanged. Deploy:
  `firebase deploy --only functions:mirrorPresenceOnLastSeenChange`.

## Device check
1. Tap a group from the chat list twice: no main-thread restore slice in Perfetto (`GroupOpen#prefetch` on a bg thread).
2. Change one member's photo while the chat is open: only that member's avatars redraw; other seen-by strips keep memos.
3. Select your own message, wait 1 s, tap Info: sheet appears with rows + avatars on first frame; Perfetto shows
   `MessageInfo#prewarmShell` at idle after open and again after close.
4. Select then deselect: no leftover listener on groupMessages/{gid}/{msgId}.
5. With the sheet open, have another member read: that member moves Pending -> Read, other rows untouched.
