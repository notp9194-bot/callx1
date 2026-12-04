# v1033 — voice-record press path: fastest open of the recording bar
- VoiceRecorder.startAsync(): MediaRecorder prepare()+start() (encoder init, cache-file create, mic open) moved off the main thread.
  UI (bar fade-in, lock, mic scale, haptic) reacts in the same frame. start/stop/pause/resume/cancel are synchronized; epoch counter
  stops a still-queued start after a quick release; getDuration()/getMaxAmplitudeSafe() return 0 while starting. If the async start
  fails, ChatMediaController.abortFailedStart() rolls the UI back + toast.
- Timer: updated only when the displayed second changes; formatTimer no longer uses String.format.
- Amplitude history: primitive float[] (was List<Float> boxing every 100 ms).
- One shared startTick() for begin + resume (was duplicated lambdas).
- Mic scale: cached Property + single reusable ObjectAnimator (no reflection / allocation per press); shared Overshoot interpolator.
- Lock icon drawables resolved once (prewarmed at idle); gesture-exclusion Rect/list/int[] reused (no per-press allocation).
- Bar fade in/out uses withLayer() (children not re-recorded each frame of the 120 ms fade).
- RecordingPreviewController: onDisconnect().removeValue() armed once per recording (was a server op on every ~200 ms sample).
Not changed (deliberate): setInputContentVisible() still toggles visibility (the container layout depends on it; one layout pass is
needed anyway when the bar appears); waveform onDraw (already zero-alloc).
Not compiled/run here. Test: quick tap (<1 s, no stray recording), hold-send, lock/pause/resume/send, slide-cancel, deny/grant permission,
mic busy (another app/call -> toast + UI rollback), group chat, rotate during recording.
