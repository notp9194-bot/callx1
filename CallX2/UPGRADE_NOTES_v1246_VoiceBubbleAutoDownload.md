# v1246 — chat voice-note bubble: auto-download policy + faster, un-truncated playback
Files: `feature-chat/.../conversation/MessagePagingAdapter.java`, `.../canvas/MessageBubbleCanvasView.java`, `.../canvas/AudioRenderer.java`, rules v820.

| # | Problem (v1245) | Fix |
|---|---|---|
| 1 | Received voice note was downloaded on EVERY bind with no `MediaAutoDownloadPolicy` check (only the voice-caption prefetch had it) -> pulled on mobile data / "Never" too | Policy checked (memoised 3 s, no binder call per bind). Not allowed -> no download |
| 2 | Download started on bind, so a fast fling queued a download for every row; nothing cancelled on recycle; no queue | 400 ms dwell, then shared `MediaDownloadQueue` (max 3). `onViewRecycled` drops a not-yet-started job (reuses `holder.autoDlUrl`) |
| 3 | `markAudioWarm()` was set when the warm-up STARTED -> a failed download was never retried | "warm" now means local: set only when found cached or after success. Failure -> retry on a later bind after 20 s backoff |
| 4 | Plain (non-E2E) clips used `MediaStreamCache.preloadPartial` = first 512 KB saved as the whole file -> longer voice notes could play cut-off | Whole file fetched once into `MediaCache` (same cache bind/auto-download use); falls back to streaming the URL on error. E2E path unchanged |
| 5 | Policy "no": bubble looked downloaded (▶) | Download glyph + short size ("85K") in the label slot; tap = download + play (unchanged). Own sent clips never show it |
| 6 | Big picked audio files were auto-fetched too | Auto-download only when size unknown or <= 2 MB; bigger = tap |

Not changed: legacy non-canvas audio view path (unused, canvas handles every audio bubble), E2E key handling, send/record path, waveform drawing.
Not compiled/run here (no Gradle/SDK): javac parse-checked only. Test: Wi-Fi -> clips arrive downloaded; mobile data + policy Wi-Fi -> glyph, tap plays; policy Never;
fling a long chat (no download burst); 2-min voice note plays fully; E2E + non-E2E; airplane mode mid-download then back online; clear media cache -> glyph returns;
sent voice notes show ▶; dark/light + sent/received bubble colours for the glyph.
