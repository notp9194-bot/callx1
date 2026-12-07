# v1122 — Group chat avatars under the bubble (seen-by / reactors / poll voters): chat-open path pass

Draw was already one blit per slot (v1121). What was left on every chat open: inflate-time allocation, an invalidate storm per bind,
a prefetch that warmed the wrong faces, and per-slot URL re-resolve. All four are gone.

## 1. Inflate: no per-view Paint/TextPaint/FontMetrics/Bitmap[] for strips
Every MessageBubbleCanvasView used to build, in its constructor, the seen-by strip's 3 Paint + TextPaint (+ getFontMetrics) + RectF + Bitmap[5],
and 2 more MiniAvatarStrips (each 3 Paint + TextPaint + metrics + RectF + Bitmap[5]) - also for every 1:1 and received bubble.
- `MiniAvatarStrip`: paints / chip TextPaint / metrics / dst rect are process-wide statics (draw is main-thread only; fill colour set before each use,
  rebuilt only if display density changes). `Bitmap[]` is lazy (first set()). A strip instance is now a few ints + a key.
- The seen-by strip's inline copy in MessageBubbleCanvasView is deleted; it uses MiniAvatarStrip (chip 10sp, grey placeholder, same geometry/ring as before).

## 2. Bind: one state change + one invalidate (was up to 6)
- `setSeenBy(key, count, overflow, Bitmap[] warm)`: hot/L2 hits are handed over in the same call -> one invalidate. `seenByMatches()` lets a re-bind of the
  same readers return before touching the cache at all.
- Cold path: `setSeenByAvatarBitmap` coalesces into ONE dirty-rect redraw per view per frame (lazy preallocated Runnable, `postOnAnimation`), so a photo
  fanning out to many rows / several slots arriving together no longer redraws per slot. Still key-guarded (recycled row can't get a wrong face).
- Adapter keeps a reusable `Bitmap[5]` scratch (cleared right after use - no bitmap retention).

## 3. Prefetch warms exactly what the strip draws
`runSenderAvatarPrefetch()` used the first 5 readBy keys in HashMap order; the strip shows the EARLIEST readers, minus those who moved down to the next own
row, 4 + "+N". It now uses the same `SeenByBound` as the bind (`seenByBoundFor()`), so the faces are warm before the first bind AND the memo is already filled
(the bind skips its up-to-80-row `peek()` scan and key building on open).

## 4. URL resolved once per memo
`SeenByBound` stores the resolved 24dp inline URL per slot. New `ChatAvatarBinder.inlineUrl / peekResolved / bindResolved` -> no per-slot
`urlSignature` (network bucket + displayMetrics) + memo lookup on every bind. Epoch bump (photo/readBy change) recomputes as before.

Not changed: the per-miss callback lambda (cold path only; the shared pipeline needs a callback object per waiter).
Reactions / poll-voter strips get 1 for free (shared paints, lazy bitmaps, same MiniAvatarStrip).

Files: canvas/MiniAvatarStrip.java, canvas/MessageBubbleCanvasView.java, MessagePagingAdapter.java, cache/ChatAvatarBinder.java.
Not compile-tested (no Android SDK/Gradle here) - brace/paren balance checked only; run a normal build.
