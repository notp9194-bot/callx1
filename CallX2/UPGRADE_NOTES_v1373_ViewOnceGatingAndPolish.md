# v1373 — View Once: prefetch gating + remaining polish (on top of v1372)

Prefetch (ViewOnceRamPrefetch)
- Runs only while the message list is IDLE. Binds during scroll/fling are deferred and flushed on idle
  (only rows still attached + on screen). Hooked via attach()/detach() in ChatActivity.
- Skipped on metered networks (mobile data / data saver) — tap then loads as before.
- 15 s cooldown for failed or evicted keys (no retry-on-every-bind, no evict/re-download thrash).

Attach sheet
- `btn_selection_view_once`: ImageView(vector + ripple) -> ViewOnceIconView + shared IconTintCache bitmap.
- ViewOnceIconView colour filters cached per colour (SparseArray).

Bubble draw (ViewOnceRenderer)
- FontMetrics + glyph widths cached per paint text size (no 4x getFontMetrics/measureText per draw);
  dedicated opened-at paint (no save/restore of the shared sublabel paint).

Controller
- IO work uses shared AppBgExecutor (was a private single-thread executor = new thread on first tap).
- `ChatViewOnceController.Memo` nested holder: ChatActivity.onCreate no longer loads/initialises the whole
  controller class on the main thread just to ask "known clean?".
- Controller warmed once per process in an idle handler after the first frame (first tap pays no class init).
