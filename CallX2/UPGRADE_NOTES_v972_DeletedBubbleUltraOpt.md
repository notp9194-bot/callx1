# v972 - Deleted bubble ultra optimization
Problem: "You deleted this message" / "This message was deleted" bubble was re-measured, re-recorded and re-drawn on every chat open.
Root causes (MessageBubbleCanvasView / MessagePagingAdapter):
1. bind() as normal text, THEN setDeletedStyle(true) -> two measure/record passes (and a flip back on recycle).
2. Deleted style bypassed sTextLayoutCache -> new StaticLayout every measure; Typeface.create(ITALIC) per flip.
3. alpha 153 made bind()'s identical-rebind fast path (colour compare) always fail -> full rebind + invalidate every time.
4. Fresh layout/text identity every measure -> SharedKey (identity based) never matched -> no shared RenderNode.
Fix:
- bindDeleted(): style set first, ONE bind pass; identical rebind is a no-op (alpha-insensitive colour compare).
- Static italic DELETED_TYPEFACE; dedicated 16-entry deleted layout cache (sDeletedLayoutCache), cleared only on TRIM_MEMORY_COMPLETE.
- precomputeDeletedLayoutIfPossible(sent): prewarmed off the UI thread (CallxApp chat-class-preload + precomputeTextLayoutIfPossible(deleted=true)).
- Stable cached layout text identity -> all deleted bubbles of same side/width share ONE recorded RenderNode.

# v973 additions (deleted-message feature polish)
1. MessagePagingAdapter: deleted bubble bound with constant read/delivered=false (no ticks shown) -> tick flips never rebind it.
2. DiffUtil.areContentsTheSame: deleted (non view-once) rows compare only id/timestamp/edited -> status/reaction/poll/thumb churn ignored.
3. Bulk delete (ChatActivity multi-select): ONE Firebase updateChildren multi-path write, ONE Room softDeleteAll (1 paging invalidation instead of N),
   ONE outbox transaction (OutboxOperationDao.upsertAll + OfflineOutbox.enqueueDeleteForEveryoneBatch -> single scheduleNow;
   per-message scheduling used ExistingWorkPolicy.REPLACE and cancelled the running worker N times).
4. Single delete (Chat + Group): one Firebase write (deleted+text via updateChildren) instead of two.
5. baseline-prof.txt: bindDeleted / precomputeDeletedLayoutIfPossible / buildDeletedEntry / softDeleteAll / batch enqueue.
Checked, no change needed: chat-list last-message already hides deleted rows; reply-quote uses a constant string; URL-keyed bitmap pools are size-bounded LRU
and MessageModelCache fingerprint (includes `deleted`) replaces the old Message on the post-delete remap.

# v974 - deleted bubble re-bind on every chat open (root cause)
On chat open Firebase replays the last N messages incl. deleted ones. MessageDao.mergeIncomingMessages -> MessageMergePolicy.merge
returned the (already wiped) deleted row again -> INSERT OR REPLACE -> Room table invalidation -> Paging re-query/remap/diff, every open.
Fix: MessageMergePolicy.merge ignores a replay when BOTH local and incoming are deleted (non view-once): the tombstone is final,
softDelete()/softDeleteAll() already wipe it and are no-ops (no invalidation) when already deleted. Unit test added (deletedTombstone_replay_isIgnored).
Note: HWUI discards display lists of shared RenderNodes when the chat window stops (v886), so the first draw after reopen still records once per
visible bubble - that is Android behaviour, not a re-bind.

# v975 - deleted tombstone: less work per bind + smaller rows
Is it called on every chat open? Yes - the list is rebuilt, so the visible deleted row is bound/measured once per open. v972-v974 made each step a
cache hit (prewarmed layout, shared RenderNode, no Room re-write). v975 removes the remaining avoidable work:
1. MessagePagingAdapter.bindCanvasMessage: for a deleted non view-once row skip reply quote (+thumb pool/Glide/status-UI lookup),
   forwarded label, reaction memo/badge/avatar strip, big-reaction emoji and the reactions HW-layer decision (WhatsApp-style tombstone).
2. MessageDao.softDelete / softDeleteAll / softDeleteViewOnce now also NULL caption, thumbInlineData, blurHash, mediaItemsJson, reactionsJson,
   editHistoryJson, voiceUrl, voiceKeyEnc, mediaKeyEnc, replyToText/MediaUrl/ThumbBase64 -> smaller rows to load/map, and a deleted
   message no longer keeps its caption / edit history / inline thumbnail on disk. MessageMergePolicy does the same for a remote delete
   (and no longer re-fills editHistoryJson / thumbInlineData from the local row for a deleted incoming copy). Unit test added.

# v976 - deleted bubble "pops in after the others, neighbours shift" on every chat open (REAL BUG)
Cause: the instant "warm frame" (LastMessagesCache -> PagingData.from) HID deleted rows (isHiddenFromWarmFrame: deleted==true) on the wrong
assumption that the Paging query excludes them. It does not (getMessagesLatestDesc/Before/After/From have no deleted filter) and the adapter renders a
"You deleted this message" tombstone. So: warm frame = every bubble EXCEPT the tombstone; first Room generation = tombstone INSERTED mid-list ->
item-insert animation -> bubbles above move up / below move down. Every open. Other bubbles never did it because they are in both generations.
Fix:
- LastMessagesCache.isHiddenFromWarmFrame: only expired disappearing messages are hidden; deleted tombstones stay (warm frame == Room frame).
- LastMessagesCache.markDeleted(chatId, id): delete-for-me/everyone (single + bulk, ChatActivity) replace the cached slot with a minimal tombstone
  (fresh Message: id/messageId/sender/timestamp/status/type, text "", deleted=true) instead of removing it. The disk snapshot follows automatically.
- upsert() of a deleted Message now keeps the tombstone in place (was: removed).
- Tests updated/added in LastMessagesCacheTest. Existing installs: old disk snapshots simply lack the tombstone once; the first open after update
  reconciles from Room and re-seeds the cache with it, from then on the warm frame matches.
