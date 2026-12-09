# v1242 — 1:1 chat open: ChatOpenPrefetch, single markMessagesRead, scroll-time header avatar warm
Build NOT verified here (no Android SDK / javac in sandbox; brace+paren balance checked only). Client-only: rules
(firebase_rules_FINAL_v819.json) and server files (server_index.js, index.js) are byte-identical to the uploaded ones - nothing to redeploy.

## 1. ChatOpenPrefetch (new, conversation/) - twin of GroupOpenPrefetch
Row tap (ChatListAdapter.openChat) and avatar-sheet "Message" (ChatsFragment) call ChatOpenPrefetch.start(); main thread only
records the tap (3 s double-tap dedupe). On AppBgExecutor, in this order:
 1. ChatAvatarBinder.warmHeader(thumb, photo, HIGH) - decodes the partner's HEADER avatar under the exact url/L2 key
    ChatActivity's toolbar bind() reads synchronously. The old row warm used buildRowResponsive (different url), so it never
    helped the header: first frame = placeholder, photo popped in after a Glide hop.
 2. Room getHiddenMessageIds -> LastMessagesCache.markHidden (merge) BEFORE the snapshot warm. Previously primed only in
    onDbReady's background task (after first render), so a Firebase-replayed deleted-for-me message could re-enter the warm list.
 3. ChatRepository.warmLastMessagesCaches (unchanged: memory -> disk -> Room, deduped).
Correction to the earlier plan: getHiddenMessageIds was already off the main thread; the gain is ordering (guard in place
before seed/replay), not removing a main-thread read. Nothing is awaited; ChatActivity.onCreate cold paths are unchanged.

## 2. markMessagesRead() ran twice per open
ChatPresenceController.init() (early, before DB on a cold open -> its Room update was skipped) AND ChatActivity.onDbReady().
Removed the init() call; onDbReady's (DB guaranteed ready, after the first pager attaches) is the single one.
unread > 0 open: one contacts/{me}/{partner}/unread = 0 write instead of two. unreadHint == 0 still skips everything (v1146).
Tradeoff: the unread clear happens after flushPendingRoomWrites (a few ms later than before). Notification/deep-link opens: same.

## 3. Scroll-time header avatar warm (ChatsFragment onScrolled)
Existing: ChatAvatarBinder.prefetch already decodes the next 4-8 ROW avatars (row key). Added: ChatAvatarBinder.warmHeader(LOW)
for the 1:1 rows lastVisible-1 .. lastVisible+3 (the header key a tap would need), slow scroll only (velocity < 1.0 px/ms),
deduped per url (set capped at 256). Costs ~4 extra small decodes per scroll step window, LOW priority behind visible rows.

## Files
NEW  feature-chat/.../conversation/ChatOpenPrefetch.java
EDIT feature-chat/.../cache/ChatAvatarBinder.java (warmHeader)
EDIT feature-chat/.../chatlist/ChatListAdapter.java, ChatsFragment.java
EDIT feature-chat/.../conversation/controllers/ChatPresenceController.java

## Device check (not measured - code-read only)
- Cold tap: header avatar present on first frame (Perfetto slice "ChatOpen#prefetch" on a bg thread).
- RTDB profiler: open with unread > 0 -> exactly ONE write to contacts/{me}/{partner}/unread; unread 0 -> none.
- Delete-for-me a message, kill process, open chat: message must not flash back.
- Slow scroll the list, then tap a below-fold chat: avatar in header immediately.
