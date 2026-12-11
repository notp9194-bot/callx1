# v1382 — Capture -> editor hop (on top of v1381)
1. MediaEditPreloadCache.preDecodePreview(): the editor's first preview bitmap (1080, mutable - identical to MediaEditActivity.decodeSampledBitmap) is decoded
   off-main at capture time; MediaEditActivity.loadImageWithFilter() takes it (waits <=1.5 s on its own bg thread if still running, else decodes as before).
   One-shot, 30 s TTL, photos only (video unchanged).
2. MediaEditPreloadCache.preloadHero(): screen-size Glide preload with the SAME override+fitCenter as the hero in ChatMediaController (key match independent of view size).
3. MediaEditActivity: the 9 filter-strip rows are inflated on idle after the first frame (ensureFilterPanelBuilt()), forced in openFilterPanel(); current item highlight re-applied.
Memory: +~8 MB transient (pre-decoded bitmap) + hero-size Glide entry while the editor opens.
NOT done: FrontPhotoMirror, lazy VideoCapture bind (both need measuring).
