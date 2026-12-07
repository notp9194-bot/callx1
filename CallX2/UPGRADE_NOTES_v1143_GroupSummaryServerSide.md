# v1143 — Chats-tab group row / group open: server-side summary + out-of-node hot data
Build NOT verified here (no Android SDK). Syntax-parsed with javac (no syntax errors; type errors can only be checked in Android Studio).
Server JS passes `node --check`. Everything is dual-write / fallback, so old app builds keep working.

## Why
Even with v1142's child listener, the Chats tab still downloaded the WHOLE groups/{gid} once per group and every
member's unread counter (N counters bumped per message) + every member's presence tick streamed to every member's phone.

## New nodes (rules: firebase_rules_FINAL_v818.json)
- `groupSummary/{gid}`  (server-written) name, description, iconUrl, adminUid, createdBy, createdAt, last*, memberCount, onlineCount, `v:1`
- `groupPresence/{gid}/{uid}`  (server-written) online/lastSeen/photoUrl — was groups/{gid}/memberPresence (still dual-written)
- `groupAuditLog/{gid}/{id}`   — was groups/{gid}/auditLog (new clients write here; old clients' entries are mirrored in)
- `userGroupMeta/{uid}/{gid}`  {unread, muted} — ONE listener on userGroupMeta/{me} covers every group

## Server
functions/index.js (deploy: `firebase deploy --only functions`)
- mirrorUserPresence -> writes groupPresence (+ legacy memberPresence while LEGACY_MEMBER_PRESENCE = true)
- onlineCount: atomic +/-1 on online flips, join, leave (clients clamp at 0; backfill recomputes exactly)
- groupSummary sync: syncGroupSummary_{name,description,iconUrl,adminUid,createdBy,createdAt}, syncGroupSummaryLast (lastMessageAt),
  syncGroupSummary_{lastMessageStatus,lastMessage}, groupMemberCountOnAdd/Remove, groupSummaryOnCreate/OnDelete
- syncGroupAuditLog (legacy -> new), syncGroupMuteMeta (mutedBy -> userGroupMeta muted)
- backfillGroupSummary (admin callable, paged) — run once, see below
server_index.js (+ server_deploy/index.js, identical): /group/notify also increments userGroupMeta/{uid}/{gid}/unread;
/group/markRead resets both.

## Client
- GroupChatListSource: groupSummary per group + one userGroupMeta/{me} listener. Falls back to the v1142 whole-group read per group
  if groupSummary/{gid} has no `v` yet, or for all groups if userGroupMeta is unreadable (rules not deployed).
- GroupChatActivity: presence from groupPresence; unread reset = FirebaseUtils.resetGroupUnread (legacy + meta).
- NotificationActionReceiver mark-read: same helper.  Leave group also clears userGroupMeta.
- FirebaseUtils: getGroupSummaryRef / getGroupPresenceRef / getUserGroupMetaRef / resetGroupUnread; getGroupAuditLogRef -> groupAuditLog.
- baseline-prof.txt: GroupChatListSource, new FirebaseUtils helpers, GroupInfoActivity (re-run the generator when convenient).

## Deploy order (important)
1. Rules v818 (additive).  2. Functions + server_index.js.
3. Run backfill: call `backfillGroupSummary` as an admin ({} first, then {startAfter: <next>} until done:true).
   It also seeds groupPresence, groupAuditLog, userGroupMeta (unread/muted) from the legacy maps.
4. Ship the app.  Until step 3 finishes the new app simply uses the v1142 path for not-yet-backfilled groups
   (GroupChatActivity presence is the one exception: groupPresence must exist -> do step 3 before shipping).
5. Later, when all clients >= v1143: LEGACY_MEMBER_PRESENCE=false, delete groups/*/memberPresence once, then tighten groups/$groupId/.write.

## Not done on purpose
- Pre-inflating ActivityChatBinding: activity-theme/window attrs make a pooled root inflate risky without a device test.
- Room first page at tap: GroupOpenPrefetch (v1134) already warms LastMessagesDiskCache; the Room window is not read on the main thread.
- GroupChatActivity iconUrl + groupSettings listeners stay separate: they are path-specific (wire-cheap); one groups/{gid} listener would pull the whole node back.
- GroupInfoActivity keeps its groups/{gid} + members listeners: the node is now quiet (no presence/auditLog), parse is already narrowed (v1142).
