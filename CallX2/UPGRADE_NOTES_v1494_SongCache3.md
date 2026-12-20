# v1494 SongCache3 (on top of v1493)
Perf polish of the song stream/tee/resume path. Logic was run against a fake + local HTTP Range server (JVM, stubs); NOT built with Gradle / not device-tested.

1. Resume runs on the song thread (`MediaCache.runSong`, song pool is now 2 threads) - no longer on the shared 4-thread `AppBgExecutor`.
2. Orphan `songtee_*` (tmp + .map) in the app cache root: swept when older than 24 h (`MediaCache.sweepSongTmp`, hooked into `evictIfNeeded`, max once per 6 h).
3. Tee disk writes moved off the decoder/network thread: `SongTee` queues chunks to one shared low-priority writer thread (8 MB back-pressure). `teeWrite`/`teeHas` no longer take the source's lock. `close()` is async (flushes queued writes, then reports the bitmap).
4. `HttpRangeFetcher`: 2 retries (200 ms, 600 ms) on timeouts / resets / 5xx / 429. Range ignored (200) or 4xx = `FatalStreamException`, no retry. Tamper / implausible-size errors are also fatal. A transient resume failure now KEEPS the partial + bitmap (was: delete + full re-download); only fatal errors fall back to the full download.
5. Fetch: one exact-size `byte[]` read (was ByteArrayOutputStream -> toByteArray -> copy); a plain window that is exactly one chunk is used without another copy.
6. Resume windows ~4 MB (plain 16 chunks, E2E 64 chunks) over only the missing run. Resume `init` probes size/header only (1 byte / header) instead of re-fetching chunk 0.
7. Policy: a partial > 20 MB is NOT resumed on a metered network (`RESUME_METERED_MAX_BYTES` in the adapter); partial + bitmap stay, the next tap resumes them. Set it to `Long.MAX_VALUE` to disable.
8. Chunk bitmap is mirrored to `songtee_<hash>.map` (every 8 chunks + on suspend); a new `SongTee` auto-loads it, so a partial survives an app kill.
Extra: chunks already on disk are read back (replay of a partly heard song = no network for those; prefetch warms them from disk first).
Files: SongTee, PlainStreamingAudioSource, E2eStreamingAudioSource, MediaCache, MessagePagingAdapter (resume block only).
