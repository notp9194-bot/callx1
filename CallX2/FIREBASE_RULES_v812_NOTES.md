# firebase_rules_FINAL_v812.json (on top of v811 — v810 was not in the zip; v811 was the newest present)

Presence nodes: chatPresence, chatViewing, chatRecording, chatRecordingWave, chatTypingReply
- GROUP FIX: read/write was `$id.contains(auth.uid)`; group ids are push keys that never contain a uid, so group watching banner /
  viewing dot / recording / reply-glow reads+writes were PERMISSION_DENIED. Now `$id.contains(auth.uid) || groups/$id/members/auth.uid exists`.
  `||` short-circuits, so 1:1 chats never pay the groups lookup (no extra rule cost on the hot 1:1 path).
- Validators added: chatViewing / chatTypingReply = string <= 200, chatRecording = boolean-or-delete (rejects junk payloads on high-frequency nodes).
- typing + typingInbox unchanged: the v1070 client now writes both in ONE root updateChildren(); both leaf rules already pass for the sender, so the
  atomic multi-path write is allowed (if either path were denied the whole write fails — they are not).
- No new .indexOn needed: all presence access is by direct path (no queries).
