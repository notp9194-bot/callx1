# v1496 SongCache5 (on top of v1495)
Logic verified on a JVM (fake Range server, Android stubs, 33 checks). NOT built with Gradle / not device-tested.

1. **Stream breaks mid-way -> resume, not restart.** The error hook now runs BEFORE the player is released and calls
   `recoverBrokenSong()`: the source keeps its tee (`ResumableSongSource.beginRecovery()`), `completeTee()` fetches ONLY the
   missing chunks (big windows, 2 attempts), then the finished cache file is played. Fatal (Range gone / tampered chunk) or no
   tee -> old verified full download. Dead network -> partial + bitmap stay, next tap continues from them.
   A transient `init()` failure also keeps the partial now (was: deleted). Applies to Plain and E2E.
2. **Eviction sort stats each file once** (`EvictEntry`), the comparator never touches the disk.
3. **One file handle for disk reads:** `SongTee.read()` keeps a single read handle, and the finished cache file is read through
   `SongTee.LocalReader` (seek back / warm-up read many chunks on one open()).
4. **Adaptive read-ahead:** after 2 clean windows (no reader underrun) the window doubles (Plain 3 -> 16 chunks, E2E 12 -> 64 chunks,
   max ~4 MB); an underrun resets it. Prefetch lead grows with the window. E2E memory window 2.5 -> 6 MB.
5. **Time-to-first-sound:** tap -> `mp.start()` of a SONG is logged (tag `SongTTFS`: local / local-prepared / plain-stream / e2e-stream)
   and counted in BubblePerfStats (3 new counters). Use it to judge `INITIAL_CHUNKS = 2` (Plain): set it to 1 if there is no gain.
Files: ResumableSongSource (new), SongTee, PlainStreamingAudioSource, E2eStreamingAudioSource, MediaCache, MessagePagingAdapter,
BubblePerfStats, baseline-prof.txt.
