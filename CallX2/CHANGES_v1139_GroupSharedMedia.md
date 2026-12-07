# v1139 — Group Info / Shared Media: deleted-media fix + perf

Bugs fixed
- Deleted media showed in grid: Firebase delete-for-everyone only writes deleted=true/text="" (mediaUrl stays); old queries never checked `deleted`. Now Room (deleted=1 tombstones, delete-for-me, view-once excluded) + Firebase `deleted` filter.
- "View all media" capped at 9 items (MediaThumbAdapter.getItemCount min(...,9)) -> cap is now a ctor arg (Info preview = 6, viewer = 300).
- Tapping a thumb opened a blank viewer: MediaViewerActivity reads "url"/"type", code sent "mediaUrl"/"mediaType". Now sends both. Files open via ACTION_VIEW.
- Files tab fetched last 100 msgs of any type then filtered -> now queries file/document/pdf directly.
- Album (multi_media) messages were missing; now expanded per child in Photos/Videos.
- Listener leaks: new addValueEventListener on every tab switch, removeEventListener on wrong ref, always-on Info listener + duplicate Photos query. Now: Room LiveData + ONE one-shot Firebase reconcile per tab, all removed in destroy().
- Viewer empty state never showed (parent container stayed gone).
- Cell size used parent.getMeasuredWidth()/3 (0 before layout) -> square cells via MediaThumbCanvasView.setSquare.

Perf
- Room-first lean indexed query (MessageDao.observeSharedMedia, LIMITed, rides chatId+type+timestamp index) -> instant paint, no network.
- Row->item conversion + album JSON parse off main thread; publish() skips no-op updates.
- ListAdapter + DiffUtil (was notifyDataSetChanged), item animator off, view cache.
- Thumb decode: density-aware (cell px) + RGB_565 + dontAnimate instead of override(480,853); request cancelled on recycle.
- Video cells show play badge, file cells show ext/name label.

Files: core MessageDao, SharedMediaRow(new), MediaThumbCanvasView; feature-chat GroupSharedMediaSource(new), SharedMediaItem(new), MediaThumbAdapter, GroupInfoActivity, GroupMediaViewerActivity, activity_group_info.xml
No Room schema change (no migration).

## v1140 additions
- GroupMediaOpener: tap opens MediaViewerActivity with the Telegram-style swipe gallery (ChatMediaGalleryBuilder window via GalleryIntentHolder), single-item fallback.
- Thumbs: images use a 360px Cloudinary webp variant when no thumbnailUrl; videos use a Cloudinary poster frame (so/jpg) -> no full-size decode, no blank video cells.
- Firebase reconcile throttle: skipped when Room already fills the grid and the group/tab was reconciled < 10 min ago (prefs `group_shared_media_reconcile`).
- Rules audit (firebase_rules_FINAL_v816.json): groupMessages/$groupId already has .indexOn type/timestamp/expiresAt/topicId/starred/status, and every group query in the app is covered -> no rules change needed for this feature, file not modified.

## v1141 — Group Info members list (Room + profile-cache first)
- Old: every open did N full `users/{uid}` reads and showed "Loading members…" until ALL N returned.
- Now: (1) instant paint from Room `group_members` (table/DAO existed but was unused); (2) live members snapshot paints immediately using GroupMemberProfiles (persisted, 6h-fresh, shared with chat screen) — no wait on the network; (3) only missing/stale uids are fetched (parallel), then ONE repaint; (4) resolved list is written through to Room (presence never cached).
- Rules: re-audited — `users/$uid` is `auth != null` read and `groups/$groupId` member read; no index/rule is needed for any query in this feature, so firebase_rules_FINAL_v816.json stays as-is.
