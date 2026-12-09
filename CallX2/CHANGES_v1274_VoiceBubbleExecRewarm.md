# v1274 - Voice/song bubble: dedicated prepare executor + memo re-warm

File: feature-chat/.../conversation/MessagePagingAdapter.java

#5 AUDIO_PREP_EXEC (2 dedicated daemon threads)
   prepareNextClipNow() and scheduleSparePlayer() no longer run on the shared AppBgExecutor pool,
   so chat-open traffic (folder writes, sends, media warm) can't delay the prepare-ahead / spare build.
   2 threads so a touch-prepare never waits behind a spare MediaPlayer constructor.

#6 Memo re-warm after MediaCache.generation() bump
   - noteRecentAudio(): O(1) main-thread bookkeeping of the newest 2 received audio urls at bind.
   - getCachedFileMemoOnly(): on the first stale lookup of a generation -> scheduleMemoRewarm(gen)
     (once per generation) re-verifies those 2 urls off-thread on AUDIO_PREP_EXEC, marks them warm,
     then re-notes the next-clip candidate on main (newest wins).
   - Bind-time disk-verify success also re-notes the candidate, so the prepare-ahead slot refills.
   Result: after a cache eviction the newest clip tap stays on the instant memo path (no extra thread hop).

Not profiled/compiled here - build once and test: open chat, tap newest voice note; clear cache, reopen, tap again.
