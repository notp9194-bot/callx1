# v1451 - Quick forward: warm-up during the animation

- Tap on quick-forward now calls ContactsActivity.warmForForward() at tap START (canvas: new
  OnBubbleClickListener.onForwardTapStart(); legacy ForwardNeonView: before play()). The 1.6 s neon animation covers
  class load, Room users -> process cache and the group fetch, so the forward screen opens with everything cached.
- Group fetch is static + de-duplicated (in-flight guard + waiter list): one Firebase read serves both the warm-up and
  the screen. Cached per account with the existing 2 min TTL; not cached on error / account switch.
- ContactsActivity: skips the group refetch when the cache is fresh; shows cached groups even when the user cache is
  still empty; destroyed-activity guard on the group callback. Empty group list is now cached too (no repeat reads).
- Not changed: reduced-motion / TalkBack forward immediately (no warm-up needed).
Not built / not device tested.
