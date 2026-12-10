# v1372 — View Once: tap-to-open, send path, dead code (on top of v1371)

Tap-to-open (receiver)
- NEW `ViewOnceRamPrefetch`: RAM-only (no Glide memory cache, no disk cache) prefetch of un-opened received
  view-once images / first image of grouped messages, started when the row binds. Max 3 bitmaps, evicted
  LRU, released on viewer close, on opened/expired/revoked bind, and on ChatActivity.onDestroy.
  The dialog takes the ready bitmap -> first frame is instant; falls back to the old Glide load otherwise.
- Decode size = dialog size (75% screen width) instead of a fixed 720x720 (prefetch + dialog + pager share it).
- `openViewOnce`: runs `onOpened` directly on the main thread (was `mainHandler.post`, one extra loop pass).
- Activity-window FLAG_SECURE toggle (add on open / clear on close = 2 window relayouts) removed; the viewer
  dialog window already sets FLAG_SECURE itself before show(), and it is the only window that shows content.
- Dialog paddings converted from raw px (48,32,48,16 / 12) to dp (same look on xxhdpi, correct elsewhere).

Send
- Expiry timer: `Data.Builder` + `OneTimeWorkRequest` + `WorkManager.getInstance().enqueue` moved to
  `AppBgExecutor` (was on the main thread in the send-tap path).

Dead code removed
- `ViewOnceViewerActivity` (+ manifest entry, `activity_view_once_viewer.xml`)
- `item_view_once_bubble.xml`, `item_view_once_expired.xml`, `item_view_once_sent_waiting.xml`
- Adapter: `TYPE_VIEW_ONCE_*`, their pool/inflate branches, unreachable bind branch,
  `bindViewOnceSent / SentWaiting / Expired`.

Known (not changed): sender long-press -> revoke was only wired in the removed legacy bind; the canvas
path does not call `ViewOnceRevokeListener` (pre-existing, not a regression of this change).
