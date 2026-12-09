# v1268 — Voice-note bubble final perf pass (from v1267_VoiceMicBubble)

1. Waveform-mask precompute now lives in MessagePagingAdapter.warmMediaBindCaches (IO thread) -> every path that warms a
   message (initial list, paging refresh, live incoming voice note) bakes the ALPHA_8 mask off-main. Duplicate voice branches
   removed from ChatActivity.entityToModel and GroupChatActivity (music-title precompute kept there).
2. AudioRenderer: static SparseArray<PorterDuffColorFilter> cache (bounded 32) shared by all holders' idle/played paints.
3. MessageBubbleCanvasView.AudioKey: one reusable static probe for lookups (main thread only); the map stores an immutable copy.
4. AudioRenderer.voiceMicBitmap: lock-free hit path (copy-on-write volatile table, 16 slots, round-robin replace) +
   per-renderer last-mic memo in drawMicStatic. Only a miss takes the lock.

Not built / not profiled (no Android SDK in this environment).
