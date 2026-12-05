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

# v977 - DELETE FOR ME rewritten (hidden, not a tombstone) + fastest path
Problems found:
1. "Delete for me" called softDelete(): the bubble turned into "You deleted this message" / "This message was deleted" - the delete-for-EVERYONE look
   (for a received message it even claimed the SENDER deleted it). Delete-for-me must make the bubble disappear.
2. Firebase replays every message on chat open and ChatActivity.flushPendingRoomWrites upserted EVERY replay into LastMessagesCache + the disk
   snapshot -> the warm frame re-showed a message the user had deleted, then the Room generation removed it again (appear/vanish on every open).
3. The disk snapshot was only rewritten on the next flush, so after a process restart the warm frame could repaint the deleted message.
Fix:
- MessageDao.hideForMe()/hideForMeAll(ids): ONE UPDATE (=1 Paging invalidation) wipes content + starred/pinned and marks viewOnceState='hidden_me', deleted=1
  (so chat-list/gallery/etc. keep treating it as gone). No schema change / no Room migration (sentinel in an existing nullable column).
- All message-list queries (getMessages, PagingSource, Paged, LastMessagesAsc, keyset Latest/Before/After/From, Since, Export, getLastMessage) exclude
  hidden rows -> a hidden message is never loaded, mapped, bound, measured or drawn (cheaper than even the v972-v976 tombstone fast path).
- MessageMergePolicy: a hidden row is final - Firebase/cache replays are ignored (no REPLACE, no invalidation). Applies also to hiding an
  already-deleted-for-everyone tombstone.
- LastMessagesCache: per-chat hidden-id registry (markHidden / setHiddenIds / isHidden); upsert() refuses hidden ids; primed from Room in the same
  background seed tasks (ChatActivity x2). ChatActivity.hideMessagesForMe() = markHidden + disk-snapshot refresh + hideForMeAll; delete-for-everyone
  also refreshes the disk snapshot (persistWarmCacheAfterDelete).
- Single + multi-select "Delete for me" use it. Delete for everyone is unchanged (tombstone, markDeleted).
- Tests: MessageMergePolicyTest.hiddenForMe_replay_isNeverResurrected, LastMessagesCacheTest.markHidden_*.
Note: messages deleted-for-me BEFORE this update were stored as normal tombstones and stay tombstones. Delete-for-me is local to this device
(same as before; no server-side per-user hidden list).

# v978 - leak/accuracy pass on deleted + delete-for-me rows (MessageDao only, SQL-only, no schema change)
Found by auditing every messages query that did NOT filter deleted/hidden rows:
- getRankAsc / countMessagesAfterTimestamp (jump-to-message position, new-below counts): now exclude delete-for-me rows, so positions match the list.
- getChatMediaRows / getChatMediaFreshness (shared-media gallery): now exclude deleted rows. Before, a photo deleted (for me OR for everyone) could still show in
  the gallery through mediaLocalPath.
- getStarredMessages / sync / per-chat starred lists: exclude deleted rows (starred tombstones showed up as empty entries).
- getMessageCount deliberately unchanged (used by retention/trim). Pending/failed retry queries unchanged.
Deleted bubble hot path (prewarmed layout, shared RenderNode, no-op rebind, no Room replay) is now at its floor; remaining cost is the unavoidable one
bind + one measure + first-draw record per visible bubble per chat open.

# v979 - AUDIO (voice note) bubble: bind/draw/alloc optimization
Found (per chat open / rebind / draw):
1. bindAudio had NO identical-rebind fast path -> full field reset + paints + sharedBubbleDrawable + requestLayout + unconditional invalidate()
   (= discard RenderNode + re-record) on every rebind. Now: no-op when idle, same seed/time/sent/read/delivered and theme+accent colours unchanged
   (playing/seeking bubbles keep the full path; every bind*() resets isAudio so isAudio==true means the last bind was this audio bubble).
2. Per-draw / per-bind String garbage: getOrBuildAudioWaveformMask built `seed_n_w_h` on EVERY drawRow (incl. each playback tick) and
   generateAudioLevels built `seed_28` per bind. Now AudioRenderer keeps a last-mask memo (seed,w,h -> Bitmap; zero alloc, zero lock) and the levels
   key is the seed itself.
3. First voice note per process built its waveform mask synchronously in the first draw (precompute waited for a real audio layout to seed the size).
   Waveform px size is now seeded at class load from the same formula onMeasure/layout use -> precomputeAudioWaveformBitmapsIfPossible works from the
   first message mapped off-thread.
4. Play-triangle Path rebuilt on every re-record -> built once per layout pass.
5. MessagePagingAdapter audio branch ran, for EVERY bind of a not-yet-downloaded voice note: a MAIN-THREAD cache file stat (MediaCache.getCached),
   a task on the ratchet-serial E2eeDecryptExecutor (key decrypt) and MediaStreamCache.preloadPartial. Now once per URL per MediaCache generation
   (AUDIO_WARM_DONE); retried automatically if the holder was recycled before the async key came back. Tap-to-play unaffected.

# v980 - AUDIO playback tick path (every 250 ms while a voice note plays)
- MessagePagingAdapter.seekUpdater: String.format("%d:%02d") (Formatter + garbage) ran every tick; the label changes once per second -> formatted once per second.
- MessageBubbleCanvasView.setAudioElapsedText: invalidated the row every tick even when the text was unchanged (4x/s instead of 1x/s) -> equality guard.
- MessageBubbleCanvasView.setAudioProgress: a long voice note advances well under 1 px per tick; row redraw is now skipped unless the played width in whole
  pixels changed (pixel-identical output). audioPlayedPx reset on bindAudio / resetAudioPlayback / non-playing updates.

# v981 - AUDIO scrub + start-of-playback
- onAudioSeek fired player.seekTo() + getDuration() on EVERY MOVE event while scrubbing the waveform (60-120 Hz binder/JNI + decoder flush -> stutter).
  Now MessagePagingAdapter.seekPlayerThrottled(): at most one seek / 80 ms + a guaranteed trailing seek to the last finger position; duration cached at
  prepare time (playingDurationMs, reset per clip).
- While the finger scrubs, the 250 ms playback tick overwrote the progress with the player's not-yet-seeked position (fill jittered back/forth).
  MessageBubbleCanvasView: the finger owns audioProgress for 450 ms after each scrub event (audioScrubUntilMs; reset on bind/reset).
- onPrepared always built PlaybackParams and called setPlaybackParams() with speed 1.0 right after resetting the speed to 1.0 (no-op alloc + JNI + possible
  audio-track reconfigure on every play) -> only applied for a non-default speed.
