# v1408 — Unread open, page-wise models

1. `MessageKeysetPagingSource` builds UI models for the whole page on its load thread
   (`MessageEntity.uiModel`, @Ignore). Paging `map` is now a field read run inline.
2. Warm-cache seed is skipped when every cached row is unread (no bottom-then-jump).
3. EXPERIMENTAL, OFF: `ChatActivity.OPEN_AT_BOUNDARY_WINDOW`. Opens a >45 unread block with 15 rows before
   and 45 from the boundary. Send / back-to-latest rebuilds the newest window.
   Before enabling, test: scroll down through the whole block, send text and media, receive while open,
   FAB, new-message chip, delete/react near the divider, notification open.
   Known gaps: only `pushMessage` sends leave the window; incoming live messages show up after scrolling down.
4. Notification `unreadHint` not added: a notification's count can be lower than the real unread count.

Not built or run.
