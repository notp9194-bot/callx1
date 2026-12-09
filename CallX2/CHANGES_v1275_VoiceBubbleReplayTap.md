# v1275 - Voice/song bubble: tap-path executor, parked replay player, idle spare refill, cached duration
File: feature-chat/.../conversation/MessagePagingAdapter.java
#1 Uncached-tap setDataSource/prepareAsync now on AUDIO_TAP_EXEC (was shared AppBgExecutor).
   releasePlayerAsync() moved to its own AUDIO_REL_EXEC thread.
#2 Spare MediaPlayer refill is idle-only (lazyScheduleSparePlayer, ~600 ms) - no longer in the start() window
   (takePlayer + prepared post). Lazy runnable retries every 2.5 s while prepare-ahead owns the slot.
#3 Finished clip's player is parked (seekTo(0), listeners cleared, 2 min / detach expiry) -> replay of the same clip is start()-only.
#4 Prepared-ahead / parked players carry a cached duration (read off-main) -> prepared body skips mp.getDuration() binder call.
Not compiled/profiled here: build once; test play->finish->tap same clip, tap other clip, leave chat mid-replay.
