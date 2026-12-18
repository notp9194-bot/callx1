# v1458 Unread accuracy

- Reset unread on leaving a chat if messages arrived while open (1:1 + group).
- readState/{chatId}/{uid} = server time of last reset (new rule, deploy rules first).
- Server: group unread counted before token check, deduped per messageId, skips blocked/already-read, no count for group_call; history reads groupMessages/.
- functions: unreadOnGroupDelete / unreadOnChatDelete decrement on delete-for-everyone.
- Not build-tested or device-tested.
