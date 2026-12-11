# v1418 — keyboard fast path also with a wallpaper (ChatActivity)

- canShift() returned false whenever the chat wallpaper was visible, so those chats re-laid-out the whole list on every keyboard frame.
  The wallpaper is now pinned to its keyboard-closed height (wallpaperPinnedForShift): the root clips it to the padded area, so the final
  keyboard padding no longer re-scales it and the translate-only path is used. First keyboard animation after the wallpaper appears pins it
  (same-size relayout) and still uses the old path; a stale pin (rotation/insets) is reset while the keyboard is closed.
- canShift(): wallpaper from binding, empty-chat view cached once inflated (was 2x findViewById per keyboard animation).

Deliberately NOT changed (reasons):
- E2EE encrypt stays on the send tap: the wire text is stored in the Room entity / outbox journal; encrypting later could journal plaintext.
  v1416 already made it cheap (in-memory session, async persist).
- Optimistic bubble before the Room insert: needs a Perfetto trace of tap->bubble first (sever/reanchor paging interplay).
- Per-line padding change while typing multi-line: one list relayout per new line (children measure cache hits) — cheap.

Not build-tested. Verify: chat with wallpaper — open/close keyboard twice (2nd time smooth, no wallpaper jump), rotate, change wallpaper,
chat without wallpaper unchanged, empty chat still uses the old path.
