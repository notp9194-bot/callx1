# v987 - Poll bubble ultra perf (#1, #6, #5)

Files: `MessageBubbleCanvasView.java`, `PollRenderer.java` (poll only).

## #1 Option layouts cache
- onMeasure miss path now builds via shared static `buildPollOptionLayout()` (own TextPaint) and **puts into `sPollOptionLayoutCache`** (put was missing; only precompute stored).
- `pollOptionLayouts` array reused; per-instance cache keys rebuilt only when option text/width changes.
- "100%" width computed once in init (`pollPctMaxTextW`), not per measure.

## #6 Voter avatars live
- `setPollVoterBitmap` -> `invalidateOverlay()` only (no card re-record).
- PollRenderer calls `layoutPollVoters()` (geometry/hit rect only); avatars drawn in `drawDynamicOverlayLayer` via `drawPollVotersLive()`.

## #5 Record path
- AA `Path` clip replaced by `clipRect` + `drawRoundRect` (same shape; straight right edge of fill snaps to whole pixel).
- save/restore around text replaced by translate/-translate; fill keeps one save/restore.
- `POLL_PCT_STRINGS[0..100]` (no per-record String alloc); chip width cached per string; poll FontMetrics resolved once in init.

Not built/profiled here (no Android toolchain in this session). Please build + check poll with 0%, partial, 100% fill, and group poll avatars.
