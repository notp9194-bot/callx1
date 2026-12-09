# v1267 VoiceMicBubble
- Voice note row: [static mic disc][plain 17dp play/pause glyph][waveform]. Mic disc = one baked bitmap (6-slot cache, synchronized), drawn in the cached node only (never in the live per-tick row).
- Waveform width kept at 158dp (content width 200->224) so mask cache keys are unchanged; seed width clamped to maxTextWidth for narrow phones.
- Mic disc (sent/received defaults) baked off-main via AppBgExecutor from the density-seed block.
- Tap on mic disc or glyph = play/pause.
