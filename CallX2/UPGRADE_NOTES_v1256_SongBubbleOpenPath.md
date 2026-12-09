# v1256 - Song/music bubble: chat-open (bind) path

1. MessagePagingAdapter audio bind: NO main-thread disk stat any more. Memo-only check; a miss is verified once per URL per 4 s off-thread (FILE_CHECK_EXEC) and flips the bubble to "local" if the file exists. Download completions now also feed CACHED_FILE_CHECK / audio-warm set.
2. Message: transient memo fields (cachedAudioKind*, cachedMusicTitle/DurText/Seed). isMusicMsg() + ensureMusicBindStrings() replace the per-bind isMusic() scan, title substring and seed concat. aSeed is built only for voice notes.
3. scheduleAudioAutoDownload: one reusable Runnable per holder (fields adl*), removed on recycle. No lambda per bind.
4. MessageBubbleCanvasView: playing-song progress tick invalidates only the seekbar strip (invalidateMusicSeekStrip), not the whole row.
5. AudioRenderer: the 7 music Paints + 2 RectFs are static (once per process, re-inited only if density changes).
6. Baseline profile: new journey generateChatSongBubbleFlow + exact rules for the new hot methods (baseline-prof.txt). RE-RUN :macrobenchmark:generateBaselineProfile on a device with a chat that has a song to refresh.

Firebase rules / server: no change.
