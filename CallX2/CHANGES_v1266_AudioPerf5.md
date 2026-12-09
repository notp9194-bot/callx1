# v1266 AudioPerf5 (items 6, 7, 8, 9)

6. Waveform mask: off-thread precompute used the URL seed while bind used "w|<wave>" -> mask never hit for notes with a real
   waveform (built on main in first draw). Both now use MessageBubbleCanvasView.voiceSeedFor(). Mask cache 160->256. Played pass is
   a sub-rect drawBitmap (no save/clip/restore); memo check is identity-first.
7. Levels: cache 120->512, holder keeps its levels array on same-seed rebind (no synchronized lookup).
8. Song title: ellipsize via one breakText pass; measure+ellipsize warmed off-main (precomputeMusicTitleIfPossible) from entityToModel
   in ChatActivity + GroupChatActivity for last-seen slot widths.
9. Tile bitmap: built once per density in bindAudio(music) via AudioRenderer.prewarmMusicTile; music paints init is static.
