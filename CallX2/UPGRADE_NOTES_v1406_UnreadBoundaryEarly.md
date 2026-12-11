# v1406 — unread divider: boundary loaded first, window sized by unreadHint

1. Boundary first: `unreadBoundaryTs()` is resolved at the top of onCreate, before the Room cursor read / disk snapshot task
   (hint 0: synchronously, zero I/O; otherwise its own IO task in parallel). The warm-cache seed now calls the getter instead of
   reading the raw field (still -1 on a cold open), so the seed carries the same divider as the live pipeline: no divider
   insert + re-layout when the real Paging generation lands, and the open-time anchor no longer depends on a tail insert.
2. First Paging window sized by the hint: initialLoadSize = clamp(hint + 20, 45, 200) (was a fixed 45). Chats with a bigger
   unread block used to lose the divider/anchor silently (`divPos < 0`). Only the null-key open REFRESH honours initialLoadSize
   (MessageKeysetPagingSource), so later refreshes cost the same as before. Hint 0 / -1: unchanged (45).

Not done on purpose: using the hint as N / showing the "N new messages" chip when the divider is outside the window. The
counting scan already stops at the divider (O(unread block)), the hint can be stale (accuracy risk), and the chip is only
meaningful after scrolling up to the divider. Unread blocks beyond 200 rows still need "load until divider" (separate feature).

Verify: cold-open a chat with ~100 unread from the chat list (divider present, list anchored on it, no divider pop on the
second generation); chat with unread 0 (unchanged); open from a notification (hint -1, unchanged).
