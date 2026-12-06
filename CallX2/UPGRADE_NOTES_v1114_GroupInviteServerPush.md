# v1114 — Group invite: server + Cloud Functions follow-up (on top of v1113)

## Server (server_deploy/index.js, server_index.js)
- POST /group/join (v1113) now also:
  - pushes `group_join_request` to the group's admins when an approval-required group gets a request
    (admins used to learn about it only by opening Group Info). One push per request (requests are idempotent).
  - adds `newMemberPhoto` to the `group_member_joined` push (the client already read this key; avatar was always blank).

## Cloud Functions (functions/index.js)
- BUG: mirrorUserPresence read `users/{uid}/groups`, but every membership writer (new group, add members, approve,
  invite join, community join, chat list) uses `userGroups/{uid}`. `users/{uid}/groups` was only written by the old
  client-side invite join → groups/{id}/memberPresence stayed empty for almost everyone.
  Now reads userGroups ∪ legacy users/{uid}/groups.
- NEW mirrorPresenceOnUserGroupJoin: onCreate of userGroups/{uid}/{gid} → mirrors ONLY that group (1 path, not every group).
- NEW clearPresenceOnUserGroupLeave: onDelete of userGroups/{uid}/{gid} → removes the leaver's memberPresence row.
- mirrorPresenceOnGroupJoin kept (legacy path) so the existing deployment needs no delete/recreate.

## App
- CallxMessagingService: handles `group_join_request` → GroupNotificationHelper.showJoinRequestNotification
  (opens GroupInfoActivity, where the Join Requests row approves/rejects).

## Deploy
1) Render: deploy server_deploy/index.js   2) `firebase deploy --only functions`   3) rules: firebase_rules_FINAL_v816.json (unchanged)   4) app.
