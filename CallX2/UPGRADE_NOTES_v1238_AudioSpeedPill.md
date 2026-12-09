# v1238 — audio bubble: speed pill + playback polish

- Speed pill (1× / 1.5× / 2× / 0.5×) in the audio bubble's right column, just above the time/tick footer.
  Drawn only inside AudioRenderer.drawRow while playing (that path is already live-only) -> zero cost for idle bubbles.
  Layout: audioSpeedRect / audioSpeedHitRect computed once per layout pass; tap -> OnBubbleClickListener.onAudioSpeedClick()
  -> MessagePagingAdapter cycles the shared currentPlaybackSpeed and applies PlaybackParams only if THIS clip is playing.
  Elapsed label moved to the top half of that column.
- Speed is now sticky across clips (was reset to 1x on every clip start); pill/label synced on play.
- Seek ticker: 120 ms at >=1.5x (was fixed 250 ms) so the waveform fill stays smooth; still pixel-throttled in setAudioProgress.

Not changed (judged not worth the risk): MediaPlayer reuse across clips (state machine + GlobalVoicePlaybackManager registration);
idle-waveform redraw (single ALPHA_8 drawBitmap, negligible on the GPU).

# v1239 — audio bubble: rebind restore + safe fetch (MessagePagingAdapter only)

- Rebind mid-playback: after cv.bindAudio() (always resets to idle), if this holder is the playing one
  (player != null && isPlayerPlaying && playingVH == h && playingPos matches) -> restoreAudioPlaybackUi():
  speed pill, pause glyph, progress and elapsed label are re-applied immediately. One getCurrentPosition() call,
  only for the bubble that is really playing; idle binds pay nothing.
- Fetch/decrypt before first play: tap already flips to the pause glyph instantly (optimistic). What was missing:
  (a) a failed fetch left the pause glyph stuck, (b) a late callback could start a second player after the user
  tapped another clip / scrolled away. Now audioLoadToken guards every callback (stale -> dropped) and
  abortAudioLoad() resets the glyph on failure/scroll-away.
- onViewDetachedFromWindow: isPlayerPlaying also cleared when the player is released there.
- Not touched: MediaPlayer pooling, GlobalVoicePlaybackManager. NOT compiled/run - test on device.

# v1240 — audio tap-to-sound off the main thread (MessagePagingAdapter only)

- toggleAudio(): cache check is memo-only on main (zero I/O). Miss -> disk stat on FILE_CHECK_EXEC; E2E key decrypt
  (incl. voice-caption key) on E2eeDecryptExecutor (sender-serial, same as bind-time warm). Each hop returns to main
  via MEDIA_KEY_MAIN_HANDLER and re-checks audioLoadToken / bound message. Split into fetchAudioThenPlay / fetchAudioWithKey.
- playAudioFromPath(): MediaPlayer is still created + listeners set on main (events stay on the main looper);
  File open + setDataSource + prepareAsync now run on AppBgExecutor. Failure there resets glyph + playingPos on main.
- Deliberately not done: String.format -> manual m:ss (locale digits change, gain ~0), warm-download gating during
  fling (warm is already async; gating would slow the first tap), ticker estimate (seek drift).
- NOT compiled/run - test on device.

# v1241 — release off main + stop notifications (MessagePagingAdapter only)

- onViewDetachedFromWindow: stop()/release() -> releasePlayerAsync (no main-thread block on the scroll frame).
- OnCompletionListener: mp.release() -> releasePlayerAsync.
- Detach now also calls notifyPlaybackChanged(msg,false) + GlobalVoicePlaybackManager.notifyStopped(mid), so the partner
  status and the mini player no longer keep a released player as "playing".
- globalPlaybackListener.onPlaybackStopped: that callback is posted to main and used to null player/playingVH/playingPos
  unconditionally; it now returns early if a DIFFERENT clip is current (prevents clobbering a newly tapped clip).
- NOT compiled/run - test on device.
