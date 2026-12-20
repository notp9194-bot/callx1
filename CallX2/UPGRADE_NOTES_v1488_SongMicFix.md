# v1488 - song bubble showed the voice-note mic circle (on top of v1487)

Not built here (no Gradle) - compile + device test needed.

Cause: MessageBubbleCanvasView.recordCard(CARD_AUDIO) calls audioRenderer.drawMicStatic() into the cached card node while audio is playing, for voice notes AND songs. A song has no mic disc (its orange headphone tile is drawn live), so whenever the card node was re-recorded during playback (play tap, state flip, rebind) a gold mic circle appeared behind the tile. "Sometimes" = only on those re-records.

Fix: skip the mic disc when audioMusic (call site + guard inside AudioRenderer.drawMicStatic).
Test: play a song (sent + received), pause/resume, scroll away and back while playing, theme/colour change while playing, then a voice note (mic must still show).
