# v1158 - Tab switch / badge perf, round 2

Not built or device-tested. Build once in Android Studio.

## Changes (MainActivity.java only)
1. **Calls badge query bounded.** `calls/{uid}` listener is now `orderByChild("timestamp").startAt(lastSeen+1).limitToLast(100)`
   instead of the whole node. Needs `.indexOn: timestamp` on calls/$uid (already in firebase_rules_FINAL_v819.json).
2. **Reel notifications badge bounded.** Listener is `orderByChild("timestamp").limitToLast(100)`. Not `equalTo(false)` on purpose:
   new rows usually have no `read` field, so that query would miss them. `timestamp` is already indexed.
3. **Tabs stay cached.** Inner RecyclerView of the ViewPager2 gets `setItemViewCacheSize(3)`. Pages are still created lazily
   (Reels is not built at startup), but once created they are no longer destroyed after two other tabs are visited.
4. **Header hide = INVISIBLE, not GONE.** Header is an overlay, so hiding it no longer triggers a CoordinatorLayout relayout.
5. **Status card prewarm deduped.** Per-contact status snapshot fires on every view/reply change; `prewarmStatusCard` now runs only
   when that contact's newest status id/timestamp changed.

## Not changed
- Reels edge-to-edge always-on (needs per-tab inset handling, needs a device).
- `unreadCounts/{uid}` node (needs Cloud Function + rules).
- Status/Calls root view pooling (needs device testing).

## Check on device
- Chats -> Reels -> Status -> Calls -> Chats: Chats returns instantly with scroll position kept.
- Reels: video pauses when you leave and resumes on return (onTabPaused/onTabResumed). Watch memory after visiting Reels.
- Calls badge: missed call shows badge; opening Calls clears it; stays cleared.
- Reels badge still counts unread notifications; header still hides/shows correctly.
