# v1492 SongCache (on top of v1491)
Problem: a received song was re-streamed / re-downloaded on every play unless it was listened to the very end (E2E) or the phone was on Wi-Fi (plain).
- E2eStreamingAudioSource: new enableTee(tmp, onComplete, onIncomplete). Stream closed early -> onIncomplete -> adapter finishes the song with one background full download (any network).
- MessagePagingAdapter: plain songs are cached in background on ANY network after a tap (was Wi-Fi only), 2 s delay; onMusicCachedMain() = memo + warm + pin + removes the download glyph live.
- MediaCache.pin(): played songs get an LRU timestamp refresh and are evicted last (was FIFO by write time).
- Unchanged: auto-download policy for songs (tap-to-download, <=10 MB on Wi-Fi), cache cap 200 MB.
