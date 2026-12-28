# v1585 — Faster 1:1 notification

- Text posts first; avatar/photo update follows.
- One thread builds notifications; unread lines cached in memory (no lost lines).
- App no longer parses/decrypts "history"; old-server fallback no longer reads it.
- Server /notify (both copies): 1:1 history read and payload removed. Group unchanged.
- One shared thread for delivered ticks.
- Java not compile-checked; server passed node --check only.
