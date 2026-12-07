# v1146 — 1:1 chat open path: no prime wait, no useless unread write, avatarVersion in row diff
Build NOT verified here (no Android SDK / javac in sandbox; brace balance checked only). Client-only: rules (v819) and
server files (server_index.js, index.js) are byte-identical to v1145 - nothing to redeploy.

## 1. Row tap navigates immediately (ChatListAdapter.openChat, ChatsFragment avatar-sheet "Message")
Before: startActivity waited for primeChatFromRoom (disk snapshot read on the main thread, or a Room read) up to a
150 ms safety cap when the chat was not warm. Now: ChatRepository.warmLastMessagesCaches(singleton) runs on the repository
executor (memory -> disk snapshot -> Room, deduped per chat) while the Activity launches, exactly like GroupOpenPrefetch.
Tradeoff: a cold chat can show shimmer/empty for the first frame if the prime has not landed; ChatActivity's own cold path
still reads Room. Measure tap-to-first-frame before/after.

## 2. unreadHint for 1:1 (ChatListAdapter + ChatsFragment -> ChatPresenceController.markMessagesRead)
Row passes its live unread counter as "unreadHint". If it is 0 the open skips the Room updateUnread and the
contacts/{me}/{partner}/unread = 0 Firebase write (rules check + round trip). Hint -1 (notification / deep link / no hint)
keeps the old behaviour. Known edge: a message landing in the few ms between row bind and tap leaves unread = 1 until next open.

## 3. DIFF_CALLBACK + CHANGE_IDENTITY include avatarVersion (ChatListAdapter)
A partner avatar bump with the same thumbUrl now rebinds the row (full bind via CHANGE_IDENTITY).

## Not done on purpose
mergeContactsDelta main-thread copy/sort (sub-ms at ~60 rows). Profile with Perfetto first.

## Device check
Tap a cold chat row: opens at once, no 150 ms hitch. Open a chat with unread 0: no write to contacts/{me}/{partner}/unread
(RTDB profiler). Open with unread > 0: badge clears. Change only avatarVersion on users/{partner}: row avatar refreshes.
