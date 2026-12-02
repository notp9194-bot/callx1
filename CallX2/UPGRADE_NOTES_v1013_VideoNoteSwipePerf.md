# v1013 - Video note swipe-up camera perf (items 1-3)

1. Camera cold-start: `VideoNoteRecorder` keeps one pre-built kit (Preview + Recorder + VideoCapture),
   built off-thread in `VideoNoteOverlay.prewarm()`. `bind()` takes it, so swipe only does `bindToLifecycle`.
   Kit is single-use; a new one is built in the background after `release()`. Flip / no-kit falls back to the old path.
2. Trim filmstrip: new `loadThumbnails(..., maxThumbs, scaledDecode)` overload. Video note uses 6 frames and
   `getScaledFrameAtTime` (API 27+; downscale fallback below). Reels/other callers keep the old 14-frame behaviour.
3. Receiver first play: `UnifiedVideoCacheManager.preloadBytes()` (new) - note bubbles bind -> prefetch first 300KB
   into the CHAT cache (same URL key the player overlay streams from). Only for received notes with http URL and no local file.
