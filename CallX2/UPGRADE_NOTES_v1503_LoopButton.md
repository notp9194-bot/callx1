# v1503 LoopButton (on top of v1502) - song + voice bubble loop button: visibility + tap area
NOT built with Gradle / not device-tested.

Visibility
1. Glyph is scaled by its real artwork bounds (16 x 17 of the 24-unit box): song 18dp, voice 16dp (was ~11dp / ~9dp drawn).
2. Shown in EVERY state (idle, paused, playing); hidden only while the download % is shown. Song title always uses the narrow cut.
3. Off = text colour @ ~60% (was ~43%). On = accent + soft accent disc. Pressed = disc (stronger when on).
4. Voice: icon hides only when not even the "m:ss" label fits (reserve 36dp -> 28dp), pill-gap 4 -> 3dp.
Tap area
5. 44dp wide (was 40), ~28dp (song) / ~27dp (voice) tall, anchored to the speed pill's hit rect (pill hit left margin 6 -> 2dp, no overlap).
   It reaches 6dp into the seekbar / waveform bottom strip and wins that strip on DOWN. Bottom stops at the bubble edge.
6. Gesture must START inside the target (a drag ending there no longer toggles). Works idle too: loop is remembered per clip and
   applied when playback starts. Pressed disc + haptic. TalkBack loop action available idle too.
7. Adapter: loop state synced at bind; when the loop moves to another clip the old bubble drops its icon (clearLoopIconOf).
Files: MessageBubbleCanvasView, AudioRenderer, MessagePagingAdapter.
