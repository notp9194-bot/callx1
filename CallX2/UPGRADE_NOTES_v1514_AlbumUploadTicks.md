# v1514 — Album upload tick performance

- No row refresh for progress of items behind "+N" (15 of 21 in a 21-item album).
- Unchanged percentages are skipped (video progress p/2 reported each value twice).
- Upload-state arrays are reused; setGroupUploadState() compares and writes in place.
- setGroupCellProgress() no longer marks the cached grid dirty (badges are drawn in the live overlay).

Not built or profiled.
