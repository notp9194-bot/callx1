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
