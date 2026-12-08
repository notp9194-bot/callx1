# v1236 — Chats tab -> Reels tab first open

Problem: first Reels tab open was slow. Chain was fully sequential:
fragment -> whole `reels` node (persistent listener, no limit) -> follows read -> RankingProfile read -> rank -> render -> player.

Changes
- ReelsFragment.loadFypReels(): query is now `orderByChild("timestamp").limitToLast(150)` + one-shot (was unbounded persistent listener).
- Blocked-uids, follows->RankingProfile and the reels fetch now run in parallel and are joined in tryRankFyp().
  (Blocked uids were previously not loaded on the lazy first open; now they are part of the join.)
- Disk cache of the last ranked page (10 reels, per-uid, 24h max age, files/reels_feed_cache_v1.json).
  On open it is rendered immediately; when the fresh feed lands the pager is NOT reset — the feed continues after
  the cached page (no duplicates).
- ReelsFragment.warmUp(ctx) called from MainActivity startupQueue: reads the cache off-thread and builds one pooled ExoPlayer.
- removeListeners(): a cut-short load (onStop) no longer leaves `loading` stuck.
- VideoTrimFilmstripView.setPlayheadPosition(): skips sub-pixel redraws (v1235).

Trade-off: new reels are no longer live-inserted into an already-open Reels feed (the old listener did not re-render the pager anyway); they appear on the next fresh load.
