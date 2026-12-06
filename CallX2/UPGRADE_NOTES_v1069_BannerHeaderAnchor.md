# v1069 — Watching banner anchored to the real header bottom

- WatchingBannerCanvasView finds ll_floating_top_stack (header + pinned/offline/search/scheduled banners) and keeps its avatars
  8dp below that stack's actual bottom using setTranslationY() (no layout pass). Replaces the hard-coded 78dp margin that
  ignored stacked banners / header height changes. Follows the stack through a layout listener; works in ChatActivity + GroupChatActivity.
- tv_sticky_date_header (scroll date chip) is moved below the banner while the banner is visible (was overlapping at 76/78dp),
  and sits 8dp under the header otherwise.
- Typing / live-typing / recording strips stay bottom-left above the input bar (unchanged).
- Not run on device (no Android SDK in sandbox).
