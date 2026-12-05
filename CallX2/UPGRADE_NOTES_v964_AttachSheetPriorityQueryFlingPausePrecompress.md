# v964 — Attach sheet: priority query thread, grouped folder scan, fling Glide pause, pre-compress on select

1. **Priority query thread** (`AttachMediaExecutors`): first page (open + prewarm) and the "Recents ▾" folder load run on their own FOREGROUND-priority thread. Prewarm folder scan, paging cascade and `warmFolders` stay on the surface's background executor, so they can no longer queue in front of the first page. `RecentMediaCache.warm` split into `warmFirstPage` / `warmFolders`.
2. **Folder scan via GROUP BY** (`RecentMediaLoader.scanTableFast`): one row per bucket (COUNT + newest cover) instead of walking every row. Pre-Q = selection GROUP BY hack, API 30+ = `QUERY_ARG_SQL_GROUP_BY`. API 29 or ANY failure falls back to the old full scan (same result, slower). Please test on a Samsung/Xiaomi/Oppo device once.
3. **Glide pause on fast fling** (binder): `pauseRequests()` when a fling moves >= cell/3 px per frame, `resumeRequests()` when it slows, is touched, stops, or the grid detaches (never left paused).
4. **Pre-compress on select** (`ImageCompressor.precompress/discardPrecompressed`, `Config.precompress(true)` for chat + group): images are compressed on a low-priority thread as soon as they are picked, keyed by (uri, HD tier). `compressSync()` takes the finished/in-flight result, otherwise compresses as before. Deselect / HD flip / edit discards; entries expire after 5 min, max 8. Videos are not pre-compressed.
5. **All folders in "Recents ▾"**: besides Camera/Videos/Screenshots/Downloads/WhatsApp, every other real bucket (Pictures, Instagram, Telegram, ...) is now listed, biggest first (max 40).
6. **Folder tiles**: capped at 25 extra folders, cover decoded at 240px (was 720). Filter is now case-insensitive (`LOWER(bucket) = ?`) so merged "Pictures"/"pictures" tiles match all their rows.
7. **Sort by DATE_ADDED on all API levels** (`USE_TAKEN=false`): app-saved/downloaded images with NULL/0/wrong-unit DATE_TAKEN no longer sink to the end of the grid.
8. **Pre-compress**: discarded when the sheet is dismissed without Send; HD toggle re-sync debounced 300 ms.
9. **Glide fling pause** threshold raised to cell/2 px per frame (resume below 1/3 of that).
10. **Empty folder** shows "No photos or videos in this folder" (`attach_empty_folder`).
11. **Status sheet** now uses `AttachSheetPrewarmPool` (prewarmed after first frame, released in onDestroy).
12. Removed unused `item_attach_grid_media.xml`.
13. **MediaStore thumbnails (Q+)**: grid cells, RecyclerViewPreloader and the prewarm pool load `RecentMediaThumb` via `RecentMediaThumbLoader` (`ContentResolver.loadThumbnail`, registered in `CallxGlideModule`), with the plain uri load as `error()` fallback. Big win for video cells (no frame extraction). All three call sites share `RecentMediaGridAdapter.thumbRequest()` so Glide cache keys match.
14. **Image width/height from MediaStore** (`Item.width/height`, retried without the columns if a provider rejects them) -> `decodeLocalImageBounds()` no longer opens/decodes the file on the send tap.
15. **Cascade target 600 -> 240** items (rest loads on scroll).
16. **Baseline profile** rules for the new classes + `ImageCompressor`.
(Not done on purpose: RecycledViewPool prefill — the cell is already a cheap canvas-drawn `MediaCellView`, nothing worth pre-building.)
17. **Cold-start disk snapshot** (`RecentMediaDiskCache`): first page (60 items) + folder list saved in `cacheDir/attach_recents_*.bin` (atomic tmp+rename, skipped when unchanged). After process death `RecentMediaCache` seeds from it as a STALE entry (version 0), so the sheet paints with no MediaStore query and the normal revalidate replaces it. Read once per process, off-main in the prewarm path; any read failure = no snapshot.
(Not done on purpose: #7 dialog reuse — `AttachSheetPrewarmPool` already builds the BottomSheetDialog + view ahead of the tap, so the per-open Window cost is already paid off-path. #8 cell flatten — `MediaCellView` is already a single canvas-drawn view.)
18. **Open-settle deferral**: folder scan + paging cascade start only after the open animation (`OPEN_SETTLE_MS` = 320 ms from bind) — first ~300 ms carry only first-page paint.
19. **Preview warm**: finger resting ~120 ms on a photo pre-decodes the screen-size preview (`RecentMediaGridAdapter.previewRequest`, shared with the preview dialog = same Glide key); cancelled on lift/move, touch never consumed.
20. **Low-end guard** (`RecentMediaCache.lowEnd`: isLowRamDevice or memoryClass <= 128): cascade 240 -> 120, RecyclerViewPreloader 12 -> 6, prewarm preload 24 -> 12, view cache 16 -> 8, pool 32 -> 16.
(Not done on purpose: async DiffUtil — O(N+D) on <=240 items is sub-ms and an async apply races with append(); HARDWARE bitmaps — Glide centerCrop on the loadThumbnail bitmap can't transform a hardware bitmap, and it conflicts with RGB_565; 512px loadThumbnail — 3.5x memory per cell for no decode gain; video pre-transcode on select — heavy + risky, send path unchanged; separate grid memory bucket — Glide LRU already evicts, a 2nd cache doubles RAM.)

## v967 — Chats tab cold open
1. `ChatSnapshotCache`: binary file (`filesDir/chat_list_snapshot_v2.bin`, atomic write, skipped when unchanged) + in-memory list instead of SharedPreferences JSON parsed on main. Legacy prefs JSON is read once (migration) then removed. File stores the owner uid; another account's snapshot is ignored. `clearSnapshotAsync` clears memory at once.
2. `ChatSnapshotCache.prewarm()` (CallxApp "chats-class-preload" thread): parses snapshot into memory, runs `ChatListTextPrecompute` for it, warms top 10 avatars with the same Glide request shape as `preloadAvatarsForPage` (thermal-guarded).
3. `ChatsFragment`: low-end (isLowRamDevice / memoryClass < 128) -> view cache 20 -> 10, initial prefetch 8 -> 4.
Not done: per-row typing listener -> single listener (needs the `typing/` data layout decision).

## v968 — Chats tab: single typing listener + RTDB indexes (needs firebase_rules_FINAL_v793_ChatsPerf.json deployed)
1. **typingInbox**: 1:1 typing in the chat list is ONE `ChildEventListener` on `typingInbox/{myUid}` (was one `typing/{chatId}/{uid}` listener per visible/cached row). `ChatPresenceController.setOurTypingStatus` now also writes `typingInbox/{partnerUid}/{myUid}` (+ onDisconnect remove). The legacy `typing/` node is still written (chat screen, older app versions). Group typing is unchanged (per-row).
   - Mixed versions: an OLD partner app does not write typingInbox, so its typing is not shown in the NEW client's chat list (chat screen still works). Deploy rules first, then the app.
2. **Rules**: `typingInbox` (read = receiver only, write = sender only, boolean), `contacts/$ownerUid` `.indexOn lastMessageAt` (ChatsFragment queries `orderByChild("lastMessageAt").limitToLast/endAt` — without the index Firebase downloads the whole contacts node and sorts on the client), `calls/$uid` `.indexOn partnerUid` (call-history lookup `orderByChild("partnerUid").equalTo`).

## v969 — Chats tab: slim Room first page + bigger snapshot
1. `ChatDao.getChatListRowsSync(limit)` + `ChatListRow` POJO: first-page read selects only the 13 columns a row needs (not `SELECT *` over ~24). Same rows/order as `getChatsPagedSync`. `ChatsFragment.loadFromRoom` uses it via `rowToUser`. No schema change (POJO, not an entity).
2. `ChatSnapshotCache.SNAPSHOT_SIZE` 15 -> 30 (first-paint list covers more than one screen + quick scroll; text precompute covers all 30).
Already in place (no change): 120 ms delta debounce (`CONTACTS_DEBOUNCE_MS`) = burst coalescing. Rules unchanged: firebase_rules_FINAL_v793_ChatsPerf.json is still current.

## v970 — RTDB indexes for chat queries (firebase_rules_FINAL_v794_IndexesChat.json) + baseline rules
Unindexed `orderByChild` queries make RTDB download the whole node and filter on the client. Added `.indexOn`:
- `messages/$chatId` and `chats/$chatId/messages`: + `expiresAt` (ChatActivity.deleteExpiredFromFirebase, runs on chat open), `starred` (StarredMessagesActivity).
- `groupMessages/$groupId`: + `expiresAt`, `starred`, `topicId` (GroupChatActivity expiry sweep, StarredMessages, GroupTopicChatActivity).
- `users`: + `callxId` (AuthActivity.checkMobileAvailable).
Other unindexed queries were found (YouTube*, X*, Reel*, Channel*, notifications `type`...) but their DB paths were not verified against these rules, so they are NOT touched here.
baseline-prof.txt: ChatSnapshotCache, ChatListRow, ChatDao_Impl.getChatListRowsSync (hand-written; regenerate with macrobenchmark).
Checked, nothing to do: per-field `getChangePayload` bitmask (already there), avatar bitmap pooling/HARDWARE guard (already there). Not done: manual field extraction instead of `getValue(User.class)` — already off-main, Firebase caches the reflection mapper, gain small vs regression risk.
