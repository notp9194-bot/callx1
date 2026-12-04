# v1034 — voice recording: pause / resume / preview / cancel off the main thread
- Pause: UI switches to the preview in the same frame; MediaRecorder stop+release, segment merge (2nd+ pause) and the preview
  MediaPlayer prepare run on the recorder thread (VoiceRecorder.pauseAsync + VoicePreviewPlayer.prepareAsync). Waveform stays
  non-draggable until the player is prepared; duration/timer re-synced when the real value is known. Failure -> back to live UI.
- Resume: UI first, new segment recorder starts off the main thread (VoiceRecorder.resumeAsync); failure -> back to paused UI + toast.
- Cancel / too-short release: VoiceRecorder.cancelAsync() — bumps the epoch (queued start is skipped) and deletes files on the recorder
  thread, so releasing the mic never blocks behind an in-flight start.
- VoiceRecorder.prewarm(): cache dir + native MediaRecorder init at idle (called from prewarmRecordingBar). Mic is NOT opened.
- ChatInputBarContainer: recording bar is measured at least as tall as the idle single-row input (bar centred via gravity in
  layout_recording_bar.xml) -> pressing/releasing the mic no longer changes the container height -> no message-list re-layout.
- RecordingPreviewController: partner waveform publish every ~400 ms (was ~200 ms).
- Baseline profile: VoiceRecorder, VoicePreviewPlayer, ChatMediaController$* (tick / callbacks).
Not changed (deliberate): sending a precomputed waveform with the message (needs Message model + DB rules change); 60 fps interpolated
waveform scroll (more draws, opposite of the goal). Trim upload already starts right after trim.
Not compiled/run here. Test: pause/resume x3 then play preview (merge path), pause then immediately Send/Delete/Resume, tap-release <1 s,
mic busy on resume, lock->pause->drag trim handles, input-bar height unchanged on press (no list jump), group chat, rotate.

## v1035 — bigger recording UI (clear visibility)
- layout_recording_bar.xml: dot 10→14dp, timer 13→18sp bold, live waveform 28→40dp, slide-to-cancel text 12→15sp / chevron 14→20dp;
  preview row: play 32→44dp, waveform 34→52dp, timer 13→16sp bold, loop/undo 26→36dp; actions row: delete/send 40→52dp, pause pill 40→52dp (icon 24dp, label 17sp).
- RecordingWaveformView: bars wider (slot 3.5→5dp, min bar 3dp, gap-marker dots bigger), min height 40dp.
- VoiceNotePreviewWaveformView: thicker bars, bigger thumb/handles (12dp), duration badge text 8.5→11sp.
Note: live row is now ~52dp tall (about the idle input row); if it is a few dp taller the container grows slightly on press.
Not compiled/run here. Test: small phone + large font, locked/paused preview rows, trim handles + badges readable.
