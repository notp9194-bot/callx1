# firebase_rules_FINAL_v817 (on top of v816)
Index-only changes — no `.read/.write/.validate` touched, so no behaviour or security change. Deploy anytime.

Removed (unused, costs on every write):
- `status` from `.indexOn` of `chats/$chatId/messages`, `messages/$chatId`, `groupMessages/$groupId`.
  No client / function / web code queries these paths with `orderByChild("status")`; every tick (sent -> delivered -> read)
  and every group aggregate-status write was paying index maintenance for nothing.
  If you ever add such a query, put `status` back.

Added (queries the app already runs, which were downloading the whole node and filtering on the device):
- `communities` -> `isPrivate`           (CommunityDiscoverActivity)
- `communities/$communityId/join_requests` -> `status`   (CommunityRepository.syncJoinRequests / findPendingGroupRequest)
- `communities/$communityId/posts` -> `isAnnouncement`   (CommunityRepository.syncRecentPosts)
- `community_notifications/$uid` -> `communityId`        (CommunityRepository.syncNotifications)

Group row / Group Info: every query there (groups/{gid}, userGroups/{uid}, groupTyping/{gid}, groupMessages/{gid}) was already
indexed or is an un-queried listener — the group-row win is client-side (see UPGRADE_NOTES_v1142).

Not changed on purpose (needs app + server change first): `groups/$groupId/.write` still lets any member write any child.
