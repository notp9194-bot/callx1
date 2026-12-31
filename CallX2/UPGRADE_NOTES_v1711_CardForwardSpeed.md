# v1711 - faster card forwarding
- Contact / channel / group cards to 2+ chats: queued from the picker (HeadlessCardForward), no chat screens.
  Blocked and restricted chats are skipped; chats that cannot be checked use the old chat-screen path.
- Online sends from a chat screen journal immediately but start the worker after 10 s.
- Worker chat-row / push preview for cards is no longer "Attachment".
- Not done: one combined updateChildren (one rejected chat would fail all of them, for little gain).
- No rules or server change. Not compiled or device-tested.
- v1712: offline card forward skips the headless checks; contacts and groups share one 4 s budget; a failed check no longer drops other chats' reads.
