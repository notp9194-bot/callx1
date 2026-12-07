# v1123 — Group chat avatars under the bubble: bind-time / realtime polish

v1122 removed the inflate + draw + invalidate cost. This pass removes the repeated recompute and notify churn.

## 1. Narrower seen-by epoch bumps (MessagePagingAdapter)
`bumpSeenByEpoch()` ran on EVERY range changed/inserted/removed/moved, throwing away every memoized strip (so every scroll-back re-ran
the next-own-row scan + readBy iteration + key build) even when a received row changed.
- changed (no payload) / inserted: bump only if the range holds an own row, an unloaded (null) row, or is > 64 rows (`rangeMayAffectSeenBy`).
- changed with payload: Integer flags (status/reactions/poll/edited/text/media-ready), `group_sender`, `search` never touch readBy or the photo map -> NO bump.
  `read_by` and any unknown payload still bump (safety net). readBy changes keep bumping in their own paths
  (applyRealtimeUpdate / notifyReadByChanged / onMemberPhotosChanged), unchanged.
- removed / moved: still bump (a removed row can't be inspected any more).

## 3. selectSeenByReaders: one pass, one allocation
Was: pass 1 counts readers, pass 2 selects the earliest K, plus two exact-size arrays (uids[], ts[]) per compute.
Now: one pass over readBy into reusable scratch arrays (K earliest by timestamp + running total), one exact-size `String[]` at the end;
scratch is nulled after use. Same selection rule (<=5 -> all; more -> 4 earliest + "+N").

## 4. Member-photo arrivals coalesced (MessagePagingAdapter)
`onMemberPhotosChanged` rescanned the window and fired notifyItemChanged for every visible reactor/voter/own row on EVERY call, and on open
the member photos trickle in profile by profile. The epoch bumps + avatar prefetch stay immediate (a bind in between reads the fresh map),
but the scan + notify fan-out is now queued once per frame (`postOnAnimation`) over the UNION of changed uids (`pendingPhotoUids`).
Never notifies mid-layout (re-queues), cleared on detach.

## 5. Seen-by strip as one RenderNode (MessageBubbleCanvasView, API 29+)
The strip is drawn in the dynamic overlay, so it re-recorded up to 11 ops (5 bitmap blits/placeholders, 5 rings, chip) every time that view's overlay
redrew for another reason (footer tick, voice progress, upload state). After the strip has been drawn twice unchanged it is recorded once into a tiny
RenderNode and replayed with one `drawRenderNode`. Re-recorded only when its state (readers / bitmaps / clear / recycle) or rect changes;
exact sub-pixel placement preserved; first draw after any change stays direct (no recording cost for one-shot draws); software canvas / API < 29 keep the direct path.

## Not done, on purpose
- (2) "single backward pass for the next-own-row scan": re-measured - each own row scans only the gap up to the NEXT own row, so the total is O(rows) once,
  and only visible rows recompute. A global backward pass would cost more than it saves. Item 1 already removes the repeated recompute.
- (6) a dedicated 18dp avatar tier: would split the L2/L3 entries shared with the 24dp sender / reactor / voter avatars for a 1.33x GPU downscale. Net loss.

Files: MessagePagingAdapter.java, canvas/MessageBubbleCanvasView.java.
Not compile-tested (no Android SDK/Gradle here) - brace/paren balance checked only; run a normal build.
