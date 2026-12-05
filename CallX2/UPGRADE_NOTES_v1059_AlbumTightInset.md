# v1059 — Album bubble tight inset
- Multi-media (album) bubble: left/right/top = 2dp (MEDIA_TIGHT_INSET_DP), gap between photos = 2dp (GAP_DP), captionless bottom = 2dp, time/tick stays as pill overlay on image (same as single media).
- Captioned album: grid 2dp frame; caption + footer keep normal 12dp hPad.
- Files: MessageBubbleCanvasView.java (onMeasureInner group branch + layout), MediaGroupRenderer.java (caption/footer x).

## v1059 perf (album)
- MEDIA_GRID_BITMAP_CACHE: heap/64 -> heap/20 (albums survive scroll-back).
- Sent albums: cells decode from item "localPath" (plain file path / file://) instead of remote thumb (localItemFile()).
- preloadAlbumAt(): local cells (received-downloaded + sent-local) are pre-decoded off-thread into MEDIA_GRID_BITMAP_CACHE with the exact key bind() reads; sent albums are no longer skipped.
- Per-cell border draw left as is: it is already baked inside the cached RenderNode, no per-frame cost.

## v1059 album footer strip
- Captionless album: time/tick now in the same live 22dp strip BELOW the grid as single media (hasFooterStrip() covers album; MediaRenderer.drawFooterStrip() anchors to groupContentRect for albums). Overlay pill removed (mediaPillRect stays empty).
- Same optimizations as single media: strip is drawn only in the live overlay layer (never baked in the cached node); tick/expiry change = dirty-rect of strip only (computeLiveFooterRect); identical album rebind with only read/delivered change -> setDeliveryStatus() (no re-record, no rebind); upload-pending clock invalidates grid+strip rect only.
- Captioned album unchanged (caption footer, live anchor).

## v1059 ultra perf (album)
- setMediaGroupBitmap(): per-cell RenderNode re-records coalesced into ONE per frame (postOnAnimation) when the fast swap path is eligible.
- preDecodeGridCell(): single pre-decode path (IO warm + look-ahead), sent albums now warmed too (localItemFile); dedupes vs bind-time decode and recycles the loser.
- BubbleBitmapPipeline PRELOAD_EXEC: queue 16 -> 48, 2 background threads on >=6 cores.
- MEDIA_GRID_BITMAP_CACHE: ComponentCallbacks2 trim (RUNNING_LOW -> half, BACKGROUND+/low memory -> evictAll).
