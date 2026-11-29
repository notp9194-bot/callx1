# v963 — Attach sheet: full media list + caption bar in the collapsed state

Files: `feature-chat/.../controllers/AttachSheetRecentMediaBinder.java` (shared by 1:1 `ChatMediaController` and `GroupChatActivity`).

## 1. Caption / send box missing unless the sheet was expanded (BUG)
The floating selection bar (caption capsule + send) lived INSIDE the sheet and was lifted to the visible edge with
`translationY` (`Layouter.pinBar`). That depends on the sheet's laid-out geometry and did not show it in the collapsed
(peek) state — it only appeared once the sheet was expanded.
Fix: `Layouter.hostBarInWindow()` re-parents the bar once (after the dialog is attached) into the dialog's own
full-window FrameLayout, above the sheet, `gravity=bottom` with the nav-bar/keyboard inset as margin. The bar is now
always on screen — collapsed, dragging, expanded. `pinBar()` becomes a no-op once hosted (and remains as the fallback if
the Material dialog structure is ever different). Width matches the sheet (tablet safe). No other behaviour changed
(preview strip still only when expanded, caption tap still expands the sheet for the keyboard).

## 2. Sheet showed only a part of the media the Gallery picker shows
Paging lived only in a scroll listener, started just 2 rows from the end, and a single failed page query left
`loadingMore` stuck on (grid froze at its last page). Now:
- Next pages load in the background right after the first page (cascade up to `PREFETCH_TARGET` = 600 items), then
  continue while scrolling, starting `PAGE_AHEAD_ROWS` = 6 rows before the end. Page size 60 -> 120.
- A failed page query no longer freezes paging (retry on next scroll); first-page failure no longer crashes.
- `pageGen` drops results of a stale request (folder switch / permission re-grant) so nothing is appended to the wrong grid.

## What the app can NOT list (same for every app)
- Android 14+ "Selected photos only" permission: MediaStore returns only the photos the user selected. The existing banner
  ("Showing only the photos you allowed · Tap to select more") re-opens the system dialog — choose "Allow all".
- Cloud-only items (Google Photos backup not on the device) appear in the system Gallery/Photo Picker but are not in
  MediaStore. The "See more" row and the Gallery chip still open the system picker for those.

Not build-tested (no Gradle/SDK); brace check + diff review only.
Verify: open attach sheet, pick 1 image while collapsed -> caption box appears immediately above the nav bar; drag up/down,
open keyboard via caption, deselect (box fades), group chat same; scroll Recents to the very end (all device photos/videos
reachable), switch folder mid-scroll (no mixed items).
