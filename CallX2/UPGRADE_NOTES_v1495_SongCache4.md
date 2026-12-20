# v1495 SongCache4 (on top of v1494)
Logic verified on a JVM (fake + local HTTP Range server, Android stubs). NOT built with Gradle / not device-tested.

1. Finished song serves seeks from the cache file: after the tee is adopted, `setLocalFile()` (via `songTeeDone(..., src::setLocalFile)`) lets the still-playing stream read chunks that fell out of the memory window from the local file instead of the network. Prefetch warms from it too.
2. No double writer: a new stream next to a running resume or another live (unclosed) stream of the same song plays WITHOUT a tee (`songTeeAllowed`); a resume is skipped while a live stream owns the tee (that stream's close() queues it later). A never-closed stream stops counting as live after 15 min.
3. Baseline profile: SongTee / PlainStreamingAudioSource / E2eStreamingAudioSource / HttpRangeFetcher + MediaCache.runSong/adopt/getMusic/pin/deleteSongTee added to `baseline-prof.txt`.
4. Plain first request = 2 chunks (512 KB, `INITIAL_CHUNKS`) - one round trip less before sound. Measure it; set to 1 to go back.
Files: SongTee, PlainStreamingAudioSource, E2eStreamingAudioSource, MessagePagingAdapter (song tee helpers), baseline-prof.txt.
