# v1270 — Voice bubble: download priority, prepare-ahead, audio focus

1. **Download priority** (`MediaDownloadQueue.enqueuePriority`, `MessagePagingAdapter`)
   - New front lane in the queue: priority jobs always dispatch before normal ones (FIFO among themselves, still max 3 running, cancelPending covers both lanes).
   - On-screen received voice notes (`scheduleAudioAutoDownload`) and fresh incoming ones (`prefetchFreshVoiceNote`) use it, so image/video/doc downloads no longer sit ahead of a voice note the user is about to tap.
   - Dwell before auto-download 400 ms -> 150 ms; the runnable now defers 200 ms while the list is mid-fling instead (fast flings still fetch nothing).

2. **Prepare-ahead of the next clip** (`MessagePagingAdapter`)
   - Candidate = newest received, already-local (non-music) voice note seen at bind, or one that just finished downloading. Debounced 350 ms, only when the list is idle.
   - Built on a background thread: `new MediaPlayer` + `setDataSource(local file)` + `prepareAsync`. Single slot.
   - Tap on that clip -> `playAudioFromPath` takes the prepared player and runs the prepared-listener body directly: only `start()` is left on the tap path. Any mismatch (other clip, streamed song, not ready, errored) falls back to the old path.
   - Released on detach, after 2 min unused, or when replaced by a newer candidate. Cost: one extra idle decoder.

3. **Audio focus** (`GlobalVoicePlaybackManager`, central so chat + mini player share it)
   - Requested (GAIN_TRANSIENT, speech/media) right before `start()` / resume; abandoned on pause, stop, completion, clear.
   - Transient loss (call, nav prompt) pauses and auto-resumes on GAIN; permanent loss pauses; "can duck" lowers volume to 20%.
   - `MessagePagingAdapter`'s global listener now syncs `isPlayerPlaying`, glyph and seek ticks for pauses/resumes that do not originate in the bubble (focus change, mini-player button). Before, the mini-player toggle left the bubble stale.
   - Adapter hands an application context via `attachContext()` on attach.

Not build-tested (no Android SDK here): only javac syntax parse of the 3 changed files. Run CI build; test: call during voice note, music + voice note, tap newest voice note right after opening chat, pause->resume, mini-player pause.
