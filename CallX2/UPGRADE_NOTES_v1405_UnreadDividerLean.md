# v1405 — "N unread messages" divider: lean open path

1. unreadHint honoured: chat list already passes the live unread counter. Hint 0 -> `unreadBoundaryTs()` returns 0 at once
   (prefs read skipped) -> Paging pass 2 (extra insertSeparators sweep), the 3 s unread phase, anchor scans and
   insertedRowsAreUnread() are dead from the first frame. Hint -1 (notification / deep link) keeps the old path.
   Known edge (same as v1146): a message landing between row bind and tap gets no divider.
2. Dead writes removed: `pos_/off_` (ChatActivity) and the whole `group_scroll_prefs_v2` (GroupChatActivity) had no readers.
   ChatActivity now writes only `lastTs_`, and skips the write when the value is unchanged (peek-and-leave = zero disk).
   One-time background cleanup of stale `pos_/off_` keys; the stale group prefs file is deleted once.
3. maybeRetireUnreadDivider(): per-frame 40-row peek scan throttled to 200 ms.

Verify: open a chat with unread 0 (no pass 2 / no unread phase in a Perfetto trace), open one with unread > 0 from the
chat list and from a notification (divider + anchor still work), leave a chat without new messages (no prefs write).
