# firebase_rules_FINAL_v813.json (on top of v812)

## Group add-participants / creator
- groups/$groupId/members/$uid .write + .validate: creator can now add members even when only
  `createdBy` or members/{uid}/role === 'creator' identifies them (older groups had no adminUid/ownerId match).
  Cheapest checks first (`auth.uid === $uid`, adminUid, createdBy, ownerId, admins map) so `||` short-circuits
  before the deeper members/role lookups.
- Client now adds participants with ONE atomic root updateChildren (members/{uid} + userGroups/{uid}/{gid});
  both leaf paths are allowed for an existing group member (userGroups rule reads groups/$gid/members/auth.uid).

## Indexes added (.indexOn) — queries the app runs with orderByChild that had no index (server was downloading
## the whole node and sorting client-side)
- groupMessages/$groupId: type            (GroupInfoActivity / GroupMediaViewerActivity media tabs)
- messages/$chatId, chats/$chatId/messages: type
- calls/$uid: timestamp
- users: handle, followerCount
- notification_log/$uid: timestamp, type
- reelNotifications/$uid: timestamp; reel_notifications/$uid: timestamp, reel_id
- reelComments/$reelId, reelGifts/$uid, reelMentions/$uid, channelPosts/$channelId: timestamp
- channels: followers, weeklyGrowth
- sounds: reel_count; musicLibrary: titleLower, usageCount, genre
- watchHistory/$uid: watchedAtMs; scheduledReels/$uid: scheduledAt; collabInvites/$uid: createdAt
- reels: musicId, seriesId, likesCount, viewsCount
Only indexes for paths already present in the rules were added (no new rule nodes, no access changes).
