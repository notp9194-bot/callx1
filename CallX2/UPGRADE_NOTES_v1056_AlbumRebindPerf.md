# v1056 — Album rebind perf (builds on v1055 AlbumHybridLayout)

1. `MessageBubbleCanvasView.bindMediaGroup()` — identical-rebind early return (same pattern as text v829 / view-once v871).
   Signature: cell content (`GridItem.sameContent`), caption, time, sent/read/delivered, theme epoch, text colour, not dirty.
   Keeps decoded cell bitmaps, shaders and gate state; no `invalidate()` -> cached RenderNode is not re-recorded.
   Non-identical binds now clear the bitmap / pending / downloading / failed / progress arrays in place (no 5 allocations).
2. `MessagePagingAdapter` — `GridItem` list + per-cell decode px memoized on `Message.cachedGroupBind`
   (key: `mediaItems` identity + size + density). Sent groups share one read-only all-false pending array.
3. Adapter skips the whole per-cell load/cache-probe/gate loop when the bind was identical, every thumbnail cell
   already has a bitmap and no download gate is armed. Partial / gated albums take the old full path unchanged.
4. `setGroupDownloadGate()` — no-op when the same gate is re-armed with identical pending cells.
5. `MediaGroupRenderer` — play triangle path built once (translate per cell); "+N" label string cached.

Not done (needs model/backend): per-cell thumbHash / dominantColor placeholder at send time.

## v1057 additions
6. Album memo also kept in a static `LruCache<messageId, GroupBindCache>` (48). A paging reload creates fresh `Message`
   objects with a freshly parsed `mediaItems` list (identity miss); the entry is re-adopted when every visible cell
   still matches by content (`gridCellMatches`), so GridItems + px are not rebuilt.
7. Album look-ahead: `ChatMediaPreloader.attach(..., PositionHook)` + `MessagePagingAdapter.preloadAlbumAt()` (ChatActivity
   and GroupChatActivity). Received, not-yet-local cells are preloaded with the exact request bind() issues
   (same thumb url, THUMB_RGB565, layout-derived override px). Videos without thumb are never preloaded.
8. `computeGroupUploadStates` already returns null without allocating unless the row is uploading/failed -> no change needed.
Still open (needs send-side/model change): per-cell thumbHash/dominantColor placeholder.

## v1058 — chat-open path
9. `MediaCache.getCached()` hot path: memoized cache dir (`sDirMemo`), memoized `md5(url)+ext` (`NAME_MEMO`), hex-table md5,
   ONE stat (`length() > 0`). `cacheDir()` lost its 4 `Log.d` string concats and the canWrite/isDirectory chatter.
   Writers still go through `cacheFileFor()` -> `cacheDir()` (creates + verifies the dir). Benefits every media type.
10. `warmMediaBindCaches()` now handles `multi_media` (`warmAlbumBind`, IO thread): builds the GridItem/px/key memo, stats each
   received image cell (memo hit at bind) and pre-decodes up to `sWarmGridBudget` (12, low-RAM 6) cells into
   `MEDIA_GRID_BITMAP_CACHE` with the exact key + px the bind path uses -> first bind is a pool hit.
11. `GroupBindCache.sfx[]` holds the "@WxH" key suffix per cell; bind path builds pool keys with one concat (was 3) and
   computes the remote key once instead of twice.
