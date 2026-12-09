# firebase_rules_FINAL_v820 (on top of v819)
Two validators changed, nothing else:
- `chats/$chatId/messages/$msgId/fileSize` and `messages/$chatId/$msgId/fileSize`: for `type == 'audio'` the size must be <= 27 262 976 bytes
  (the client already refuses > 25 MB; the extra ~1 MB covers the E2E ciphertext overhead). Other message types unchanged.
Why: a received voice note can be auto-downloaded (v1246); the server now also refuses an absurd "audio" size.
Deploy: any time; the v1246 client works on v819 too. Check once in the Rules Playground (write a message with type=audio + fileSize 30000000 -> denied;
fileSize 150000 -> allowed).
