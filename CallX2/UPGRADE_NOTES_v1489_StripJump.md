# v1489 - mini-player strip tap opens the chat AT the playing bubble (on top of v1488)

Not built here (no Gradle) - compile + device test needed.

- MainActivity strip tap now adds extra `jump_msg_id` (GlobalVoicePlaybackManager.getCurrentMessageId()).
- BUG FIX: clips played inside a GROUP never reopened anything (partnerUid is null in groups -> early return). Manager now stores `group`; adapter passes the groupId (new MessagePagingAdapter.setVoiceGroupId, because group never calls setChatId); strip tap opens GroupChatActivity(groupId).
- ChatActivity / GroupChatActivity: take the extra in onDbReady/onGroupDbReady and in onNewIntent, wait for the first rows, then use the SAME jump as a reply-quote tap (indexed hit, else Room cursor -> windowed pager around the message + highlight/flash). Initial "stick to newest" is cancelled for the jump (1:1).
- Not needed: "already open -> only scroll": the strip only exists in MainActivity, so the chat is never on top when it is tapped.

Test: song in 1:1 -> back -> strip tap (bubble flashes, chat does not jump to bottom); old song far above the first page; voice note; song in a group -> strip tap; strip tap after force-reopen of the chat; pause/close buttons still work; group header shows its name (only groupId is passed - if the title is blank for a frame, pass groupName too).
