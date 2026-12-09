# v1269 — Voice bubble: tap latency + bind polish

1. `MessageBubbleCanvasView.applyAudioAccent()` — guarded by (side, BubbleColorStore side-epoch). Rebind at same colour skips goldAccent/readableOn, 4 paint writes, mic prewarm lookup. uiMode/colour change bumps epoch, so theme switch still re-applies.
2. `MessagePagingAdapter.toggleAudio()` — tap on a PAUSED, prepared clip of the same bubble now resumes with `player.start()` (+ seek-tick anchor resync, mini-player notify, seekUpdater re-post). No release / new player / setDataSource / prepare. Falls back to the old full path on IllegalStateException or any state mismatch. New `playerPrepared` flag.
3. Spare MediaPlayer — built on a background thread (no Looper => events still on main looper), requested at `onAttachedToRecyclerView` (first tap in a chat is covered) and refilled immediately after every take. Late build after detach is released.

Not changed: generateAudioLevels lookup (negligible).
Not build-tested (no Android SDK here) — run CI build.
