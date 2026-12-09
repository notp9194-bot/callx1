# firebase_rules_FINAL_v822 (on top of v821)
One validator added, nothing else:
- `groupMessages/$groupId/$msgId/wave`: must be a string of length 28 (same rule v821 already applies to
  `chats/$chatId/messages/$msgId/wave` and `messages/$chatId/$msgId/wave`). Group voice notes carry the waveform too (v1247).
Why: group message nodes had no per-field rules, so `wave` was unvalidated there.
Deploy: any time (v1247/v1248 clients always send 28 chars). Rules Playground: write groupMessages/<g>/<m> with a member uid,
senderId=auth.uid, timestamp=now, wave of 28 chars -> allowed; wave of 5 chars -> denied.
No rule change is needed for the offline-outbox audio E2E fix: `mediaKeyEnc` (<= 4000 chars) is already allowed on both 1:1 paths.
