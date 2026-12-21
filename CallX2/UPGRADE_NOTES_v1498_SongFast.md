# v1498 SongFast (on top of v1497) - song first-sound + resume speed
NOT built with Gradle / not device-tested.

1. SongNet (new): one shared OkHttp client (HTTP/2, pooled) for every song Range request. HttpRangeFetcher now uses it.
2. Pre-connect: touch-down on a not-yet-local song sends a 1-byte Range request (DNS+TLS warm-up, once per url / 20 s).
3. SongExecutor (new): dedicated 3-thread, higher-priority pool for stream init + read-ahead prefetch (was shared AppBgExecutor).
4. Recovery/resume shows live % in the bubble (ResumableSongSource.progressPercent, polled every 400 ms).
5. completeTee (resume) fetches 2 windows in parallel (SongExecutor.runPair).
6. A seek no longer counts as an underrun: the grown read-ahead window is kept after a seek.
Files: SongNet, SongExecutor, E2eStreamingAudioSource, PlainStreamingAudioSource, ResumableSongSource, SongTee, MessagePagingAdapter.
