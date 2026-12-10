# v1321 – Album cell: crop-to-cell decode + shape-aware CDN size

Problem: album (multi_media) cells decoded CENTER_OUTSIDE without a crop, so a tall screenshot in a ~180dp cell
kept ~45% extra pixels (memory + GPU upload). CDN size ignored the photo's shape, so a screenshot in a square
cell (or a wide photo in a portrait cell) ended up short on the cropped axis -> stretched/soft.

Changes
- BubbleBitmapPipeline: new decodeCoverBlocking()/decodeFileCover(). API 28+: one ImageDecoder pass
  (setTargetSize + setCrop, EXIF handled, HARDWARE bitmap of exactly the cell px). Older API / failure:
  classic decode + software center-crop.
- MessagePagingAdapter: album bind, look-ahead preload and local pre-decode all use the same cover decode;
  remote Glide loads (bind, preload, tap-to-download) add centerCrop() -> identical cache keys, so preload hits.
- albumThumbSide()/albumDerivedThumbUrl() now take the photo aspect: long side = what covers BOTH cell axes
  (+15% headroom), buckets 240/360/480/720/960/1280. Unknown aspect keeps the old square behaviour.

Trade-off: tall/wide photos in a mismatching cell download a larger CDN variant (sharper, a bit more data).

## Part 2 – same version
- Remote (not yet downloaded) album cells: Glide now only DOWNLOADS the thumb (downloadOnly, disk cache); our own
  cover decode makes the exact-cell owned bitmap and stores it in MEDIA_GRID_BITMAP_CACHE, exactly like local cells.
  Scroll-back rebinds are sync pool hits (Glide HARDWARE results were never poolable). Per-cell VH.CellFileTarget is
  cancelled on recycle. Decode failure falls back to the old Glide bitmap load (centerCrop). content:// / file:// thumbs
  (just-sent album) keep the Glide path.
- Look-ahead preload (preloadAlbumAt) uses the same download + preDecodeGridCell -> same key bind() reads.
- Cells with min side < 128px (3x3 grid) decode with the software allocator (mutable -> inBitmap reuse pool).
- Sent album cell with no local file/thumb: derived CDN thumb instead of the raw full-res url.

## Part 3 – sent album = local first (like received/downloaded)
- ChatMediaController + GroupChatActivity: after an album IMAGE uploads, the compressed copy is no longer just deleted /
  leaked. It is seeded into MediaCache under the uploaded url (MediaCache.put, same as single image / voice / video /
  file), the temp file is deleted after the copy, and only then the cell flips to "done" (so the first rebind already
  finds the local file). A content:// original is never copied.
- MessagePagingAdapter.sentCellFile(): bind, look-ahead preload and warmAlbumBind use getCachedFileFast(url) first,
  then the old file-path localPath, else the remote thumb. A MediaCache miss is remembered 10 s (no disk stat per bind
  for old sent albums).
- Result: sent albums show the phone's copy (exact-cell cover decode, sync pool hit) with no network and no content://
  permission risk; if the file is gone it falls back to the remote thumb by itself.
- Storage cost: one compressed copy per sent album image (inside MediaCache, subject to its normal eviction).

## Part 4 – received album
- Auto-download: pending image cells of a FRESH (<10 min) received album download without a tap when
  MediaAutoDownloadPolicy.shouldAutoDownload(ctx, "image") allows (same policy as a single image). Shared max-3
  MediaDownloadQueue, once per url per process (ALBUM_AUTO_TRIED); a failed cell stays manual. Policy "never" /
  mobile data / old history: manual pill exactly as before.
- downloadGroupCell(): after a download the cell uses the owned cover decode and stores it in MEDIA_GRID_BITMAP_CACHE
  under the key bind() reads (path@WxH) -> instant show + sync pool hit on every rebind (was an unpoolable Glide bitmap).
  Glide centerCrop stays as the decode-failure fallback.
