# v1490 - strip jump: one load instead of two, song-aware strip (on top of v1489)

Not built here (no Gradle) - compile + device test needed.

1. Anchored FIRST attach: strip tap sends jump_msg_id + jump_ts. ChatActivity/GroupChatActivity build the very first Pager on MessageCursor(ts,id) (1:1 uses the windowed-open path with JUMP_WINDOW_AFTER=30) and skip the LastMessagesCache bottom seed. Before: bottom load -> Room lookup -> 2nd Pager attach (extra Paging load + DiffUtil + visible bottom->jump flash).
2. No Room getMessageById hop: manager stores the playing message timestamp (notifyStarted overload); if the bubble is not in the first window (e.g. onNewIntent) jumpToMessageViaAnchor(id, ts, id) is used directly.
3. Window stays small (JUMP_WINDOW_AFTER) in 1:1; group uses the keyset source's cursor-centred first page.
4. Strip is song-aware: music-note badge (id iv_mini_player_badge) + song title for songs (was mic + "Voice message"/sender). State cached, no redundant setImageDrawable/setText.
5. Verified: attachPagerWithKey removes the previous live source (no double collection).

Cursor id = message id (`midOf`); if MessageEntity.id differs from it, only same-millisecond ordering can shift (window still contains the bubble).
Test: song in 1:1 near bottom; old song far up; voice note; song in group; strip tap with chat cold (no bottom flash); unread-divider chat; pause/close; strip title/icon switch song -> voice.
